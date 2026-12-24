package com.c360;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.c360.ai.AiLayoutService;
import com.c360.config.AiProperties;
import com.c360.engine.Customer360Engine;
import com.c360.model.Insights;
import com.c360.pack.ChartHint;
import com.c360.pack.ConfigOp;
import com.c360.pack.DomainPack;
import com.c360.pack.DomainPack.CustomerSource;
import com.c360.pack.DomainPack.HoldingSource;
import com.c360.pack.InMemoryPackStore;
import com.c360.security.ApiAccessException;
import com.c360.setup.AutoMapper;
import com.c360.setup.ConfigValidator;
import com.c360.setup.SchemaScanner;
import com.c360.setup.SetupService;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** An accepted suggestion is only a hint: nothing changes until publish, and the rules win unless the validator agrees. */
class AiHintsTest {
    // ---------------- view time

    private static final String LOANS = "Loans|lookup:Holder";
    private static final HoldingSource LOAN_SRC = new HoldingSource("Loans", "lookup:Holder", "Loans", "Name", "Amount", "Status", "Kind",
            null, "loans", null, null, null);
    private static final HoldingSource DEPOSIT_SRC = new HoldingSource("Deposits", "lookup:Holder", "Deposits", "Name", "Amount", "Status",
            null, null, "deposits", null, null, null);

    private static Map<String, Object> hint(String id, String sourceId, String kind, String... fields) {
        var m = new HashMap<String, Object>();
        m.put("id", id); m.put("sourceId", sourceId); m.put("kind", kind); m.put("fields", List.of(fields)); m.put("measure", null);
        m.put("reason", "r");
        return m;
    }

    private static DomainPack pack(Set<String> masked, List<Map<String, Object>> hints, HoldingSource... holdings) {
        return new DomainPack("t", "banking", 1, DomainPack.Status.APPROVED, new CustomerSource("Contacts", Map.of("displayName", "Full_Name")),
                List.of(holdings), List.of(), masked, hints == null ? Map.of() : Map.of("chartHints", hints), List.of());
    }

    private static Map<String, Object> row(String status, String kind) {
        var m = new HashMap<String, Object>(Map.of("id", "9", "Name", "x", "Amount", 10, "Status", status));
        if (kind != null) m.put("Kind", kind);
        return m;
    }

    @SafeVarargs
    private static FakeCrm org(String module, Map<String, Object>... rows) {
        var crm = new FakeCrm();
        crm.records.put("Contacts/1", Map.of("Full_Name", "Asha Rao"));
        crm.related.put(module + "?Holder=1", List.of(rows));
        return crm;
    }

    private final Customer360Engine engine = new Customer360Engine(new InMemoryPackStore(), EngineTest.PROPS);

    private Insights.Chart breakdown(DomainPack pack, FakeCrm crm) {
        return engine.build(pack, "1", crm).insights().charts().stream().filter(c -> "breakdown".equals(c.id())).findFirst().orElseThrow();
    }

    private static FakeCrm threeStatuses() {
        return org("Loans", row("Active", null), row("Active", null), row("Closed", null), row("Lapsed", null));
    }

    @Test
    void withNoHintTheRulesDecideAsBefore() {
        assertThat(breakdown(pack(Set.of(), null, LOAN_SRC), threeStatuses()).kind()).isEqualTo("donut");
    }

    @Test
    void aHintThatPassesTheValidatorChangesTheChartKind() {
        var bar = breakdown(pack(Set.of(), List.of(hint("00000000000a", LOANS, "bar", "Status")), LOAN_SRC), threeStatuses());
        assertThat(bar.kind()).isEqualTo("bar");
        assertThat(bar.state()).isEqualTo(Insights.State.OK);
        assertThat(bar.points()).hasSize(3);
        assertThat(bar.why()).containsIgnoringCase("admin");
        var table = breakdown(pack(Set.of(), List.of(hint("00000000000a", LOANS, "table", "Status")), LOAN_SRC), threeStatuses());
        assertThat(table.kind()).isEqualTo("table");
        assertThat(table.columns()).isNotEmpty();
    }

