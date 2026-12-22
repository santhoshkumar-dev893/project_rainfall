package com.c360;

import static com.c360.FakeCrm.f;
import static com.c360.FakeCrm.lookup;
import static com.c360.FakeCrm.pick;
import static com.c360.model.Insights.State.FAILED;
import static com.c360.model.Insights.State.HIDDEN;
import static com.c360.model.Insights.State.MIXED_CURRENCY;
import static com.c360.model.Insights.State.NOT_ENOUGH;
import static com.c360.model.Insights.State.NOT_PERMITTED;
import static com.c360.model.Insights.State.NO_DATA;
import static com.c360.model.Insights.State.OK;
import static org.assertj.core.api.Assertions.assertThat;

import com.c360.engine.Customer360Engine;
import com.c360.model.Insights;
import com.c360.pack.DomainPack;
import com.c360.pack.DomainPack.HoldingSource;
import com.c360.pack.DomainPack.TimelineSource;
import com.c360.pack.InMemoryPackStore;
import com.c360.setup.AutoMapper;
import com.c360.setup.SchemaScanner;
import com.c360.zoho.CrmUpstreamException;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** KPI tiles and charts computed from the rows the 360 already fetched. All data is made up. */
class InsightsTest {
    private static final LocalDate TODAY = LocalDate.now();
    private final Customer360Engine engine = new Customer360Engine(new InMemoryPackStore(), EngineTest.PROPS);

    private static HoldingSource source(String module, String concept, String value, String currency, String date) {
        return new HoldingSource(module, "lookup:Holder", module, "Name", value, "Status", null, null, concept, null, currency, date);
    }

    private static final HoldingSource LOANS = source("Loans", "loans", "Outstanding_Amount", "Currency", null);
    private static final HoldingSource DEPOSITS = source("Deposits", "deposits", "Deposit_Amount", "Currency", null);
    private static final HoldingSource RENEWALS = source("Renewals", "renewals", "Renewal_Premium", null, "Renewal_Date");
    private static final TimelineSource CALLS = new TimelineSource("Calls", "lookup:Who_Id", "CALL", "At", "Subject", null);
    private static final TimelineSource CASES = new TimelineSource("Cases", "lookup:Who_Id", "CASE", "At", "Subject", null);

    private static DomainPack pack(Set<String> masked, List<HoldingSource> holdings, List<TimelineSource> timeline) {
        return new DomainPack("t", "banking", 1, DomainPack.Status.APPROVED,
                new DomainPack.CustomerSource("Contacts", Map.of("displayName", "Full_Name")),
                holdings, timeline, masked, Map.of(), List.of());
    }

    private static FakeCrm org() {
        var crm = new FakeCrm();
        crm.records.put("Contacts/1", Map.of("Full_Name", "Asha Rao"));
        return crm;
    }

    private static void rows(FakeCrm crm, String module, Map<String, Object>... rows) {
        crm.related.put(module + "?" + ("Calls".equals(module) || "Cases".equals(module) ? "Who_Id" : "Holder") + "=1", List.of(rows));
    }

    private static Map<String, Object> money(String field, Object value, String status, String currency) {
        var row = new java.util.HashMap<String, Object>(Map.of("id", "9", "Name", "x", field, value, "Status", status));
        if (currency != null) row.put("Currency", currency);
        return row;
    }

    private Insights build(DomainPack pack, FakeCrm crm) {
        return engine.build(pack, "1", crm).insights();
    }

    private static Insights.Kpi kpi(Insights in, String id) {
        return in.kpis().stream().filter(k -> k.id().equals(id)).findFirst().orElseThrow();
    }

    private static Insights.Chart chart(Insights in, String id) {
        return in.charts().stream().filter(c -> c.id().equals(id)).findFirst().orElseThrow();
    }

