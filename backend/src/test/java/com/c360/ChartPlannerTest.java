package com.c360;

import static com.c360.model.Insights.State.FAILED;
import static com.c360.model.Insights.State.HIDDEN;
import static com.c360.model.Insights.State.MIXED_CURRENCY;
import static com.c360.model.Insights.State.NOT_ENOUGH;
import static com.c360.model.Insights.State.NOT_PERMITTED;
import static com.c360.model.Insights.State.NO_DATA;
import static com.c360.model.Insights.State.OK;
import static org.assertj.core.api.Assertions.assertThat;

import com.c360.engine.ChartPlanner;
import com.c360.engine.ChartPlanner.Shape;
import com.c360.engine.ChartPlanner.Stats;
import com.c360.model.Insights.Chart;
import com.c360.model.Insights.Point;
import com.c360.model.Insights.State;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

/** The rules that pick a chart or a table from the shape of the data. All data is made up. */
class ChartPlannerTest {
    private static final Set<String> NONE = Set.of();

    private static List<Point> points(String prefix, long... values) {
        var out = new ArrayList<Point>();
        for (int i = 0; i < values.length; i++) out.add(new Point(prefix + i, BigDecimal.valueOf(values[i]), false));
        return out;
    }

    private static long[] same(int n, long value) {
        var v = new long[n];
        java.util.Arrays.fill(v, value);
        return v;
    }

    private static Stats stats(Shape shape, int rows, int span, List<Point> pts) {
        return new Stats("c", "Loans|lookup:Holder", shape, "Title", "Status", "Records", "count", null, false, OK, false,
                rows, span, pts, List.of("Loans.Status"), List.of());
    }

    private static Stats categories(int rows, long... counts) { return stats(Shape.CATEGORY, rows, 0, points("k", counts)); }

    private static Stats time(int rows, int buckets) {
        return new Stats("c", "*", Shape.TIME, "Title", "Month", "Records", "count", null, false, OK, false, rows, buckets,
                points("2026-0", same(buckets, 2)), List.of("Calls.At"), List.of());
    }

    private static Chart one(Stats s) {
        var out = ChartPlanner.plan(List.of(s), NONE);
        assertThat(out).hasSize(1);
        return out.getFirst();
    }

    // ---- donut

    @ParameterizedTest
    @CsvSource({"2", "3", "4", "5", "6"})
    void donutForTwoToSixNonNegativeCategoriesOfOneMeasure(int n) {
        var c = one(categories(30, same(n, 5)));
        assertThat(c.kind()).isEqualTo("donut");
        assertThat(c.state()).isEqualTo(OK);
        assertThat(c.points()).hasSize(n);
        assertThat(c.fallback()).isEqualTo("bar");
    }

    @Test
    void neverADonutForOneSliceBecauseThatIsATile() {
        var c = one(categories(30, 30));
        assertThat(c.kind()).isEqualTo("kpi");
        assertThat(c.state()).isEqualTo(NOT_ENOUGH);
        assertThat(c.points()).isEmpty();
    }

    @Test
    void neverADonutForMoreThanSixSlices() {
        var c = one(categories(70, same(7, 10)));
        assertThat(c.kind()).isEqualTo("bar");
        assertThat(c.points()).hasSize(7);
    }

    @Test
    void neverADonutForNegativesOrAZeroTotal() {
        assertThat(one(categories(30, 10, -4, 3)).kind()).isEqualTo("bar");
        assertThat(one(categories(30, 0, 0, 0)).kind()).isEqualTo("bar");
    }

    @Test
    void neverADonutOrAnyChartForMixedCurrencies() {
        var mixed = new Stats("c", "Loans|lookup:Holder", Shape.CATEGORY, "T", "Status", "Amount", "money", null, true, OK, false,
                30, 0, points("k", 5, 6, 7), List.of("Loans.Status"), List.of());
        var c = one(mixed);
        assertThat(c.state()).isEqualTo(MIXED_CURRENCY);
        assertThat(c.points()).isEmpty();
        assertThat(c.kind()).isNotEqualTo("donut");
    }

    // ---- bar, top N and Other

