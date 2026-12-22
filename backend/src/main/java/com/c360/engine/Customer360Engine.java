package com.c360.engine;

import com.c360.common.CustomerNotFoundException;
import com.c360.common.Masking;
import com.c360.config.C360Properties;
import com.c360.model.Customer360;
import com.c360.model.CustomerProfile;
import com.c360.model.Holding;
import com.c360.model.Insights;
import com.c360.model.RelatedContact;
import com.c360.model.SourceState;
import com.c360.model.SourceStatus;
import com.c360.model.TimelineEvent;
import com.c360.pack.DomainPack;
import com.c360.pack.PackStore;
import com.c360.zoho.CrmClient;
import com.c360.zoho.CrmUpstreamException;
import com.c360.zoho.RowPage;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.stereotype.Service;

/** Builds Customer 360 for any domain by following the tenant's approved DomainPack. No domain code here. */
@Service
public class Customer360Engine {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(Customer360Engine.class);
    private final PackStore packs;
    private final C360Properties props;
    private final ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
    /** Zoho's page size ceiling; a source with more rows than this is reported as truncated. */
    private static final int PAGE = 200;
    private static final int TIMELINE_LIMIT = 20;
    /** Per-tenant cap on simultaneous Zoho calls, so one org cannot use up Zoho's concurrency allowance. */
    private final Map<String, Semaphore> limiters = new ConcurrentHashMap<>();

    public Customer360Engine(PackStore packs, C360Properties props) {
        this.packs = packs; this.props = props;
    }

    public DomainPack approvedPack(String tenant) {
        return packs.find(tenant).filter(p -> p.status() == DomainPack.Status.APPROVED)
                .orElseThrow(() -> new SetupRequiredException(tenant));
    }

    /** crm reads with the caller's own token, so Zoho's own permissions still apply to every record. */
    public Customer360 build(String tenant, String customerId, CrmClient crm) {
        return build(approvedPack(tenant), customerId, crm);
    }