    @Test
    void totalsEachSourceSeparatelyAndNeverAddsLoansToDeposits() {
        var crm = org();
        rows(crm, "Loans", money("Outstanding_Amount", 100, "Active", "INR"), money("Outstanding_Amount", 250.50, "Closed", "INR"));
        rows(crm, "Deposits", money("Deposit_Amount", 40, "Active", "INR"));
        var in = build(pack(Set.of(), List.of(LOANS, DEPOSITS), List.of()), crm);

        var loans = kpi(in, "Loans|lookup:Holder");
        assertThat(loans.measure()).isEqualTo("Outstanding Amount");
        assertThat(loans.count()).isEqualTo(2);
        assertThat(loans.amounts()).singleElement().satisfies(a -> {
            assertThat(a.currency()).isEqualTo("INR");
            assertThat(a.value()).isEqualByComparingTo("350.50");
        });
        assertThat(kpi(in, "Deposits|lookup:Holder").amounts()).singleElement()
                .satisfies(a -> assertThat(a.value()).isEqualByComparingTo("40"));
        assertThat(in.kpis()).hasSize(2);
        var amounts = chart(in, "amounts");
        assertThat(amounts.state()).isEqualTo(OK);
        assertThat(amounts.points()).extracting(Insights.Point::label)
                .containsExactly("Loans: Outstanding Amount", "Deposits: Deposit Amount");
        var statuses = chart(in, "breakdown");
        assertThat(statuses.title()).isEqualTo("Loans by status");
        assertThat(statuses.points()).extracting(Insights.Point::label).containsExactlyInAnyOrder("Active", "Closed");
    }

    @Test
    void neverSumsMixedCurrencies() {
        var crm = org();
        rows(crm, "Loans", money("Outstanding_Amount", 100, "Active", "INR"), money("Outstanding_Amount", 5, "Active", "USD"));
        rows(crm, "Deposits", money("Deposit_Amount", 40, "Active", "INR"));
        var in = build(pack(Set.of(), List.of(LOANS, DEPOSITS), List.of()), crm);

        var loans = kpi(in, "Loans|lookup:Holder");
        assertThat(loans.state()).isEqualTo(MIXED_CURRENCY);
        assertThat(loans.amounts()).extracting(Insights.Amount::currency).containsExactly("INR", "USD");
        assertThat(loans.amounts()).extracting(a -> a.value().intValue()).containsExactly(100, 5);
        assertThat(chart(in, "amounts").state()).isEqualTo(MIXED_CURRENCY);
        assertThat(chart(in, "amounts").points()).isEmpty();
    }

    @Test
    void aRowWithoutACurrencyIsLeftOutOfATotalThatHasOne() {
        var crm = org();
        rows(crm, "Loans", money("Outstanding_Amount", 100, "Active", "INR"), money("Outstanding_Amount", 7, "Active", null));
        var loans = kpi(build(pack(Set.of(), List.of(LOANS), List.of()), crm), "Loans|lookup:Holder");
        assertThat(loans.amounts()).singleElement().satisfies(a -> assertThat(a.value()).isEqualByComparingTo("100"));
        assertThat(loans.partial()).isTrue();
    }

    @Test
    void nothingIsDerivedFromMaskedFields() {
        var crm = org();
        rows(crm, "Loans", money("Outstanding_Amount", 987654, "SecretStatus", "INR"), money("Outstanding_Amount", 1, "OtherSecret", "INR"));
        rows(crm, "Renewals", Map.of("id", "3", "Name", "x", "Renewal_Premium", 10, "Renewal_Date", TODAY.plusDays(5).toString()));
        rows(crm, "Calls", Map.of("Subject", "s", "At", TODAY + "T10:00:00+05:30"));
        var in = build(pack(Set.of("Loans.Outstanding_Amount", "Loans.Status", "Renewals.Renewal_Date", "Calls.At"),
                List.of(LOANS, RENEWALS), List.of(CALLS)), crm);

        var loans = kpi(in, "Loans|lookup:Holder");
        assertThat(loans.state()).isEqualTo(HIDDEN);
        assertThat(loans.amounts()).isEmpty();
        assertThat(loans.count()).isEqualTo(2);
        var due = kpi(in, "due:Renewals|lookup:Holder");
        assertThat(due.state()).isEqualTo(HIDDEN);
        assertThat(due.count()).isNull();
        assertThat(chart(in, "activity").state()).isEqualTo(HIDDEN);
        assertThat(chart(in, "activity").points()).isEmpty();
        // Renewals has an unmasked status, so the breakdown can only come from there.
        assertThat(in.toString()).doesNotContain("987654").doesNotContain("SecretStatus").doesNotContain("OtherSecret");
    }

