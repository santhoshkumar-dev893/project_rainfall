package com.c360.engine;

import com.c360.model.Insights.Chart;
import com.c360.model.Insights.Point;
import com.c360.model.Insights.State;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Decides from the shape of the data, with fixed rules and no I/O, which chart or table to show. Nothing here reads
 * a record: it gets the aggregates the builder already computed (counts per category, values per month, one value
 * per source) and returns {@link Chart}s that carry the kind, a short reason and a fallback. The same rules are the
 * fallback for any layout proposed from outside; {@link ChartSpecValidator} is the check such a proposal must pass.
 *
 * <pre>
 * data                                                     shown as
 * one value, or one category                               kpi (a tile; nothing is drawn)
 * 2-6 categories, none negative, total above zero          donut
 * 2-6 categories with a negative or a zero total           bar
 * 7 or more categories                                     bar of the top N plus "Other"
 * fewer than 3 rows, or most of the total in "Other"       table with named columns
 * values over 3-5 time buckets                             column
 * values over 6 or more time buckets                       line
 * fewer than 3 time buckets                                table
 * one value per source (2 or more)                         bar, side by side; never a donut, never "Other"
 * mixed currencies, a masked field, a failed source        no chart; the state says why
 * </pre>
 *
 * A chart or total is never built across different currencies or across sources, and a masked field is never
 * charted or tabulated.
 */
public final class ChartPlanner {
    private ChartPlanner() {}

    /** Fewer records than this is a table: three points do not make a shape. */
    public static final int MIN_ROWS = 3;
    public static final int MIN_BUCKETS = 3;
    /** A time series of at least this many points is a line; fewer is columns. */
    public static final int LINE_POINTS = 6;
    public static final int DONUT_MAX = 6;
    /** Categories kept before the rest is folded into "Other". */
    public static final int TOP_N = 6;
    /** The most categories a caller can ask to keep. */
    public static final int MAX_TOP_N = 10;
    /** Sources are never folded into "Other" (each measures something different), so they are cut instead. */
    public static final int MAX_SOURCES = 10;
    /** The most charts, tables and tiles planned for one screen. */
    public static final int MAX_CHARTS = 4;

    /** What the points are: categories of one measure, buckets of time, or one value per source. */
    public enum Shape { CATEGORY, TIME, SOURCES }

    /**
     * The statistics of one candidate chart. points are the full aggregate (all categories, all buckets), empty unless
     * state is OK. fields are the "Module.Field" names the points were built from, checked against the masked set.
     * spanMonths is how many months the date field covers (TIME only; 0 when not known). rows is how many records
     * went into the points.
     */
    public record Stats(String id, String sourceId, Shape shape, String title, String dimension, String measure,
                        String unit, String currency, boolean mixedCurrency, State state, boolean partial, int rows,
                        int spanMonths, List<Point> points, List<String> fields, List<String> notes) {
        public Stats {
            state = state == null ? State.NO_DATA : state;
            unit = unit == null ? "count" : unit;
            points = points == null ? List.of() : List.copyOf(points);
            fields = fields == null ? List.of() : List.copyOf(fields);
            notes = notes == null ? List.of() : List.copyOf(notes);
        }

        public int categories() { return points.size(); }

        public boolean hasNegative() { return points.stream().anyMatch(p -> p.value().signum() < 0); }

        public BigDecimal sum() { return points.stream().map(Point::value).reduce(BigDecimal.ZERO, BigDecimal::add); }

        /** Time buckets that count: the points, limited by the months the dates actually cover. */
        public int buckets() { return spanMonths > 0 ? Math.min(points.size(), spanMonths) : points.size(); }
    }

    /** What to use where a kind cannot be drawn. */
    private static final Map<String, String> FALLBACK = Map.of("donut", "bar", "bar", "table", "column", "table", "line", "table");

    public static List<Chart> plan(List<Stats> stats, Set<String> masked) { return plan(stats, masked, TOP_N); }

    /** topN is limited to 1..{@link #MAX_TOP_N}. At most {@link #MAX_CHARTS} charts are returned, in the order given. */
    public static List<Chart> plan(List<Stats> stats, Set<String> masked, int topN) { return plan(stats, masked, topN, Map.of()); }