    /** Builds from the given pack as is (no APPROVED check), used for previews of a proposal. */
    public Customer360 build(DomainPack pack, String customerId, CrmClient crm) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(props.effectiveDeadlineMs());
        var tenant = pack.tenantId();
        Future<CustomerProfile> profile = pool.submit(() -> limited(tenant, () -> profile(crm, pack, customerId)));
        var holdingReads = new ArrayList<Pending<Holding>>();
        for (var h : pack.holdings()) {
            holdingReads.add(new Pending<>(h.module() + "|" + h.relatedList(), "holdings", h.label(), h.module(),
                    pool.submit(() -> readHoldings(tenant, crm, pack, customerId, h))));
        }
        var timelineReads = new ArrayList<Pending<TimelineEvent>>();
        for (var t : pack.timeline()) {
            timelineReads.add(new Pending<>(t.module() + "|" + t.relatedList(), "timeline", t.channel(), t.module(),
                    pool.submit(() -> readTimeline(tenant, crm, pack, customerId, t))));
        }
        var contactReads = new ArrayList<Pending<RelatedContact>>();
        for (var c : pack.contacts()) {
            contactReads.add(new Pending<>(c.module() + "|" + c.relatedList(), "contacts", c.label(), c.module(),
                    pool.submit(() -> readContacts(tenant, crm, pack, customerId, c))));
        }
        CustomerProfile who;
        try {
            who = await(profile, deadline);
        } catch (RuntimeException e) {
            holdingReads.forEach(p -> p.future().cancel(true));
            timelineReads.forEach(p -> p.future().cancel(true));
            contactReads.forEach(p -> p.future().cancel(true));
            throw e;
        }
        var sources = new ArrayList<SourceStatus>();
        var holdings = new ArrayList<Holding>();
        // What each source returned is kept apart as well, so totals are never added across sources.
        var holdingData = new ArrayList<InsightsBuilder.HoldingData>();
        for (int i = 0; i < holdingReads.size(); i++) {
            var items = collect(tenant, holdingReads.get(i), deadline, sources);
            holdings.addAll(items);
            holdingData.add(new InsightsBuilder.HoldingData(pack.holdings().get(i), items, sources.getLast()));
        }
        var events = new ArrayList<TimelineEvent>();
        var timelineData = new ArrayList<InsightsBuilder.TimelineData>();
        for (int i = 0; i < timelineReads.size(); i++) {
            var items = collect(tenant, timelineReads.get(i), deadline, sources);
            events.addAll(items);
            timelineData.add(new InsightsBuilder.TimelineData(pack.timeline().get(i), items, sources.getLast()));
        }
        var contacts = new ArrayList<RelatedContact>();
        for (var p : contactReads) contacts.addAll(collect(tenant, p, deadline, sources));
        var timeline = events.stream()
                .sorted(Comparator.comparing(TimelineEvent::at, Comparator.nullsLast(Comparator.reverseOrder())))
                .limit(TIMELINE_LIMIT).toList();
        Insights insights = InsightsBuilder.build(pack.maskedFields(), holdingData, timelineData, java.time.LocalDate.now());
        return new Customer360(pack.domain(), who, holdings, timeline, insights, sources, contacts);
    }

    /** One source being read: where it is in the pack, plus the running read. */
    private record Pending<T>(String id, String panel, String label, String module, Future<Read<T>> future) {}

    /** What one source returned: items plus how it went. Never partial per source; other sources are unaffected. */
    private record Read<T>(List<T> items, SourceState state, boolean truncated) {}

    /** Waits for one source until the shared deadline; on expiry cancels it and reports TIMEOUT (logged once). */
    private <T> List<T> collect(String tenant, Pending<T> p, long deadline, List<SourceStatus> sources) {
        Read<T> r;
        try {
            r = await(p.future(), deadline);
        } catch (CrmUpstreamException e) {
            r = new Read<>(List.of(), SourceState.TIMEOUT, false);
            log.warn("Source not read: tenant={} module={} state={}", tenant, p.module(), SourceState.TIMEOUT);
        }
        sources.add(new SourceStatus(p.id(), p.panel(), p.label(), r.state(), r.items().size(), r.truncated()));
        return r.items();
    }

    /** A timeout becomes a CrmUpstreamException(TIMEOUT); a real failure inside the task is rethrown as it was. */
    private static <T> T await(Future<T> f, long deadline) {
        try {
            return f.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            f.cancel(true);
            throw new CrmUpstreamException(CrmUpstreamException.Kind.TIMEOUT);
        } catch (InterruptedException e) {
            f.cancel(true);
            Thread.currentThread().interrupt();
            throw new CrmUpstreamException(CrmUpstreamException.Kind.ERROR);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException re) throw re;
            throw new IllegalStateException("Customer 360 read failed", e.getCause());
        }
    }

    private <T> T limited(String tenant, java.util.function.Supplier<T> call) throws InterruptedException {
        var gate = limiters.computeIfAbsent(tenant, k -> new Semaphore(props.maxConcurrentCalls()));
        gate.acquire();
        try {
            return call.get();
        } finally {
            gate.release();
        }
    }

    /** Reads one source; any failure becomes that source's state, so the other sources keep their rows. */
    private <T> Read<T> read(String tenant, String module, java.util.concurrent.Callable<RowPage> fetch,
                             java.util.function.Function<List<Map<String, Object>>, List<T>> map) throws InterruptedException {
        try {
            var page = limited(tenant, () -> {
                try {
                    return fetch.call();
                } catch (RuntimeException e) {
                    throw e;
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            var items = map.apply(page.rows());
            return new Read<>(items, items.isEmpty() ? SourceState.EMPTY : SourceState.OK, page.truncated());
        } catch (RuntimeException e) {
            // Cancelled by the deadline: collect() already reported and logged the TIMEOUT once.
            if (Thread.currentThread().isInterrupted()) return new Read<>(List.of(), SourceState.TIMEOUT, false);
            // Only the kind is logged: messages and bodies can hold customer values or tokens.
            var state = stateOf(e);
            log.warn("Source not read: tenant={} module={} state={}", tenant, module, state);
            return new Read<>(List.of(), state, false);
        }
    }

    private static SourceState stateOf(RuntimeException e) {
        if (e instanceof CrmUpstreamException u) {
            return switch (u.kind()) {
                case NO_PERMISSION -> SourceState.NO_PERMISSION;
                case RATE_LIMITED -> SourceState.RATE_LIMITED;
                case TIMEOUT -> SourceState.TIMEOUT;
                case ERROR -> SourceState.SOURCE_ERROR;
            };
        }
        return SourceState.SOURCE_ERROR;
    }

    CustomerProfile profile(CrmClient crm, DomainPack pack, String id) {
        var c = pack.customer();
        var fields = String.join(",", c.fields().values());
        var r = crm.getRecord(c.module(), id, fields).orElseThrow(() -> new CustomerNotFoundException(id));
        java.util.function.Function<String, String> v = key -> {
            var field = c.fields().get(key);
            return field == null ? null : emit(pack, c.module(), field, r.get(field), false);
        };
        return new CustomerProfile(id, v.apply("displayName"), v.apply("organisation"), v.apply("segment"),
                v.apply("email"), v.apply("phone"), v.apply("industry"), v.apply("owner"));
    }

    private Read<Holding> readHoldings(String tenant, CrmClient crm, DomainPack pack, String id, DomainPack.HoldingSource h)
            throws InterruptedException {
        var fields = Stream.of(h.nameField(), h.valueField(), h.statusField(), h.typeField(), h.refField(),
                        h.currencyField(), h.dateField())
                .filter(Objects::nonNull).collect(Collectors.joining(","));
        return read(tenant, h.module(), () -> fetchRows(crm, pack, id, h.module(), h.relatedList(), fields, null), rows -> {
            var out = new ArrayList<Holding>();
            for (var r : rows) {
                var name = emit(pack, h.module(), h.nameField(), r.get(h.nameField()), false);
                var ref = h.refField() == null ? null : emit(pack, h.module(), h.refField(), r.get(h.refField()), false);
                out.add(new Holding(emit(pack, h.module(), "id", r.get("id"), false),
                        h.typeField() == null ? h.label() : emit(pack, h.module(), h.typeField(), r.get(h.typeField()), false),
                        label(h.label(), name, ref),
                        r.get(h.valueField()) instanceof Number n ? new BigDecimal(n.toString()) : null,
                        h.statusField() == null ? null : emit(pack, h.module(), h.statusField(), r.get(h.statusField()), false),
                        attributes(pack, h, r)));
            }
            return out;
        });
    }

    /** The source label, plus the row's currency and renewal date when the source maps them. */
    private static Map<String, Object> attributes(DomainPack pack, DomainPack.HoldingSource h, Map<String, Object> row) {
        var out = new LinkedHashMap<String, Object>();
        out.put("source", h.label());
        var currency = h.currencyField() == null ? null : emit(pack, h.module(), h.currencyField(), row.get(h.currencyField()), false);
        if (currency != null) out.put("currency", currency);
        // A masked date is left out altogether: masking the last characters would still show the month and day.
        var due = h.dateField() == null || pack.maskedFields().contains(h.module() + "." + h.dateField()) ? null : emit(pack, h.module(), h.dateField(), row.get(h.dateField()), false);
        if (due != null) out.put("due", due);
        return out;
    }

    private Read<RelatedContact> readContacts(String tenant, CrmClient crm, DomainPack pack, String id, DomainPack.ContactSource c)
            throws InterruptedException {
        var fields = Stream.of(c.nameField(), c.emailField(), c.phoneField(), c.roleField())
                .filter(Objects::nonNull).collect(Collectors.joining(","));
        return read(tenant, c.module(), () -> fetchRows(crm, pack, id, c.module(), c.relatedList(), fields, null), rows -> {
            var out = new ArrayList<RelatedContact>();
            for (var r : rows) {
                // Email, phone and title are scrubbed as well as masked, so an unmasked mapping cannot show identifiers.
                out.add(new RelatedContact(emit(pack, c.module(), "id", r.get("id"), false),
                        emit(pack, c.module(), c.nameField(), r.get(c.nameField()), false),
                        c.roleField() == null ? null : emit(pack, c.module(), c.roleField(), r.get(c.roleField()), true),
                        c.emailField() == null ? null : emit(pack, c.module(), c.emailField(), r.get(c.emailField()), true),
                        c.phoneField() == null ? null : emit(pack, c.module(), c.phoneField(), r.get(c.phoneField()), true)));
            }
            return out;
        });
    }

    /** "name ref", or whichever of the two exists; never the word "null". */
    private static String label(String fallback, String name, String ref) {
        var parts = Stream.of(name, ref).filter(p -> p != null && !p.isBlank()).toList();
        return parts.isEmpty() ? fallback : String.join(" ", parts);
    }

    private Read<TimelineEvent> readTimeline(String tenant, CrmClient crm, DomainPack pack, String id, DomainPack.TimelineSource t)
            throws InterruptedException {
        var fields = Stream.of(t.timeField(), t.summaryField(), t.kindField())
                .filter(Objects::nonNull).collect(Collectors.joining(","));
        return read(tenant, t.module(), () -> fetchRows(crm, pack, id, t.module(), t.relatedList(), fields, t.timeField()), rows -> {
            // Related lists have no documented sort, so order here; the page's truncated flag says if older rows were cut.
            // Sorted on the raw time; the time that is shown goes through emit() like every other value.
            var sorted = rows.stream().sorted(Comparator.comparing((Map<String, Object> r) -> display(r.get(t.timeField())),
                    Comparator.nullsLast(Comparator.reverseOrder()))).toList();
            var out = new ArrayList<TimelineEvent>();
            for (var r : sorted) {
                // A masked time is not sent at all: the last characters of a date still show the month and day.
                var at = pack.maskedFields().contains(t.module() + "." + t.timeField()) ? null
                        : emit(pack, t.module(), t.timeField(), r.get(t.timeField()), false);
                out.add(new TimelineEvent(at, t.channel(),
                        t.kindField() == null ? null : emit(pack, t.module(), t.kindField(), r.get(t.kindField()), false),
                        emit(pack, t.module(), t.summaryField(), r.get(t.summaryField()), true)));
            }
            return out;
        });
    }

    /** A customer's records of one module: through its related list, or by querying the module's lookup to the customer. */
    private static RowPage fetchRows(CrmClient crm, DomainPack pack, String id, String module, String relatedList, String fields, String orderByDesc) {
        if (relatedList != null && relatedList.startsWith("lookup:")) {
            return crm.byLookupPage(module, relatedList.substring("lookup:".length()), id, fields, PAGE, orderByDesc);
        }
        return crm.relatedPage(pack.customer().module(), id, relatedList, fields);
    }

    /**
     * The one place a CRM value becomes output. Every profile, holding and timeline value passes here, so a
     * masked field is masked everywhere; free text (scrub) also has identifiers hidden.
     */
    private static String emit(DomainPack pack, String module, String field, Object raw, boolean scrub) {
        var value = display(raw);
        if (value != null && field != null && pack.maskedFields().contains(module + "." + field)) {
            value = value.contains("@") ? Masking.email(value) : Masking.last4(value);
        }
        return scrub ? Masking.scrub(value) : value;
    }

    /** Lookups come back as {id, name}; show the name. */
    private static String display(Object o) {
        if (o instanceof Map<?, ?> m) return Objects.toString(m.get("name"), null);
        return o == null ? null : o.toString();
    }
}