    @Test
    void aMaskedCurrencyFieldHidesTheTotals() {
        var crm = org();
        rows(crm, "Loans", money("Outstanding_Amount", 100, "Active", "INR"));
        var loans = kpi(build(pack(Set.of("Loans.Currency"), List.of(LOANS), List.of()), crm), "Loans|lookup:Holder");
        assertThat(loans.state()).isEqualTo(HIDDEN);
        assertThat(loans.amounts()).isEmpty();
    }

    @Test
    void failedDeniedAndEmptySourcesAreStatesNotZeroes() {
        var crm = org();
        crm.failing.put("Loans?Holder=1", new CrmUpstreamException(CrmUpstreamException.Kind.ERROR));
        crm.failing.put("Deposits?Holder=1", new CrmUpstreamException(CrmUpstreamException.Kind.NO_PERMISSION));
        var in = build(pack(Set.of(), List.of(LOANS, DEPOSITS, RENEWALS), List.of()), crm);

        assertThat(kpi(in, "Loans|lookup:Holder").state()).isEqualTo(FAILED);
        assertThat(kpi(in, "Loans|lookup:Holder").count()).isNull();
        assertThat(kpi(in, "Loans|lookup:Holder").amounts()).isEmpty();
        assertThat(kpi(in, "Deposits|lookup:Holder").state()).isEqualTo(NOT_PERMITTED);
        assertThat(kpi(in, "Renewals|lookup:Holder").state()).isEqualTo(NO_DATA);
        assertThat(kpi(in, "Renewals|lookup:Holder").amounts()).isEmpty();
        assertThat(chart(in, "amounts").state()).isEqualTo(FAILED);
        assertThat(chart(in, "amounts").points()).isEmpty();
    }

    @Test
    void aTruncatedOrFailedSourceMakesTotalsAndChartsPartial() {
        var crm = org();
        rows(crm, "Loans", money("Outstanding_Amount", 100, "Active", "INR"));
        rows(crm, "Deposits", money("Deposit_Amount", 40, "Active", "INR"));
        rows(crm, "Calls", Map.of("Subject", "s", "At", TODAY + "T10:00:00+05:30"));
        crm.truncated.add("Loans?Holder=1");
        crm.failing.put("Cases?Who_Id=1", new CrmUpstreamException(CrmUpstreamException.Kind.ERROR));
        var in = build(pack(Set.of(), List.of(LOANS, DEPOSITS), List.of(CALLS, CASES)), crm);

        assertThat(kpi(in, "Loans|lookup:Holder").partial()).isTrue();
        assertThat(kpi(in, "Deposits|lookup:Holder").partial()).isFalse();
        assertThat(chart(in, "amounts").partial()).isTrue();
        assertThat(chart(in, "amounts").points()).extracting(Insights.Point::partial).containsExactly(true, false);
        assertThat(chart(in, "activity").partial()).isTrue();
        assertThat(chart(in, "activity").notes()).anyMatch(n -> n.contains("CASE"));
    }

    @Test
    void activityCountsTheLastTwelveMonthsFromAllFetchedRowsNotOnlyTheTimeline() {
        var crm = org();
        var calls = new java.util.ArrayList<Map<String, Object>>();
        for (int i = 0; i < 25; i++) calls.add(Map.of("Subject", "s", "At", TODAY + "T00:00:00+05:30"));
        calls.add(Map.of("Subject", "old", "At", TODAY.minusMonths(13) + "T00:00:00+05:30"));
        calls.add(Map.of("Subject", "future", "At", TODAY.plusMonths(2) + "T00:00:00+05:30"));
        crm.related.put("Calls?Who_Id=1", calls);
        var activity = chart(build(pack(Set.of(), List.of(), List.of(CALLS)), crm), "activity");

        assertThat(activity.points()).hasSize(12);
        assertThat(activity.points().getLast().label()).isEqualTo(TODAY.toString().substring(0, 7));
        assertThat(activity.points().getLast().value()).isEqualByComparingTo("25");
        assertThat(activity.points().stream().mapToInt(p -> p.value().intValue()).sum()).isEqualTo(25);
    }

