package com.c360;

import static com.c360.model.Insights.State.NO_DATA;
import static com.c360.model.Insights.State.OK;
import static org.assertj.core.api.Assertions.assertThat;

import com.c360.engine.ChartPlanner;
import com.c360.engine.ChartPlanner.Shape;
import com.c360.engine.ChartPlanner.Stats;
import com.c360.engine.ChartSpecValidator;
import com.c360.engine.ChartSpecValidator.Allowed;
import com.c360.engine.ChartSpecValidator.Proposal;
import com.c360.engine.ChartSpecValidator.Verdict;
import com.c360.model.Insights.Point;
import com.c360.model.Insights.State;
import com.c360.pack.DomainPack;
import com.c360.pack.DomainPack.CustomerSource;
import com.c360.pack.DomainPack.HoldingSource;
import com.c360.pack.DomainPack.TimelineSource;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** A layout proposed from outside is checked against the data and the pack before anything is drawn. */
class ChartSpecValidatorTest {
    private static final String LOANS = "Loans|lookup:Holder";
    private static final Allowed ALLOWED = new Allowed(
            Map.of(LOANS, Set.of("Status", "Type", "Outstanding_Amount", "Opened")), Set.of("Loans.Secret", "Loans.Account_Number"));

    private static List<Point> points(long... values) {
        var out = new ArrayList<Point>();
        for (int i = 0; i < values.length; i++) out.add(new Point("k" + i, BigDecimal.valueOf(values[i]), false));
        return out;
    }

    private static Stats stats(Shape shape, State state, boolean mixed, int span, long... values) {
        return new Stats("c", LOANS, shape, "T", "Status", "Records", "count", null, mixed, state, false, 50, span,
                points(values), List.of("Loans.Status"), List.of());
    }

    private static Stats categories(long... values) { return stats(Shape.CATEGORY, OK, false, 0, values); }

    private static Proposal proposal(String kind, int categories) {
        return new Proposal(kind, LOANS, List.of("Status"), null, 1, categories);
    }

    private static Verdict one(Proposal p, Stats s) {
        var out = ChartSpecValidator.validate(List.of(p), List.of(s), ALLOWED);
        assertThat(out).hasSize(1);
        return out.getFirst();
    }

    private static void rejected(Verdict v, String reasonPart) {
        assertThat(v.accepted()).as(v.reason()).isFalse();
        assertThat(v.reason()).containsIgnoringCase(reasonPart);
    }

    @Test
    void acceptsAProposalThatFitsTheDataAndThePack() {
        var v = one(proposal("donut", 3), categories(5, 6, 7));
        assertThat(v.accepted()).isTrue();
        assertThat(v.reason()).isNotBlank();
    }

    @ParameterizedTest
    @CsvSource({"donut", "bar", "column", "line", "kpi", "table"})
    void everyKnownKindCanBeAcceptedWhenTheDataFitsIt(String kind) {
        var s = switch (kind) {
            case "column" -> stats(Shape.TIME, OK, false, 4, 1, 2, 3, 4);
            case "line" -> stats(Shape.TIME, OK, false, 8, 1, 2, 3, 4, 5, 6, 7, 8);
            default -> categories(5, 6, 7);
        };
        assertThat(one(proposal(kind, 0), s).accepted()).as(kind).isTrue();
    }

    @ParameterizedTest
    @CsvSource({"pie", "radar", "''", "DONUT", "3d-bar"})
    void rejectsAnUnknownKind(String kind) {
        rejected(one(proposal(kind, 3), categories(5, 6, 7)), "kind");
    }

    @Test
    void rejectsANullKind() {
        rejected(one(new Proposal(null, LOANS, List.of("Status"), null, 1, 3), categories(5, 6, 7)), "kind");
    }

    @Test
    void rejectsASourceThatIsNotInThePack() {
        var p = new Proposal("bar", "Ghosts|lookup:Holder", List.of("Status"), null, 1, 3);
        rejected(one(p, categories(5, 6, 7)), "source");
    }

    @Test
    void rejectsASourceTheStatisticsDoNotCover() {
        var allowed = new Allowed(Map.of(LOANS, Set.of("Status"), "Deposits|lookup:Holder", Set.of("Status")), Set.of());
        var p = new Proposal("bar", "Deposits|lookup:Holder", List.of("Status"), null, 1, 3);
        var v = ChartSpecValidator.validate(List.of(p), List.of(categories(5, 6, 7)), allowed).getFirst();
        rejected(v, "statistics");
    }

    @Test
    void rejectsAFieldThatIsNotInThePack() {
        rejected(one(new Proposal("bar", LOANS, List.of("Status", "Nope"), null, 1, 3), categories(5, 6, 7)), "not mapped");
    }