    @ParameterizedTest
    @CsvSource({"8", "9", "20", "60"})
    void sevenOrMoreCategoriesAreHorizontalBarsOfTheTopNPlusOther(int n) {
        // A long head so "Other" stays small and the chart is not sparse.
        var counts = new long[n];
        for (int i = 0; i < n; i++) counts[i] = i < ChartPlanner.TOP_N ? 1000 : 1;
        var c = one(categories(6000 + n, counts));
        assertThat(c.kind()).isEqualTo("bar");
        assertThat(c.points()).hasSize(ChartPlanner.TOP_N + 1);
        assertThat(c.points().getLast().label()).isEqualTo("Other");
        assertThat(c.points().getLast().value()).isEqualByComparingTo(String.valueOf(n - ChartPlanner.TOP_N));
        assertThat(c.points().stream().map(Point::value).reduce(BigDecimal.ZERO, BigDecimal::add))
                .isEqualByComparingTo(String.valueOf(6000 + n - ChartPlanner.TOP_N));
        assertThat(c.points().size()).isLessThanOrEqualTo(ChartPlanner.MAX_TOP_N + 1);
    }

    @Test
    void theNumberOfBarsKeptIsCappedEvenWhenAskedForMore() {
        var counts = new long[40];
        for (int i = 0; i < 40; i++) counts[i] = i < 12 ? 1000 : 1;
        var c = ChartPlanner.plan(List.of(categories(12000, counts)), NONE, 99).getFirst();
        assertThat(c.kind()).isEqualTo("bar");
        assertThat(c.points()).hasSize(ChartPlanner.MAX_TOP_N + 1);
    }

    @Test
    void exactlyOneCategoryOverTheLimitIsShownWholeNotFoldedIntoOther() {
        var c = one(categories(100, 40, 30, 10, 8, 6, 4, 2));
        assertThat(c.points()).hasSize(7).extracting(Point::label).doesNotContain("Other");
    }

    // ---- column, line

    @ParameterizedTest
    @CsvSource({"3", "4", "5"})
    void columnsOverThreeToFiveTimeBuckets(int buckets) {
        assertThat(one(time(40, buckets)).kind()).isEqualTo("column");
    }

    @ParameterizedTest
    @CsvSource({"6", "9", "12"})
    void aLineForSixOrMoreTimePoints(int buckets) {
        var c = one(time(40, buckets));
        assertThat(c.kind()).isEqualTo("line");
        assertThat(c.points()).hasSize(buckets);
        assertThat(c.fallback()).isEqualTo("table");
    }

    @Test
    void twoTimeBucketsAreATableAndOneIsATile() {
        var two = one(time(40, 2));
        assertThat(two.kind()).isEqualTo("table");
        assertThat(two.columns()).containsExactly("Month", "Records");
        assertThat(one(time(40, 1)).kind()).isEqualTo("kpi");
    }

    @Test
    void theSpanInMonthsLimitsHowManyBucketsCount() {
        // Twelve buckets drawn, but the dates only cover two months: not a series worth a line.
        var s = stats(Shape.TIME, 40, 2, points("m", same(12, 3)));
        assertThat(one(s).kind()).isEqualTo("table");
    }

    // ---- single value, tables

    @Test
    void aSingleValueAcrossSourcesIsATileNotAChart() {
        var c = one(stats(Shape.SOURCES, 1, 0, points("Loans: ", 500)));
        assertThat(c.kind()).isEqualTo("kpi");
        assertThat(c.state()).isEqualTo(NOT_ENOUGH);
        assertThat(c.points()).isEmpty();
    }

    @Test
    void tooFewRowsFallBackToATableWithNamedColumns() {
        var c = one(categories(2, 1, 1));
        assertThat(c.kind()).isEqualTo("table");
        assertThat(c.columns()).containsExactly("Status", "Records");
        assertThat(c.points()).hasSize(2);
        assertThat(c.fallback()).isNull();
    }

    @Test
    void manySparseCategoriesFallBackToATable() {
        // 30 categories of one record each: the top six hold a fifth, "Other" the rest.
        var c = one(categories(30, same(30, 1)));
        assertThat(c.kind()).isEqualTo("table");
        assertThat(c.columns()).containsExactly("Status", "Records");
        assertThat(c.points()).hasSizeLessThanOrEqualTo(ChartPlanner.MAX_TOP_N + 1);
        assertThat(c.points().stream().map(Point::value).reduce(BigDecimal.ZERO, BigDecimal::add)).isEqualByComparingTo("30");
    }

    // ---- never across sources or currencies