    @Test
    void noActivityAndOneBarAreSaidNotDrawn() {
        var crm = org();
        rows(crm, "Loans", money("Outstanding_Amount", 100, "Active", "INR"));
        var in = build(pack(Set.of(), List.of(LOANS), List.of(CALLS)), crm);
        assertThat(chart(in, "amounts").state()).isEqualTo(NOT_ENOUGH);
        assertThat(chart(in, "breakdown").state()).isEqualTo(NOT_ENOUGH);
        assertThat(chart(in, "activity").state()).isEqualTo(NO_DATA);
        assertThat(chart(in, "activity").points()).isEmpty();
        assertThat(in.charts()).hasSizeLessThanOrEqualTo(3);
    }

    @Test
    void countsRenewalsDueInTheNextSixtyDays() {
        var crm = org();
        rows(crm, "Renewals",
                Map.of("id", "1", "Name", "a", "Renewal_Premium", 10, "Renewal_Date", TODAY.toString()),
                Map.of("id", "2", "Name", "b", "Renewal_Premium", 10, "Renewal_Date", TODAY.plusDays(60).toString()),
                Map.of("id", "3", "Name", "c", "Renewal_Premium", 10, "Renewal_Date", TODAY.plusDays(61).toString()),
                Map.of("id", "4", "Name", "d", "Renewal_Premium", 10, "Renewal_Date", TODAY.minusDays(1).toString()));
        var due = kpi(build(pack(Set.of(), List.of(RENEWALS), List.of()), crm), "due:Renewals|lookup:Holder");
        assertThat(due.count()).isEqualTo(2);
        assertThat(due.label()).isEqualTo("Renewals due in 60 days");
    }

    @Test
    void theScanMapsTheCurrencyAndRenewalDateFields() {
        var crm = FakeCrm.withBasics()
                .module("Policies", "Policies", f("Name", "Policy Name", "text"), f("Premium", "Premium", "currency"),
                        f("Sum_Assured", "Sum Assured", "currency"), f("Nominee", "Nominee", "text"),
                        f("Issue_Date", "Issue Date", "date"), f("Renewal_Date", "Renewal Date", "date"),
                        pick("Currency", "Currency", "INR", "USD"), lookup("Holder", "Policyholder", "Contacts"));
        var pack = new AutoMapper().propose("t", new SchemaScanner().scan(crm));
        assertThat(pack.holdings()).singleElement().satisfies(h -> {
            assertThat(h.currencyField()).isEqualTo("Currency");
            assertThat(h.dateField()).isEqualTo("Renewal_Date");
        });
        assertThat(pack.layout().toString()).contains("insights");
    }

    @Test
    void anApprovedEditCannotDropTheCurrencyCheck() {
        var crm = FakeCrm.withBasics()
                .module("Loans", "Loans", f("Name", "Loan Name", "text"), f("Outstanding_Amount", "Outstanding Amount", "currency"),
                        pick("Currency", "Currency", "INR", "USD"), lookup("Holder", "Borrower", "Contacts"));
        var setup = new com.c360.setup.SetupService(new SchemaScanner(), new AutoMapper(), new InMemoryPackStore(), EngineTest.PROPS);
        var p = setup.scan("t", crm);
        var stripped = p.holdings().stream().map(h -> new HoldingSource(h.module(), h.relatedList(), h.label(), h.nameField(),
                h.valueField(), h.statusField(), h.typeField(), h.refField(), h.concept())).toList();
        var approved = setup.approve("t", new DomainPack("t", p.domain(), p.confidence(), p.status(), p.customer(), stripped,
                p.timeline(), p.maskedFields(), p.layout(), p.evidence()));
        assertThat(approved.holdings()).singleElement().satisfies(h -> assertThat(h.currencyField()).isEqualTo("Currency"));
    }