    @Test
    void rejectsAMaskedFieldEvenWhenItIsAlsoMapped() {
        rejected(one(new Proposal("bar", LOANS, List.of("Secret"), null, 1, 3), categories(5, 6, 7)), "masked");
        var withMapped = new Allowed(Map.of(LOANS, Set.of("Status", "Account_Number")), Set.of("Loans.Account_Number"));
        var v = ChartSpecValidator.validate(List.of(new Proposal("bar", LOANS, List.of("Account_Number"), null, 1, 3)),
                List.of(categories(5, 6, 7)), withMapped).getFirst();
        rejected(v, "masked");
    }

    @Test
    void rejectsAMeasureThatIsMaskedOrNotMapped() {
        rejected(one(new Proposal("bar", LOANS, List.of("Status"), "Secret", 1, 3), categories(5, 6, 7)), "masked");
        rejected(one(new Proposal("bar", LOANS, List.of("Status"), "Nope", 1, 3), categories(5, 6, 7)), "not mapped");
        // Mapped and unmasked, but the statistics are record counts, not Outstanding_Amount: nothing to judge it by.
        rejected(one(new Proposal("bar", LOANS, List.of("Status"), "Outstanding_Amount", 1, 3), categories(5, 6, 7)), "statistics");
    }

    private static Stats money(Shape shape, boolean mixed, long... values) {
        return new Stats("m", LOANS, shape, "T", "Status", "Outstanding_Amount", "money", null, mixed, OK, false, 50, 0,
                points(values), List.of("Loans.Status", "Loans.Outstanding_Amount"), List.of());
    }

    @Test
    void aNamedMeasureIsJudgedAgainstTheStatisticsOfThatMeasure() {
        var counts = categories(5, 6, 7);
        var amounts = money(Shape.CATEGORY, false, 5, -2, 7);
        var donutOfAmount = new Proposal("donut", LOANS, List.of("Status"), "Outstanding_Amount", 1, 3);
        var out = ChartSpecValidator.validate(List.of(donutOfAmount, proposal("donut", 3)), List.of(counts, amounts), ALLOWED);
        rejected(out.get(0), "negative");   // checked on the amounts, not on the positive counts
        assertThat(out.get(1).accepted()).isTrue();   // no measure means the record count
        var mixed = ChartSpecValidator.validate(List.of(donutOfAmount), List.of(counts, money(Shape.CATEGORY, true, 5, 6, 7)), ALLOWED);
        rejected(mixed.getFirst(), "currenc");
    }

    @Test
    void noMeasureNeverMatchesAMoneyStatisticAndNeverFallsBackToAnother() {
        rejected(one(proposal("bar", 3), money(Shape.CATEGORY, false, 5, 6, 7)), "statistics");
        rejected(one(new Proposal("bar", LOANS, List.of("Status"), "Outstanding_Amount", 1, 3), categories(5, 6, 7)), "statistics");
    }

    @Test
    void theCategoryCountComesFromTheStatisticsNotFromTheProposal() {
        var twelve = categories(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12);
        rejected(one(proposal("donut", 4), twelve), "slices");
        rejected(one(proposal("bar", 4), twelve), "too many");
        rejected(one(proposal("table", 4), twelve), "too many");
        // A claim above the cap is rejected even when the data would fit.
        rejected(one(proposal("bar", ChartPlanner.MAX_TOP_N + 2), categories(1, 2, 3)), "too many");
        rejected(one(proposal("donut", ChartPlanner.DONUT_MAX + 1), categories(1, 2, 3)), "slices");
    }

    @Test
    void aDonutIsOnlyForCategoriesNeverOverTimeOrAcrossSources() {
        rejected(one(proposal("donut", 3), stats(Shape.TIME, OK, false, 12, 1, 2, 3)), "categor");
        rejected(one(proposal("donut", 3), stats(Shape.SOURCES, OK, false, 0, 1, 2, 3)), "categor");
        var monthly = stats(Shape.TIME, OK, false, 12, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12);
        rejected(one(proposal("donut", 4), monthly), "categor");
    }

    @Test
    void rejectsAProposalWithNoFields() {
        rejected(one(new Proposal("bar", LOANS, List.of(), null, 1, 3), categories(5, 6, 7)), "field");
    }

    @Test
    void rejectsTooManySlicesAndTooManyBars() {
        rejected(one(proposal("donut", ChartPlanner.DONUT_MAX + 1), categories(1, 2, 3, 4, 5, 6, 7)), "slices");
        rejected(one(proposal("bar", ChartPlanner.MAX_TOP_N + 2), categories(1, 2, 3)), "too many");
        assertThat(one(proposal("bar", ChartPlanner.MAX_TOP_N + 1), categories(1, 2, 3)).accepted()).isTrue();
    }