    @Test
    void sourcesAreSideBySideBarsNeverADonutAndNeverFoldedIntoOther() {
        var two = one(stats(Shape.SOURCES, 0, 0, points("S", 100, 40)));
        assertThat(two.kind()).isEqualTo("bar");
        var many = one(stats(Shape.SOURCES, 0, 0, points("S", same(ChartPlanner.MAX_SOURCES + 3, 5))));
        assertThat(many.kind()).isEqualTo("bar");
        assertThat(many.points()).hasSize(ChartPlanner.MAX_SOURCES).extracting(Point::label).doesNotContain("Other");
        assertThat(many.partial()).isTrue();
        assertThat(many.notes()).anyMatch(n -> n.contains("first " + ChartPlanner.MAX_SOURCES));
    }

    @Test
    void mixedCurrenciesAcrossSourcesDrawNothing() {
        var s = new Stats("amounts", "*", Shape.SOURCES, "T", "Source", "Amount", "money", null, true, OK, false, 0, 0,
                points("S", 100, 40), List.of("Loans.Amount"), List.of());
        var c = one(s);
        assertThat(c.state()).isEqualTo(MIXED_CURRENCY);
        assertThat(c.points()).isEmpty();
    }

    // ---- masked fields

    @Test
    void aMaskedFieldIsNeverChartedOrTabulated() {
        var s = categories(30, 5, 6, 7);
        var c = ChartPlanner.plan(List.of(s), Set.of("Loans.Status")).getFirst();
        assertThat(c.state()).isEqualTo(HIDDEN);
        assertThat(c.points()).isEmpty();
        assertThat(c.columns()).isEmpty();
        assertThat(c.toString()).doesNotContain("k0").doesNotContain("Loans.Status");
        // Also when the table would have been the answer.
        var t = ChartPlanner.plan(List.of(categories(2, 1, 1)), Set.of("Loans.Status")).getFirst();
        assertThat(t.state()).isEqualTo(HIDDEN);
        assertThat(t.points()).isEmpty();
    }

    // ---- honest states

    @ParameterizedTest
    @EnumSource(value = State.class, names = {"NO_DATA", "NOT_PERMITTED", "FAILED", "HIDDEN", "MIXED_CURRENCY", "NOT_ENOUGH"})
    void everySpecKeepsTheStateWhenDataIsMissing(State state) {
        var s = new Stats("c", "Loans|lookup:Holder", Shape.CATEGORY, "T", "Status", "Records", "count", null, false, state, true, 0, 0,
                List.of(), List.of("Loans.Status"), List.of("a note"));
        var c = one(s);
        assertThat(c.state()).isEqualTo(state);
        assertThat(c.points()).isEmpty();
        assertThat(c.partial()).isTrue();
        assertThat(c.notes()).contains("a note");
        assertThat(c.why()).isNotBlank();
    }

    @Test
    void anEmptyOkSeriesIsNoDataNotAZeroChart() {
        assertThat(one(categories(0)).state()).isEqualTo(NO_DATA);
    }

    // ---- why, fallback, cap

    @Test
    void everyChartSaysWhyAndHonoursTheFallbackTable() {
        var all = List.of(categories(30, 5, 6, 7), categories(30, 30), categories(2, 1, 1), time(40, 12), time(40, 4), categories(70, same(7, 10)));
        for (var s : all) {
            var c = one(s);
            assertThat(c.why()).as(c.kind()).isNotBlank();
            assertThat(c.fallback()).isEqualTo(switch (c.kind()) {
                case "donut" -> "bar";
                case "bar", "column", "line" -> "table";
                default -> null;
            });
        }
    }

    @Test
    void theNumberOfChartsPerScreenIsCapped() {
        var many = IntStream.range(0, ChartPlanner.MAX_CHARTS + 3).mapToObj(i -> categories(30, 5, 6, 7)).toList();
        assertThat(ChartPlanner.plan(many, NONE)).hasSize(ChartPlanner.MAX_CHARTS);
    }

    @Test
    void theSourceStatesAreNotMutatedAndNothingIsRequiredOfTheCaller() {
        var s = categories(30, 5, 6, 7);
        ChartPlanner.plan(List.of(s), null);
        assertThat(s.points()).hasSize(3);
    }

    @Test
    void failedAndDeniedSourcesStayHonest() {
        for (var state : List.of(FAILED, NOT_PERMITTED)) {
            var s = new Stats("c", "x|y", Shape.TIME, "T", "Month", "Records", "count", null, false, state, true, 0, 12,
                    List.of(), List.of(), List.of());
            assertThat(one(s).state()).isEqualTo(state);
        }
    }
}
