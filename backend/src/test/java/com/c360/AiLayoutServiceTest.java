package com.c360;

import static org.assertj.core.api.Assertions.assertThat;

import com.c360.ai.AdvisorException;
import com.c360.ai.AdvisorException.Kind;
import com.c360.ai.AiLayoutService;
import com.c360.ai.AiSuggestions;
import com.c360.ai.LayoutAdvisor;
import com.c360.config.AiProperties;
import com.c360.pack.DomainPack;
import com.c360.pack.InMemoryPackStore;
import com.c360.setup.AutoMapper;
import com.c360.setup.SchemaScanner;
import com.c360.setup.SetupService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** The scan calls the advisor once, judges what comes back, and is never changed by a failure. All made-up data. */
class AiLayoutServiceTest {
    /** A stand-in for the model: returns canned text, fails, throws or sleeps on request. */
    static final class FakeAdvisor implements LayoutAdvisor {
        volatile String text = "[]";
        volatile Throwable fail;
        volatile long sleepMs;
        final AtomicInteger calls = new AtomicInteger();
        final List<String> prompts = new CopyOnWriteArrayList<>();
        @SuppressWarnings("unchecked")
        static <T extends Throwable> void sneaky(Throwable t) throws T { throw (T) t; }
        @Override public String status() { return "on"; }
        @Override public Reply advise(String tenant, String prompt) {
            calls.incrementAndGet();
            prompts.add(prompt);
            if (sleepMs > 0) {
                try { Thread.sleep(sleepMs); } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(e); }
            }
            if (fail != null) FakeAdvisor.<RuntimeException>sneaky(fail);
            return new Reply(text, Map.of("prompt_tokens", 1));
        }
    }

    static final class TestClock extends Clock {
        Instant now = Instant.parse("2026-03-01T10:00:00Z");
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId z) { return this; }
        @Override public Instant instant() { return now; }
        void advance(Duration d) { now = now.plus(d); }
    }

    static AiProperties limits(int timeoutMs, int cap, int failures, int pauseSeconds) {
        return new AiProperties(true, null, null, null, null, null, null, null, timeoutMs, cap, failures, pauseSeconds);
    }

    private final TestClock clock = new TestClock();
    private final FakeAdvisor advisor = new FakeAdvisor();

    /** The pack a scan of the sample org produces, and the schema it came from. */
    private record Scanned(SetupService setup, InMemoryPackStore store, DomainPack pack) {}

    private Scanned scan(AiLayoutService ai, String tenant) {
        var store = new InMemoryPackStore();
        var setup = new SetupService(new SchemaScanner(), new AutoMapper(), store, EngineTest.PROPS, ai);
        setup.scan(tenant, SetupConfigTest.bank());
        return new Scanned(setup, store, setup.effectiveDraft(tenant));
    }

    private static DomainPack.HoldingSource loans(DomainPack pack) {
        return pack.holdings().stream().filter(h -> "Loans".equals(h.module())).findFirst().orElseThrow();
    }

    static String proposal(String sourceId, String kind, String field) {
        return "{\"sourceId\":\"" + sourceId + "\",\"kind\":\"" + kind + "\",\"fields\":[\"" + field + "\"],\"measure\":null,\"reason\":\"r\"}";
    }

    private String goodAndBad(DomainPack pack) {
        var h = loans(pack);
        var id = h.module() + "|" + h.relatedList();
        return "[" + proposal(id, "donut", h.statusField()) + ","
                + proposal(id, "bar", "Loan_Account_Number") + ","            // masked
                + proposal("Nowhere|lookup:X", "bar", "Name") + ","             // unknown source
                + proposal(id, "bar", "No_Such_Field") + "]";
    }

    // ---- off by default: today's behaviour exactly
    @Test
    void withNoAdvisorTheDraftSaysOffAndNothingIsCalled() {
        var s = scan(AiLayoutService.off(), "bank1");
        var ai = s.setup().draftView("bank1").aiSuggestions();
        assertThat(ai.state()).isEqualTo("off");
        assertThat(ai.accepted()).isEmpty();
        assertThat(ai.rejected()).isEmpty();
    }

    // ---- accepted and rejected, one call per scan
    @Test
    void theScanCallsTheAdvisorOnceAndJudgesEveryProposalWithThePackChecks() {
        var probe = scan(AiLayoutService.off(), "bank1");
        advisor.text = goodAndBad(probe.pack());
        var ai = new AiLayoutService(advisor, limits(2000, 10, 3, 600), clock);
        var s = scan(ai, "bank1");

        assertThat(advisor.calls).hasValue(1);
        var view = s.setup().draftView("bank1").aiSuggestions();
        assertThat(view.state()).isEqualTo("ok");
        assertThat(view.generatedAt()).isEqualTo("2026-03-01T10:00:00Z");
        assertThat(view.accepted()).singleElement().satisfies(a -> {
            assertThat(a.proposal().kind()).isEqualTo("donut");
            assertThat(a.id()).isEqualTo(a.proposal().id());
            assertThat(a.verdict()).isNotBlank();
        });
        assertThat(view.rejected()).hasSize(3).allSatisfy(r -> assertThat(r.reason()).isNotBlank());
        assertThat(view.rejected()).extracting(r -> r.reason()).anySatisfy(x -> assertThat(x).contains("masked"))
                .anySatisfy(x -> assertThat(x).contains("not in the pack"))
                .anySatisfy(x -> assertThat(x).contains("not mapped"));
    }

    @Test
    void aScanInsideTheCooldownDoesNotCallTheAdvisorAgain() {
        var ai = new AiLayoutService(advisor, limits(2000, 10, 3, 600), clock);
        var store = new InMemoryPackStore();
        var setup = new SetupService(new SchemaScanner(), new AutoMapper(), store, EngineTest.PROPS, ai);
        setup.scan("bank1", SetupConfigTest.bank());
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> setup.scan("bank1", SetupConfigTest.bank()))
                .isInstanceOf(com.c360.security.ApiAccessException.class);
        assertThat(advisor.calls).hasValue(1);
    }

    @Test
    void aGarbageReplyIsAFailedStateWithNothingOffered() {
        advisor.text = "I would use a pie chart!";
        var s = scan(new AiLayoutService(advisor, limits(2000, 10, 3, 600), clock), "bank1");
        var view = s.setup().draftView("bank1").aiSuggestions();
        assertThat(view.state()).isEqualTo("failed");
        assertThat(view.accepted()).isEmpty();
    }

    // ---- a failing, slow or throwing advisor never changes the scan
    @Test
    void aFailingSlowOrThrowingAdvisorLeavesTheScanResultIdenticalToToday() {
        var baseline = scan(AiLayoutService.off(), "bank1");
        var baselineView = baseline.setup().draftView("bank1");
        var baselineProposal = baseline.store().config().findDraft("bank1").orElseThrow().generated();

        var failing = new FakeAdvisor();
        failing.fail = new AdvisorException(Kind.HTTP, "boom", null);
        var throwing = new FakeAdvisor();
        throwing.fail = new IllegalStateException("anything at all");
        var slow = new FakeAdvisor();
        slow.sleepMs = 5000;
        slow.text = "[]";
        var error = new FakeAdvisor();
        error.fail = new StackOverflowError();   // not even an Error leaks into the scan

        for (var a : List.of(failing, throwing, slow, error)) {
            long start = System.nanoTime();
            var s = scan(new AiLayoutService(a, limits(300, 10, 3, 600), clock), "bank1");
            long ms = (System.nanoTime() - start) / 1_000_000;
            assertThat(ms).as("the scan waits at most the timeout").isLessThan(3000);
            var view = s.setup().draftView("bank1");
            assertThat(view.aiSuggestions().state()).isEqualTo("failed");
            assertThat(view.aiSuggestions().accepted()).isEmpty();
            assertThat(view.pack()).isEqualTo(baselineView.pack());
            assertThat(view.validation()).isEqualTo(baselineView.validation());
            assertThat(view.sources()).isEqualTo(baselineView.sources());
            assertThat(view.schema()).isEqualTo(baselineView.schema());
            assertThat(view.maskFloor()).isEqualTo(baselineView.maskFloor());
            assertThat(view.overrides()).isEqualTo(baselineView.overrides());
            assertThat(s.store().config().findDraft("bank1").orElseThrow().generated()).isEqualTo(baselineProposal);
            assertThat(s.store().config().findDraft("bank1").orElseThrow().revision())
                    .isEqualTo(baseline.store().config().findDraft("bank1").orElseThrow().revision());
        }
    }

    // ---- limits
    @Test
    void theDailyCapIsPerTenantAndResetsTheNextDay() {
        var probe = scan(AiLayoutService.off(), "bank1");
        var schema = probe.store().config().latestSnapshot("bank1").orElseThrow();
        advisor.text = "[]";
        var ai = new AiLayoutService(advisor, limits(2000, 2, 3, 600), clock);

        assertThat(ai.suggest("a", schema, probe.pack()).state()).isEqualTo("ok");
        assertThat(ai.suggest("a", schema, probe.pack()).state()).isEqualTo("ok");
        var capped = ai.suggest("a", schema, probe.pack());
        assertThat(capped.state()).isEqualTo("skipped");
        assertThat(capped.note()).containsIgnoringCase("daily");
        assertThat(advisor.calls).hasValue(2);
        assertThat(ai.suggest("b", schema, probe.pack()).state()).as("another tenant has its own cap").isEqualTo("ok");
        clock.advance(Duration.ofDays(1));
        assertThat(ai.suggest("a", schema, probe.pack()).state()).isEqualTo("ok");
    }

    @Test
    void theCircuitBreakerStopsCallsAfterRepeatedFailuresAndClosesAgainAfterThePause() {
        var probe = scan(AiLayoutService.off(), "bank1");
        var schema = probe.store().config().latestSnapshot("bank1").orElseThrow();
        advisor.fail = new AdvisorException(Kind.HTTP, "down", null);
        var ai = new AiLayoutService(advisor, limits(2000, 100, 3, 600), clock);

        for (int i = 0; i < 3; i++) assertThat(ai.suggest("t" + i, schema, probe.pack()).state()).isEqualTo("failed");
        assertThat(advisor.calls).hasValue(3);
        var open = ai.suggest("t9", schema, probe.pack());
        assertThat(open.state()).isEqualTo("skipped");
        assertThat(open.note()).containsIgnoringCase("paused");
        assertThat(advisor.calls).as("no call while the breaker is open").hasValue(3);

        clock.advance(Duration.ofSeconds(601));
        advisor.fail = null;
        assertThat(ai.suggest("t10", schema, probe.pack()).state()).isEqualTo("ok");
        assertThat(advisor.calls).hasValue(4);
        assertThat(ai.suggest("t11", schema, probe.pack()).state()).as("a success closed the breaker").isEqualTo("ok");
    }

    @Test
    void oneFailureAfterThePauseOpensTheBreakerAgainAtOnce() {
        var probe = scan(AiLayoutService.off(), "bank1");
        var schema = probe.store().config().latestSnapshot("bank1").orElseThrow();
        advisor.fail = new AdvisorException(Kind.TIMEOUT, "slow", null);
        var ai = new AiLayoutService(advisor, limits(2000, 100, 2, 60), clock);
        ai.suggest("a", schema, probe.pack());
        ai.suggest("b", schema, probe.pack());
        assertThat(ai.suggest("c", schema, probe.pack()).state()).isEqualTo("skipped");
        clock.advance(Duration.ofSeconds(61));
        assertThat(ai.suggest("d", schema, probe.pack()).state()).isEqualTo("failed");
        assertThat(ai.suggest("e", schema, probe.pack()).state()).isEqualTo("skipped");
    }

    @Test
    void thePromptTheAdvisorGetsIsTheBriefAndNothingMore() {
        var probe = scan(AiLayoutService.off(), "bank1");
        var ai = new AiLayoutService(advisor, limits(2000, 10, 3, 600), clock);
        scan(ai, "bank1");
        assertThat(advisor.prompts).singleElement().satisfies(p -> assertThat(p)
                .isEqualTo(com.c360.ai.AiBriefBuilder.build(probe.store().config().latestSnapshot("bank1").orElseThrow(), probe.pack())));
    }

    @Test
    void aPackWithNoSourcesIsSkippedWithoutACall() {
        var empty = new DomainPack("t", "generic", 0, DomainPack.Status.PROPOSED, null, List.of(), List.of(), java.util.Set.of(), Map.of(), List.of());
        var ai = new AiLayoutService(advisor, limits(2000, 10, 3, 600), clock);
        assertThat(ai.suggest("t", new com.c360.setup.OrgSchema(new ArrayList<>()), empty).state()).isEqualTo("skipped");
        assertThat(advisor.calls).hasValue(0);
        assertThat(AiSuggestions.off().state()).isEqualTo("off");
    }
}