    /**
     * forcedKinds maps a statistics id to a kind an admin chose (an accepted AI hint that the validator has already
     * passed against these statistics). The kind is used only for a category chart whose data still supports it;
     * otherwise the rules above decide, exactly as without a hint.
     */
    public static List<Chart> plan(List<Stats> stats, Set<String> masked, int topN, Map<String, String> forcedKinds) {
        var hidden = masked == null ? Set.<String>of() : masked;
        int n = Math.max(1, Math.min(MAX_TOP_N, topN));
        var forced = forcedKinds == null ? Map.<String, String>of() : forcedKinds;
        var out = new ArrayList<Chart>();
        if (stats != null) {
            for (var s : stats) {
                if (out.size() >= MAX_CHARTS) break;
                out.add(planOne(s, hidden, n, forced.get(s.id())));
            }
        }
        return List.copyOf(out);
    }

    private static Chart planOne(Stats s, Set<String> masked, int topN, String forcedKind) {
        // A masked source field wins over everything: no point, label or column name from it is passed on.
        if (s.fields().stream().anyMatch(masked::contains)) {
            return result(s, defaultKind(s), State.HIDDEN, false, List.of(), List.of(),
                    "Nothing is drawn: a field it is built from is masked.", List.of("Hidden because a field it is built from is masked."), null);
        }
        if (s.mixedCurrency()) {
            return result(s, defaultKind(s), State.MIXED_CURRENCY, s.partial(), List.of(), List.of(),
                    "Amounts in different currencies are never charted or added together.", s.notes(), null);
        }
        if (s.state() == State.NOT_ENOUGH) return tile(s, s.state(), s.notes());
        if (s.state() != State.OK) {
            return result(s, defaultKind(s), s.state(), s.partial(), List.of(), List.of(),
                    "Nothing is drawn: " + describe(s.state()) + ".", s.notes(), null);
        }
        if (s.points().isEmpty()) {
            return result(s, defaultKind(s), State.NO_DATA, s.partial(), List.of(), List.of(),
                    "Nothing is drawn: there is no data.", s.notes(), null);
        }
        if (s.points().size() == 1) return tile(s, State.NOT_ENOUGH, s.notes());
        return switch (s.shape()) {
            case SOURCES -> sources(s);
            case TIME -> time(s);
            case CATEGORY -> category(s, topN, forcedKind);
        };
    }

    // ---- shapes

    /** One value per source: side by side, never a whole (so never a donut) and never folded into "Other". */
    private static Chart sources(Stats s) {
        var pts = s.points();
        var notes = new ArrayList<>(s.notes());
        boolean partial = s.partial();
        if (pts.size() > MAX_SOURCES) {
            notes.add("Showing the first " + MAX_SOURCES + " of " + pts.size() + " sources.");
            pts = pts.subList(0, MAX_SOURCES);
            partial = true;
        }
        return result(s, "bar", State.OK, partial, pts, List.of(),
                "Each source measures something different, so they sit side by side and are never a share of a whole.", notes, s.currency());
    }

    private static Chart time(Stats s) {
        int buckets = s.buckets();
        if (buckets < MIN_BUCKETS || s.rows() < MIN_ROWS) {
            return table(s, s.points(), buckets < MIN_BUCKETS
                    ? "Fewer than " + MIN_BUCKETS + " time buckets do not show a trend, so the figures are listed."
                    : "Fewer than " + MIN_ROWS + " records do not make a trend, so the figures are listed.");
        }
        if (buckets >= LINE_POINTS) {
            return result(s, "line", State.OK, s.partial(), s.points(), List.of(),
                    LINE_POINTS + " or more points over time read best as a line.", s.notes(), s.currency());
        }
        return result(s, "column", State.OK, s.partial(), s.points(), List.of(),
                "Values over " + MIN_BUCKETS + " to " + (LINE_POINTS - 1) + " time buckets read best as columns.", s.notes(), s.currency());
    }

    private static final String CHOSEN = "Chosen by an admin from an AI suggestion; the data supports it.";