    @Test
    void theRowQueryAsksForTheCurrencyAndDateInTheSameCall() {
        var crm = org();
        build(pack(Set.of(), List.of(source("Loans", "loans", "Outstanding_Amount", "Currency", "Due_On")), List.of()), crm);
        assertThat(crm.requested).containsExactly("Name,Outstanding_Amount,Status,Currency,Due_On");
    }

    @Test
    void currencyValuesThatAreNotCodesAreNeverAddedUp() {
        var crm = org();
        rows(crm, "Loans", money("Outstanding_Amount", 100, "Active", "Rupee"), money("Outstanding_Amount", 5, "Active", "Dollar"));
        rows(crm, "Deposits", money("Deposit_Amount", 40, "Active", "INR"));
        var in = build(pack(Set.of(), List.of(LOANS, DEPOSITS), List.of()), crm);

        var loans = kpi(in, "Loans|lookup:Holder");
        assertThat(loans.state()).isEqualTo(MIXED_CURRENCY);
        assertThat(loans.amounts()).isEmpty();
        assertThat(loans.notes()).contains("Currency values are not recognised codes, so amounts are not added.");
        assertThat(chart(in, "amounts").state()).isEqualTo(MIXED_CURRENCY);
        assertThat(chart(in, "amounts").points()).isEmpty();
    }

    @Test
    void aBlankCurrencyStillMeansTheOrgsOwnCurrency() {
        var crm = org();
        rows(crm, "Loans", money("Outstanding_Amount", 100, "Active", " "), money("Outstanding_Amount", 5, "Active", null));
        var loans = kpi(build(pack(Set.of(), List.of(LOANS), List.of()), crm), "Loans|lookup:Holder");
        assertThat(loans.state()).isEqualTo(OK);
        assertThat(loans.amounts()).singleElement().satisfies(a -> assertThat(a.value()).isEqualByComparingTo("105"));
    }

    @Test
    void aMaskedDateFieldStaysPublishableAndNeverLeavesTheServer() {
        var crm = FakeCrm.withBasics()
                .module("Renewals", "Policy Renewals", f("Name", "Name", "text"), f("Renewal_Premium", "Renewal Premium", "currency"),
                        f("Renewal_Date", "Renewal Date", "date"), lookup("Holder", "Policyholder", "Contacts"));
        crm.records.put("Contacts/1", Map.of("Full_Name", "Asha Rao"));
        var date = TODAY.plusDays(5).toString();
        crm.related.put("Renewals?Holder=1", List.of(Map.of("id", "9", "Name", "x", "Renewal_Premium", 10, "Renewal_Date", date)));
        var store = new InMemoryPackStore();
        var setup = new com.c360.setup.SetupService(new SchemaScanner(), new AutoMapper(), store, EngineTest.PROPS);
        setup.scan("t", crm);
        var view = setup.draftView("t");
        view = setup.overrides("t", view.revision(), List.of(com.c360.pack.ConfigOp.addMask("Renewals.Renewal_Date")), "a");
        setup.publish("t", view.revision(), null, "a");
        view = setup.draftView("t");
        view = setup.overrides("t", view.revision(), List.of(com.c360.pack.ConfigOp.setLabel("Renewals|lookup:Holder", "Renewals")), "a");
        setup.publish("t", view.revision(), null, "a");

        var c360 = new Customer360Engine(store, EngineTest.PROPS).build("t", "1", crm);
        assertThat(c360.holdings()).singleElement().satisfies(h -> assertThat(h.attributes()).doesNotContainKey("due"));
        assertThat(kpi(c360.insights(), "due:Renewals|lookup:Holder").state()).isEqualTo(HIDDEN);
    }

    // ---- chart selection (ChartPlanner wired into the builder)