    @Test
    void rejectsTooManySeriesAndAMultiSeriesDonut() {
        rejected(one(new Proposal("bar", LOANS, List.of("Status"), null, ChartSpecValidator.MAX_SERIES + 1, 3), categories(5, 6, 7)), "series");
        rejected(one(new Proposal("donut", LOANS, List.of("Status"), null, 2, 3), categories(5, 6, 7)), "series");
    }

    @Test
    void rejectsADonutOnNegativeData() {
        rejected(one(proposal("donut", 3), categories(5, -2, 7)), "negative");
        assertThat(one(proposal("bar", 3), categories(5, -2, 7)).accepted()).isTrue();
    }

    @Test
    void rejectsADonutOfOneSliceAndOfAZeroTotal() {
        rejected(one(proposal("donut", 1), categories(5)), "slices");
        rejected(one(proposal("donut", 3), categories(0, 0, 0)), "negative or zero");
    }

    @ParameterizedTest
    @CsvSource({"donut", "bar", "column", "line", "table"})
    void rejectsAnyChartAcrossCurrencies(String kind) {
        rejected(one(proposal(kind, 3), stats(Shape.CATEGORY, OK, true, 12, 5, 6, 7)), "currenc");
    }

    @Test
    void rejectsAChartWhenThereIsNoDataToDrawFrom() {
        rejected(one(proposal("bar", 3), stats(Shape.CATEGORY, NO_DATA, false, 0)), "no data");
    }

    @Test
    void rejectsColumnsAndLinesThatTheTimeBucketsCannotSupport() {
        rejected(one(proposal("column", 0), stats(Shape.TIME, OK, false, 2, 1, 2)), "buckets");
        rejected(one(proposal("line", 0), stats(Shape.TIME, OK, false, 5, 1, 2, 3, 4, 5)), "points");
        rejected(one(proposal("column", 0), categories(5, 6, 7)), "time");
    }

    @Test
    void rejectsMoreChartsThanTheScreenCap() {
        var proposals = IntStream.range(0, ChartPlanner.MAX_CHARTS + 2).mapToObj(i -> proposal("bar", 3)).toList();
        var out = ChartSpecValidator.validate(proposals, List.of(categories(5, 6, 7)), ALLOWED);
        assertThat(out).hasSize(proposals.size());
        assertThat(out.stream().filter(Verdict::accepted)).hasSize(ChartPlanner.MAX_CHARTS);
        rejected(out.getLast(), "at most");
    }

    @Test
    void aRejectedProposalDoesNotUseUpTheCap() {
        var bad = proposal("pie", 3);
        var good = proposal("bar", 3);
        var list = new ArrayList<Proposal>();
        for (int i = 0; i < ChartPlanner.MAX_CHARTS; i++) { list.add(bad); list.add(good); }
        var out = ChartSpecValidator.validate(list, List.of(categories(5, 6, 7)), ALLOWED);
        assertThat(out.stream().filter(Verdict::accepted)).hasSize(ChartPlanner.MAX_CHARTS);
    }

    @Test
    void anEmptyOrNullProposalListIsAnEmptyAnswer() {
        assertThat(ChartSpecValidator.validate(List.of(), List.of(), ALLOWED)).isEmpty();
        assertThat(ChartSpecValidator.validate(null, null, ALLOWED)).isEmpty();
    }

    @Test
    void buildsTheAllowedFieldsFromThePackWithoutMaskedOnes() {
        var loans = new HoldingSource("Loans", "lookup:Holder", "Loans", "Name", "Outstanding_Amount", "Status", "Type", null,
                "loans", null, "Currency", "Due_On");
        var calls = new TimelineSource("Calls", "lookup:Who_Id", "CALL", "At", "Subject", null);
        var pack = new DomainPack("t", "banking", 1, DomainPack.Status.APPROVED, new CustomerSource("Contacts", Map.of()),
                List.of(loans), List.of(calls), Set.of("Loans.Type", "Calls.Subject"), Map.of(), List.of());
        var allowed = Allowed.fromPack(pack);
        assertThat(allowed.fieldsBySource().get(LOANS)).containsExactlyInAnyOrder("Name", "Outstanding_Amount", "Status", "Currency", "Due_On");
        assertThat(allowed.fieldsBySource().get("Calls|lookup:Who_Id")).containsExactly("At");
        assertThat(allowed.masked()).containsExactlyInAnyOrder("Loans.Type", "Calls.Subject");
        var v = ChartSpecValidator.validate(List.of(new Proposal("bar", LOANS, List.of("Type"), null, 1, 3)),
                List.of(categories(5, 6, 7)), allowed).getFirst();
        rejected(v, "masked");
    }
}
