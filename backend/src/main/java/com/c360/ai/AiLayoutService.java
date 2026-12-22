package com.c360.ai;

import com.c360.config.AiProperties;
import com.c360.engine.ChartPlanner;
import com.c360.engine.ChartSpecValidator;
import com.c360.pack.DomainPack;
import com.c360.setup.OrgSchema;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * Runs one advisory AI pass for a scan: build the prompt from metadata, call the advisor with a hard timeout, parse
 * the reply strictly and judge each proposal with {@link ChartSpecValidator}. It never throws and never waits longer
 * than the timeout, so a failing, slow or broken advisor cannot fail or slow a scan; the rules decide as before.
 * Guards: a per-org daily cap on calls, and a circuit breaker that pauses every call after repeated failures.
 *
 * <p>Logging: tenant, sizes, counts, latency and error kind only. Never the prompt, the reply or any secret.
 */
@Service
public class AiLayoutService {
    private static final Logger log = LoggerFactory.getLogger(AiLayoutService.class);

    private final LayoutAdvisor advisor;
    private final AiProperties props;
    private final Clock clock;
    private final ExecutorService pool = Executors.newCachedThreadPool(r -> {
        var t = new Thread(r, "c360-ai");
        t.setDaemon(true);
        return t;
    });
    private final Map<String, long[]> calls = new HashMap<>();   // tenant -> {epochDay, count}
    private int failures;
    private Instant pausedUntil = Instant.EPOCH;

    @Autowired
    public AiLayoutService(LayoutAdvisor advisor, AiProperties props) { this(advisor, props, Clock.systemUTC()); }

    public AiLayoutService(LayoutAdvisor advisor, AiProperties props, Clock clock) {
        this.advisor = advisor; this.props = props; this.clock = clock;
    }

    /** No advisor: every call answers "off". */
    public static AiLayoutService off() { return new AiLayoutService(new NoAdvisor(), AiProperties.off(), Clock.systemUTC()); }

    public String status() { return advisor.status(); }

    /** schema is the scan's snapshot; pack is the effective draft pack the proposals are judged against. */
    public AiSuggestions suggest(String tenant, OrgSchema schema, DomainPack pack) {
        if ("off".equals(advisor.status())) return AiSuggestions.off();
        var at = clock.instant().toString();
        try {
            return run(tenant, schema, pack, at);
        } catch (RuntimeException e) {
            // Whatever went wrong, the scan is unaffected; only the class name is logged.
            log.warn("ai.suggest failed tenant={} kind={}", tenant, e.getClass().getSimpleName());
            return AiSuggestions.failed(at, "The suggestion step failed.");
        }
    }

    private AiSuggestions run(String tenant, OrgSchema schema, DomainPack pack, String at) {
        if (schema == null || pack == null) return AiSuggestions.skipped(at, "There was nothing to propose for.");
        var brief = AiBriefBuilder.brief(schema, pack);
        if (brief.sources() == 0) return AiSuggestions.skipped(at, "No mapped source has a field to propose a chart for.");
        var skip = reserve(tenant);
        if (skip != null) {
            log.info("ai.suggest skipped tenant={} reason={}", tenant, skip);
            return AiSuggestions.skipped(at, skip);
        }
        long start = System.nanoTime();
        LayoutAdvisor.Reply reply;
        var future = pool.submit(() -> advisor.advise(tenant, brief.prompt()));
        try {
            reply = future.get(props.timeoutMs(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            return failure(tenant, at, "timeout", start);
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            return failure(tenant, at, "interrupted", start);
        } catch (ExecutionException e) {
            var cause = e.getCause();
            return failure(tenant, at, cause instanceof AdvisorException a ? a.kind().name() : "error", start);
        }
        var parsed = AiProposalParser.parseDetailed(reply == null ? null : reply.text());
        if (!parsed.wellFormed()) return failure(tenant, at, "unusable_reply", start);
        recordSuccess();
        var result = judge(parsed.proposals(), pack, at);
        log.info("ai.suggest tenant={} state=ok promptChars={} proposals={} accepted={} rejected={} latencyMs={}", tenant,
                brief.prompt().length(), parsed.proposals().size(), result.accepted().size(), result.rejected().size(), millis(start));
        return result;
    }

    /** The pack checks of the validator (kind, source, fields, masks). Statistics are checked when a chart is drawn. */
    private static AiSuggestions judge(java.util.List<AiProposal> proposals, DomainPack pack, String at) {
        var allowed = ChartSpecValidator.Allowed.fromPack(pack);
        var accepted = new ArrayList<AiSuggestions.Accepted>();
        var rejected = new ArrayList<AiSuggestions.Rejected>();
        for (var p : proposals) {
            var problem = ChartSpecValidator.checkAgainstPack(p.toSpec(), allowed);
            if (problem == null && accepted.size() >= ChartPlanner.MAX_CHARTS) {
                problem = "at most " + ChartPlanner.MAX_CHARTS + " charts fit on one screen";
            }
            if (problem == null) {
                accepted.add(new AiSuggestions.Accepted(p.id(), p, "passes the pack checks; the data is checked when the chart is drawn"));
            } else {
                rejected.add(new AiSuggestions.Rejected(p, problem));
            }
        }
        return new AiSuggestions("ok", at, accepted, rejected, null);
    }

    // ---- limits

    /** Counts the call against the org's daily cap and checks the breaker; the reason to skip, or null to go ahead. */
    private synchronized String reserve(String tenant) {
        var now = clock.instant();
        if (now.isBefore(pausedUntil)) return "AI suggestions are paused after repeated failures.";
        long day = now.getEpochSecond() / Duration.ofDays(1).toSeconds();
        var c = calls.computeIfAbsent(tenant, k -> new long[] {day, 0});
        if (c[0] != day) { c[0] = day; c[1] = 0; }
        if (c[1] >= props.dailyCap()) return "The daily limit of AI suggestions for this org is reached.";
        c[1]++;
        return null;
    }

    private synchronized void recordSuccess() { failures = 0; }

    private synchronized AiSuggestions failure(String tenant, String at, String kind, long start) {
        failures++;
        if (failures >= props.breakerFailures()) {
            pausedUntil = clock.instant().plusSeconds(props.breakerPauseSeconds());
            // Half-open after the pause: one more failure opens it again at once.
            failures = props.breakerFailures() - 1;
            log.warn("ai.breaker open seconds={}", props.breakerPauseSeconds());
        }
        log.warn("ai.suggest tenant={} state=failed kind={} latencyMs={}", tenant, kind, millis(start));
        return AiSuggestions.failed(at, "The model did not give a usable answer.");
    }

    private static long millis(long startNanos) { return (System.nanoTime() - startNanos) / 1_000_000; }
}