    @Test
    void aFewStatusesBecomeADonutWithAReasonAndTheOldFieldsStayInTheJson() {
        var crm = org();
        rows(crm, "Loans", money("Outstanding_Amount", 1, "Active", "INR"), money("Outstanding_Amount", 1, "Active", "INR"),
                money("Outstanding_Amount", 1, "Closed", "INR"), money("Outstanding_Amount", 1, "Pending", "INR"));
        var in = build(pack(Set.of(), List.of(LOANS), List.of()), crm);
        var breakdown = chart(in, "breakdown");
        assertThat(breakdown.kind()).isEqualTo("donut");
        assertThat(breakdown.why()).isNotBlank();
        assertThat(breakdown.fallback()).isEqualTo("bar");
        var json = tools.jackson.databind.json.JsonMapper.builder().build().valueToTree(breakdown);
        for (var key : List.of("id", "title", "kind", "unit", "currency", "state", "partial", "points", "notes", "why", "fallback", "columns")) {
            assertThat(json.has(key)).as(key).isTrue();
        }
        assertThat(new Insights.Chart("i", "t", "bar", "count", null, OK, false, List.of(), List.of()).columns()).isEmpty();
    }

    @Test
    void twoRecordsAreATableNotAChartAndSourcesAreNeverADonut() {
        var crm = org();
        rows(crm, "Loans", money("Outstanding_Amount", 100, "Active", "INR"), money("Outstanding_Amount", 250, "Closed", "INR"));
        rows(crm, "Deposits", money("Deposit_Amount", 40, "Active", "INR"));
        var in = build(pack(Set.of(), List.of(LOANS, DEPOSITS), List.of()), crm);
        assertThat(chart(in, "breakdown").kind()).isEqualTo("table");
        assertThat(chart(in, "breakdown").columns()).containsExactly("Status", "Records");
        assertThat(chart(in, "amounts").kind()).isEqualTo("bar");
        assertThat(in.charts()).hasSizeLessThanOrEqualTo(com.c360.engine.ChartPlanner.MAX_CHARTS);
    }

    @Test
    void twelveMonthsOfActivityIsALineAndOneValueIsATile() {
        var crm = org();
        var calls = new java.util.ArrayList<Map<String, Object>>();
        for (int i = 0; i < 6; i++) calls.add(Map.of("Subject", "s", "At", TODAY.minusMonths(i) + "T00:00:00+05:30"));
        crm.related.put("Calls?Who_Id=1", calls);
        rows(crm, "Loans", money("Outstanding_Amount", 100, "Active", "INR"));
        var in = build(pack(Set.of(), List.of(LOANS), List.of(CALLS)), crm);
        assertThat(chart(in, "activity").kind()).isEqualTo("line");
        assertThat(chart(in, "activity").points()).hasSize(12);
        assertThat(chart(in, "amounts").kind()).isEqualTo("kpi");
        assertThat(chart(in, "amounts").state()).isEqualTo(NOT_ENOUGH);
    }

    @Test
    void aMaskedFieldsValuesAndLabelsNeverReachAChartPointOrTable() {
        var crm = org();
        // Loans.Status is masked; Deposits has two plain records, which become a table.
        rows(crm, "Loans", money("Outstanding_Amount", 5, "LoanSecretStatus", "INR"), money("Outstanding_Amount", 6, "LoanSecretStatus", "INR"),
                money("Outstanding_Amount", 7, "OtherLoanSecret", "INR"));
        rows(crm, "Deposits", money("Deposit_Amount", 40, "Active", "INR"), money("Deposit_Amount", 9, "Closed", "INR"));
        var in = build(pack(Set.of("Loans.Status"), List.of(LOANS, DEPOSITS), List.of()), crm);
        var breakdown = chart(in, "breakdown");
        assertThat(breakdown.title()).isEqualTo("Deposits by status");
        assertThat(breakdown.kind()).isEqualTo("table");
        assertThat(in.charts().toString()).doesNotContain("LoanSecretStatus").doesNotContain("OtherLoanSecret");
        assertThat(in.toString()).doesNotContain("LoanSecretStatus").doesNotContain("OtherLoanSecret");
    }
}