    @Test
    void aHintTheValidatorRejectsAtViewTimeFallsBackToTheRules() {
        // Eight categories: a donut is not allowed, so the rules decide (bars with "Other").
        var crm = org("Loans", row("A", null), row("B", null), row("C", null), row("D", null), row("E", null), row("F", null),
                row("G", null), row("H", null));
        var chart = breakdown(pack(Set.of(), List.of(hint("00000000000a", LOANS, "donut", "Status")), LOAN_SRC), crm);
        assertThat(chart.kind()).isEqualTo("bar");

        // A line needs a time field; the statistics are categories.
        assertThat(breakdown(pack(Set.of(), List.of(hint("00000000000a", LOANS, "line", "Status")), LOAN_SRC), threeStatuses()).kind()).isEqualTo("donut");
        // A field that is not mapped in the pack, a source that is not in it, and a measure nobody computed.
        assertThat(breakdown(pack(Set.of(), List.of(hint("00000000000a", LOANS, "bar", "Secret")), LOAN_SRC), threeStatuses()).kind()).isEqualTo("donut");
        assertThat(breakdown(pack(Set.of(), List.of(hint("00000000000a", "Nowhere|lookup:X", "bar", "Status")), LOAN_SRC), threeStatuses()).kind()).isEqualTo("donut");
        var measured = hint("00000000000a", LOANS, "bar", "Status");
        measured.put("measure", "Amount");
        assertThat(breakdown(pack(Set.of(), List.of(measured), LOAN_SRC), threeStatuses()).kind()).isEqualTo("donut");
        // Too few records for a shape: the rules list them as a table, a hint cannot force a donut.
        var two = org("Loans", row("Active", null), row("Closed", null));
        assertThat(breakdown(pack(Set.of(), List.of(hint("00000000000a", LOANS, "donut", "Status")), LOAN_SRC), two).kind()).isEqualTo("table");
    }

    @Test
    void aHintCanNeverReferenceAMaskedField() {
        var masked = pack(Set.of("Loans.Status"), List.of(hint("00000000000a", LOANS, "bar", "Status")), LOAN_SRC);
        var in = engine.build(masked, "1", threeStatuses()).insights();
        assertThat(in.charts()).noneMatch(c -> c.id().startsWith("hint:"));
        assertThat(in.charts()).filteredOn(c -> "breakdown".equals(c.id())).allSatisfy(c -> {
            assertThat(c.points()).isEmpty();
            assertThat(c.state()).isNotEqualTo(Insights.State.OK);
        });
        // A hint on an unmasked field of the same source cannot smuggle the masked one in either.
        var mixed = hint("00000000000b", LOANS, "bar", "Kind", "Status");
        var in2 = engine.build(pack(Set.of("Loans.Status"), List.of(mixed), LOAN_SRC), "1", threeStatuses()).insights();
        assertThat(in2.charts()).noneMatch(c -> c.id().startsWith("hint:"));
    }

    @Test
    void aHintOnAnotherSourceAddsItsChartAfterTheRulesCharts() {
        var crm = threeStatuses();
        crm.related.put("Deposits?Holder=1", List.of(row("Open", null), row("Open", null), row("Frozen", null), row("Shut", null)));
        var p = pack(Set.of(), List.of(hint("000000000009", "Deposits|lookup:Holder", "bar", "Status")), LOAN_SRC, DEPOSIT_SRC);
        var charts = engine.build(p, "1", crm).insights().charts();
        assertThat(charts).extracting(Insights.Chart::id).contains("breakdown", "hint:000000000009");
        var added = charts.stream().filter(c -> "hint:000000000009".equals(c.id())).findFirst().orElseThrow();
        assertThat(added.kind()).isEqualTo("bar");
        assertThat(added.title()).startsWith("Deposits");
        assertThat(charts.stream().filter(c -> "breakdown".equals(c.id())).findFirst().orElseThrow().kind()).isEqualTo("donut");
        assertThat(charts.size()).isLessThanOrEqualTo(4);
    }

    @Test
    void malformedHintsInALayoutAreIgnored() {
        var layout = new ArrayList<Map<String, Object>>();
        layout.add(Map.of("id", "x"));
        layout.add(hint("00000000000a", LOANS, "pie", "Status"));
        layout.add(hint("00000000000a", LOANS, "bar"));
        assertThat(breakdown(pack(Set.of(), layout, LOAN_SRC), threeStatuses()).kind()).isEqualTo("donut");
        assertThat(ChartHint.from(Map.of("chartHints", "nonsense"))).isEmpty();
        assertThat(ChartHint.from(null)).isEmpty();
    }