    private static Chart category(Stats s, int topN, String forcedKind) {
        var sorted = s.points().stream().sorted(Comparator.comparing(Point::value, Comparator.reverseOrder())).toList();
        int n = sorted.size();
        if (s.rows() < MIN_ROWS) {
            return table(s, fold(sorted, topN), "Fewer than " + MIN_ROWS + " records do not make a shape, so they are listed.");
        }
        boolean wholeShare = !s.hasNegative() && s.sum().signum() > 0;
        if (forcedKind != null) {
            // Defence in depth: the validator has already agreed, but a kind the data cannot honestly show is never drawn.
            switch (forcedKind) {
                case "donut" -> {
                    if (n >= 2 && n <= DONUT_MAX && wholeShare) {
                        return result(s, "donut", State.OK, s.partial(), sorted, List.of(), CHOSEN, s.notes(), s.currency());
                    }
                }
                case "bar" -> { return result(s, "bar", State.OK, s.partial(), fold(sorted, topN), List.of(), CHOSEN, s.notes(), s.currency()); }
                case "table" -> { return table(s, fold(sorted, topN), CHOSEN); }
                default -> { }
            }
        }
        if (n <= DONUT_MAX) {
            if (wholeShare) {
                return result(s, "donut", State.OK, s.partial(), sorted, List.of(),
                        n + " shares of one whole, none negative, in one unit, read best as a donut.", s.notes(), s.currency());
            }
            return result(s, "bar", State.OK, s.partial(), sorted, List.of(),
                    "Negative or zero values would misstate shares, so a donut is not used; bars show them as they are.", s.notes(), s.currency());
        }
        var folded = fold(sorted, topN);
        // Most of the total in "Other" means the categories are too thin to compare: list them instead.
        if (wholeShare && folded.size() < n) {
            var other = folded.getLast().value();
            if (other.multiply(BigDecimal.valueOf(2)).compareTo(s.sum()) > 0) {
                return table(s, folded, "Most of the total sits in many small categories, so the top ones are listed with the rest as Other.");
            }
        }
        return result(s, "bar", State.OK, s.partial(), folded, List.of(),
                "More than " + DONUT_MAX + " categories read best as bars, with the smallest grouped as Other.", s.notes(), s.currency());
    }

    /** The top N by value and the rest summed as "Other"; when only one would be folded, it is kept whole. */
    private static List<Point> fold(List<Point> sorted, int topN) {
        if (sorted.size() <= topN + 1) return sorted;
        var out = new ArrayList<>(sorted.subList(0, topN));
        var rest = sorted.subList(topN, sorted.size());
        out.add(new Point("Other", rest.stream().map(Point::value).reduce(BigDecimal.ZERO, BigDecimal::add),
                rest.stream().anyMatch(Point::partial)));
        return out;
    }

    // ---- results

    private static Chart table(Stats s, List<Point> rows, String why) {
        var dimension = blank(s.dimension()) ? "Category" : s.dimension();
        var measure = blank(s.measure()) ? "Value" : s.measure();
        return result(s, "table", State.OK, s.partial(), rows, List.of(dimension, measure), why, s.notes(), s.currency());
    }

    /** A single value or category: the tile already shows it, so no chart is drawn. */
    private static Chart tile(Stats s, State state, List<String> notes) {
        return result(s, "kpi", state, s.partial(), List.of(), List.of(),
                "One value or one category is shown as a tile, not a chart.", notes, null);
    }

    private static Chart result(Stats s, String kind, State state, boolean partial, List<Point> points, List<String> columns,
                                String why, List<String> notes, String currency) {
        boolean money = "money".equals(s.unit());
        return new Chart(s.id(), s.title(), kind, s.unit(), money && state == State.OK ? currency : null, state, partial,
                points, notes == null ? List.of() : List.copyOf(notes), why, FALLBACK.get(kind), columns);
    }

    private static String defaultKind(Stats s) { return s.shape() == Shape.TIME ? "column" : "bar"; }

    private static boolean blank(String v) { return v == null || v.isBlank(); }

    private static String describe(State state) {
        return switch (state) {
            case NO_DATA -> "there is no data";
            case NOT_PERMITTED -> "access was refused";
            case FAILED -> "the data could not be read";
            case HIDDEN -> "a field it needs is masked";
            case MIXED_CURRENCY -> "amounts are in several currencies";
            case NOT_ENOUGH -> "there is not enough data";
            case OK -> "the data is available";
        };
    }
}