    // ---------------- setup: accept, nothing live until publish, publish validation

    private final InMemoryPackStore store = new InMemoryPackStore();
    private final AiLayoutServiceTest.FakeAdvisor advisor = new AiLayoutServiceTest.FakeAdvisor();
    private final SetupService setup = new SetupService(new SchemaScanner(), new AutoMapper(), store, EngineTest.PROPS,
            new AiLayoutService(advisor, new AiProperties(true, null, null, null, null, null, null, null, 2000, 10, 3, 600), Clock.systemUTC()));

    private HoldingSource scannedLoans() {
        var probe = new SetupService(new SchemaScanner(), new AutoMapper(), new InMemoryPackStore(), EngineTest.PROPS);
        probe.scan("bank1", SetupConfigTest.bank());
        return probe.effectiveDraft("bank1").holdings().stream().filter(h -> "Loans".equals(h.module())).findFirst().orElseThrow();
    }

    private String scanWithSuggestion() {
        var h = scannedLoans();
        advisor.text = "[" + AiLayoutServiceTest.proposal(h.module() + "|" + h.relatedList(), "bar", h.statusField()) + "]";
        setup.scan("bank1", SetupConfigTest.bank());
        return setup.draftView("bank1").aiSuggestions().accepted().getFirst().id();
    }

    @Test
    void acceptingASuggestionStoresAHintInTheDraftAndChangesNothingLive() {
        var id = scanWithSuggestion();
        setup.publish("bank1", setup.draftView("bank1").revision(), "first", "admin");
        var liveBefore = store.find("bank1").orElseThrow();
        assertThat(ChartHint.from(liveBefore.layout())).isEmpty();

        var revision = setup.draftView("bank1").revision();
        var view = setup.overrides("bank1", revision, List.of(ConfigOp.acceptChartHint(id)), "admin");

        assertThat(ChartHint.from(view.pack().layout())).singleElement().satisfies(h -> {
            assertThat(h.id()).isEqualTo(id);
            assertThat(h.kind()).isEqualTo("bar");
            assertThat(h.sourceId()).startsWith("Loans|");
        });
        assertThat(view.overrides()).singleElement().satisfies(op -> assertThat(op.op()).isEqualTo("ACCEPT_CHART_HINT"));
        assertThat(store.find("bank1").orElseThrow()).as("the live pack is untouched").isEqualTo(liveBefore);
        assertThat(setup.validate("bank1").ok()).isTrue();

        setup.publish("bank1", view.revision(), "with hint", "admin");
        assertThat(ChartHint.from(store.find("bank1").orElseThrow().layout())).hasSize(1);
        // Accepting again does not duplicate it.
        var again = setup.overrides("bank1", setup.draftView("bank1").revision(), List.of(ConfigOp.acceptChartHint(id)), "admin");
        assertThat(ChartHint.from(again.pack().layout())).hasSize(1);
    }

    @Test
    void anAcceptedHintCanBeRemovedAgainAndTheSuggestionStaysAvailable() {
        var id = scanWithSuggestion();
        setup.overrides("bank1", setup.draftView("bank1").revision(), List.of(ConfigOp.acceptChartHint(id)), "admin");
        var removed = setup.overrides("bank1", setup.draftView("bank1").revision(), List.of(ConfigOp.removeChartHint(id)), "admin");
        assertThat(ChartHint.from(removed.pack().layout())).isEmpty();
        assertThat(removed.aiSuggestions().accepted()).extracting(a -> a.id()).contains(id);
        // Removing one that is not in the draft changes nothing; a malformed id is a bad request.
        var again = setup.overrides("bank1", setup.draftView("bank1").revision(), List.of(ConfigOp.removeChartHint(id)), "admin");
        assertThat(ChartHint.from(again.pack().layout())).isEmpty();
        assertThatThrownBy(() -> setup.overrides("bank1", setup.draftView("bank1").revision(), List.of(ConfigOp.removeChartHint("../x")), "a"))
                .isInstanceOf(IllegalArgumentException.class);
        // It can be accepted again afterwards.
        var back = setup.overrides("bank1", setup.draftView("bank1").revision(), List.of(ConfigOp.acceptChartHint(id)), "admin");
        assertThat(ChartHint.from(back.pack().layout())).hasSize(1);
    }

    @Test
    void anUnknownRejectedOrMissingSuggestionIdIsABadRequest() {
        scanWithSuggestion();
        var revision = setup.draftView("bank1").revision();
        assertThatThrownBy(() -> setup.overrides("bank1", revision, List.of(ConfigOp.acceptChartHint("nope")), "a"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> setup.overrides("bank1", revision, List.of(ConfigOp.acceptChartHint(null)), "a"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(setup.draftView("bank1").revision()).as("a refused op stores nothing").isEqualTo(revision);
    }

    @Test
    void aHintSentByTheClientIsIgnoredOnlyAServerSuggestionCanBeAccepted() {
        scanWithSuggestion();
        var forged = new ChartHint("zzz", "Loans|lookup:Borrower", "bar", List.of("Loan_Account_Number"), null, "forged");
        var op = new ConfigOp("ACCEPT_CHART_HINT", null, null, null, null, null, null, null, null, null, forged);
        assertThatThrownBy(() -> setup.overrides("bank1", setup.draftView("bank1").revision(), List.of(op), "a"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aHintForAFieldThatIsMaskedLaterIsRejectedAtPublish() {
        var id = scanWithSuggestion();
        var h = scannedLoans();
        var v = setup.overrides("bank1", setup.draftView("bank1").revision(), List.of(ConfigOp.acceptChartHint(id)), "a");
        var masked = setup.overrides("bank1", v.revision(), List.of(ConfigOp.addMask("Loans." + h.statusField())), "a");

        var check = setup.validate("bank1");
        assertThat(check.ok()).isFalse();
        assertThat(check.errors()).anySatisfy(e -> {
            assertThat(e.where()).contains("chartHints");
            assertThat(e.message()).contains("masked");
        });
        assertThatThrownBy(() -> setup.publish("bank1", masked.revision(), "n", "a")).isInstanceOfSatisfying(ApiAccessException.class,
                e -> assertThat(e.status().value()).isEqualTo(422));
    }

    @Test
    void aHintNamingAFieldNotInThePackIsRejectedByTheValidator() {
        scanWithSuggestion();
        var schema = store.config().latestSnapshot("bank1").orElseThrow();
        var base = setup.effectiveDraft("bank1");
        var layout = new HashMap<String, Object>(base.layout());
        var h = scannedLoans();
        var id = h.module() + "|" + h.relatedList();
        layout.put("chartHints", List.of(
                hint("aaaaaaaaaaaa", id, "bar", "No_Such_Field"),
                hint("bbbbbbbbbbbb", "Nowhere|lookup:X", "bar", "Name"),
                hint("cccccccccccc", id, "bar", "Loan_Account_Number"),
                hint("dddddddddddd", id, "pie", h.statusField()),
                hint("eeeeeeeeeeee", id, "bar", h.statusField())));
        var pack = new DomainPack(base.tenantId(), base.domain(), base.confidence(), base.status(), base.customer(), base.holdings(),
                base.timeline(), base.maskedFields(), layout, base.evidence(), base.contacts());

        var result = new ConfigValidator().validate(pack, schema, base.maskedFields());

        var where = result.errors().stream().map(e -> e.where()).toList();
        assertThat(where).anyMatch(w -> w.contains("chartHints[aaaaaaaaaaaa]")).anyMatch(w -> w.contains("chartHints[bbbbbbbbbbbb]"))
                .anyMatch(w -> w.contains("chartHints[cccccccccccc]"));
        // A hint with an unknown kind is malformed: it is not carried, and the pack is told so (it would not publish).
        assertThat(where).contains("layout.chartHints");
        assertThat(where).noneMatch(w -> w.contains("chartHints[eeeeeeeeeeee]"));
    }

    @Test
    void theEffectiveDraftWithAnAcceptedHintDrivesThePreviewChart() {
        var id = scanWithSuggestion();
        var view = setup.overrides("bank1", setup.draftView("bank1").revision(), List.of(ConfigOp.acceptChartHint(id)), "a");
        var h = scannedLoans();
        var crm = new FakeCrm();
        crm.records.put("Contacts/1", Map.of("Full_Name", "Asha Rao"));
        // The effective draft pack carries the hint; rows are made up. The rules would draw a donut for 3 statuses.
        var rows = List.<Map<String, Object>>of(
                Map.of("id", "1", "Name", "a", h.statusField(), "S1"), Map.of("id", "2", "Name", "b", h.statusField(), "S1"),
                Map.of("id", "3", "Name", "c", h.statusField(), "S2"), Map.of("id", "4", "Name", "d", h.statusField(), "S3"));
        crm.related.put("Loans?" + h.relatedList().substring("lookup:".length()) + "=1", rows);
        var pack = view.pack();
        var charts = engine.build(pack, "1", crm).insights().charts();
        assertThat(charts).filteredOn(c -> "breakdown".equals(c.id())).singleElement().satisfies(c -> {
            assertThat(c.state()).isEqualTo(Insights.State.OK);
            assertThat(c.points()).hasSize(3);
            assertThat(c.kind()).as("the rules alone would draw a donut for three statuses").isEqualTo("bar");
        });
    }

    // ---------------- legacy approve must not let a client supply hints

    private DomainPack withLayoutHints(DomainPack base, List<Map<String, Object>> hints) {
        var layout = new HashMap<String, Object>(base.layout());
        layout.put("chartHints", hints);
        return new DomainPack(base.tenantId(), base.domain(), base.confidence(), base.status(), base.customer(), base.holdings(),
                base.timeline(), base.maskedFields(), layout, base.evidence(), base.contacts());
    }

    @Test
    void aHintInTheBodyOfALegacyApproveIsNeverPublished() {
        scanWithSuggestion();
        var h = scannedLoans();
        var src = h.module() + "|" + h.relatedList();
        var forged = hint("not-hex", src, "bar", h.statusField());
        forged.put("reason", "<script>alert(1)</script>");
        var longReason = hint("0123456789ab", src, "bar", h.statusField());
        longReason.put("reason", "r".repeat(500));
        var wellFormed = hint("abcdef012345", src, "bar", h.statusField());   // right shape, but the server never accepted it
        var edited = withLayoutHints(setup.effectiveDraft("bank1"), List.of(forged, longReason, wellFormed));

        setup.approve("bank1", edited, "admin");

        assertThat(ChartHint.from(store.find("bank1").orElseThrow().layout())).isEmpty();
    }

    @Test
    void aHintAcceptedThroughTheOpSurvivesApprove() {
        var id = scanWithSuggestion();
        setup.overrides("bank1", setup.draftView("bank1").revision(), List.of(ConfigOp.acceptChartHint(id)), "admin");
        setup.approve("bank1", null, "admin");
        assertThat(ChartHint.from(store.find("bank1").orElseThrow().layout())).singleElement().satisfies(x -> assertThat(x.id()).isEqualTo(id));
    }

    @Test
    void aHintWithABadIdOrReasonIsNotWellFormed() {
        var ok = new ChartHint("0123456789ab", "S|x", "bar", List.of("F"), null, "fine reason");
        assertThat(ok.wellFormed()).isTrue();
        assertThat(new ChartHint("0123456789ab", "S|x", "bar", List.of("F"), null, "").wellFormed()).isTrue();
        assertThat(new ChartHint("h1", "S|x", "bar", List.of("F"), null, "r").wellFormed()).isFalse();
        assertThat(new ChartHint("0123456789AB", "S|x", "bar", List.of("F"), null, "r").wellFormed()).isFalse();
        assertThat(new ChartHint("0123456789abc", "S|x", "bar", List.of("F"), null, "r").wellFormed()).isFalse();
        assertThat(new ChartHint("0123456789ab", "S|x", "bar", List.of("F"), null, "a<b").wellFormed()).isFalse();
        assertThat(new ChartHint("0123456789ab", "S|x", "bar", List.of("F"), null, "a>b").wellFormed()).isFalse();
        assertThat(new ChartHint("0123456789ab", "S|x", "bar", List.of("F"), null, "r".repeat(201)).wellFormed()).isFalse();
        assertThat(new ChartHint("0123456789ab", "S|x", "bar", List.of("F"), null, "a\nb").wellFormed()).isFalse();
    }
}
