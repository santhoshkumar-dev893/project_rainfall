package com.c360.engine;

import com.c360.engine.ChartPlanner.Shape;
import com.c360.engine.ChartPlanner.Stats;
import com.c360.model.Insights.State;
import com.c360.pack.DomainPack;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The safety check for a chart layout proposed from outside (a later AI step). It only reads the proposal, the
 * aggregate statistics and the pack's field lists: no AI call, no network, no record values. A proposal is accepted
 * only when everything it names exists in the pack, none of it is masked, and the statistics support the kind it
 * asks for. A rejected proposal is simply not drawn; the planner's own rules are the fallback.
 *
 * <p>The validator judges a proposal against the statistics, never against what the proposal says about itself:
 * the category count comes from the statistics (a claimed count above the cap is rejected, but a claim can never
 * lower the count either), and the statistics must be those of the proposed measure (no measure means the record
 * count; there is no fallback to other statistics).
 *
 * <p>Limit: the planner's own cross-source charts (amounts) and the all-sources activity chart use source id "*",
 * which a proposal can never name, so a proposal cannot replace or duplicate them. Only per-source charts, such as
 * records by status or type, can be proposed. Phase 4 must keep that in mind.
 */
public final class ChartSpecValidator {
    private ChartSpecValidator() {}

    public static final Set<String> KINDS = Set.of("donut", "bar", "column", "line", "kpi", "table");
    public static final int MAX_SERIES = 3;
    /** Bars (or table rows) a chart may show: the top N plus "Other". */
    public static final int MAX_BARS = ChartPlanner.MAX_TOP_N + 1;

    /**
     * What is asked for: a kind, one source, the fields it reads (dimension, date), the measure field (null for a
     * record count), and how many series and categories (slices, bars or buckets; 0 means whatever the data has).
     */
    public record Proposal(String kind, String sourceId, List<String> fields, String measure, int series, int categories) {}

    /**
     * fieldsBySource: the mapped fields of each source, by source id ("Module|relatedList"), without the masked ones.
     * masked: "Module.Field" names masked on the server.
     */
    public record Allowed(Map<String, Set<String>> fieldsBySource, Set<String> masked) {
        public Allowed {
            fieldsBySource = fieldsBySource == null ? Map.of() : fieldsBySource;
            masked = masked == null ? Set.of() : masked;
        }

        public static Allowed fromPack(DomainPack pack) {
            var masked = pack.maskedFields() == null ? Set.<String>of() : Set.copyOf(pack.maskedFields());
            var by = new HashMap<String, Set<String>>();
            for (var h : pack.holdings()) {
                add(by, masked, h.module(), h.module() + "|" + h.relatedList(),
                        h.nameField(), h.valueField(), h.statusField(), h.typeField(), h.refField(), h.currencyField(), h.dateField());
            }
            for (var t : pack.timeline()) {
                add(by, masked, t.module(), t.module() + "|" + t.relatedList(), t.timeField(), t.summaryField(), t.kindField());
            }
            return new Allowed(by, masked);
        }

        private static void add(Map<String, Set<String>> by, Set<String> masked, String module, String id, String... fields) {
            var set = by.computeIfAbsent(id, k -> new HashSet<>());
            for (var f : fields) if (f != null && !masked.contains(module + "." + f)) set.add(f);
        }
    }

    public record Verdict(Proposal proposal, boolean accepted, String reason) {}

    /** One verdict per proposal, in order. Proposals past {@link ChartPlanner#MAX_CHARTS} accepted ones are rejected. */
    public static List<Verdict> validate(List<Proposal> proposals, List<Stats> stats, Allowed allowed) {
        var out = new ArrayList<Verdict>();
        if (proposals == null) return out;
        var known = stats == null ? List.<Stats>of() : stats;
        int accepted = 0;
        for (var p : proposals) {
            var problem = check(p, known, allowed);
            // The cap counts only what was accepted, so a rejected proposal does not use up a place.
            if (problem == null && accepted >= ChartPlanner.MAX_CHARTS) problem = "at most " + ChartPlanner.MAX_CHARTS + " charts fit on one screen";
            if (problem == null) accepted++;
            out.add(new Verdict(p, problem == null, problem == null ? "accepted" : problem));
        }
        return out;
    }

    /**
     * Only the part of the check that needs no statistics: a known kind, a source of the pack, fields that are mapped
     * and not masked. Null when the proposal passes. A proposal made before any record is read (at scan time) is
     * judged with this; the statistics part runs when a chart is drawn.
     */
    public static String checkAgainstPack(Proposal p, Allowed allowed) { return structure(p, allowed); }

    private static String structure(Proposal p, Allowed allowed) {
        if (p == null) return "empty proposal";
        if (p.kind() == null || !KINDS.contains(p.kind())) return "unknown chart kind";
        var mapped = allowed.fieldsBySource().get(p.sourceId());
        if (p.sourceId() == null || mapped == null) return "source is not in the pack";
        var fields = p.fields() == null ? List.<String>of() : p.fields();
        if (fields.isEmpty()) return "the proposal names no fields";
        var module = p.sourceId().contains("|") ? p.sourceId().substring(0, p.sourceId().indexOf('|')) : p.sourceId();
        var named = new ArrayList<>(fields);
        if (p.measure() != null) named.add(p.measure());
        for (var f : named) {
            if (f == null) return "the proposal names a field that is not mapped in the pack";
            if (allowed.masked().contains(module + "." + f)) return "field " + f + " is masked";
            if (!mapped.contains(f)) return "field " + f + " is not mapped in the pack";
        }
        return null;
    }

    /** The reason to reject, or null when the proposal is fine. */
    private static String check(Proposal p, List<Stats> stats, Allowed allowed) {
        var problem = structure(p, allowed);
        if (problem != null) return problem;
        var fields = p.fields();
        var module = p.sourceId().contains("|") ? p.sourceId().substring(0, p.sourceId().indexOf('|')) : p.sourceId();
        var s = statsFor(p, module, fields.stream().map(f -> module + "." + f).toList(), stats);
        if (s == null) return "no statistics cover this source, these fields and this measure";
        if (s.mixedCurrency() || s.state() == State.MIXED_CURRENCY) return "never charted across different currencies";
        if (s.state() != State.OK) return "no data to draw from (" + s.state() + ")";
        if (p.series() > MAX_SERIES) return "too many series (" + p.series() + ", at most " + MAX_SERIES + ")";
        // Rows come from the statistics. A claimed count above what a kind allows is rejected, never trusted.
        int n = s.categories();
        int claimed = p.categories();
        return switch (p.kind()) {
            case "donut" -> {
                if (p.series() > 1) yield "a donut shows one series";
                if (s.shape() != Shape.CATEGORY) yield "a donut is only for categories of one measure, not over time or across sources";
                if (n < 2 || n > ChartPlanner.DONUT_MAX || claimed > ChartPlanner.DONUT_MAX) {
                    yield "a donut needs 2 to " + ChartPlanner.DONUT_MAX + " slices (data has " + n + ")";
                }
                if (s.hasNegative() || s.sum().signum() <= 0) yield "a donut cannot show negative or zero-total data";
                yield null;
            }
            case "bar", "table" -> n > MAX_BARS || claimed > MAX_BARS
                    ? "too many " + p.kind() + " rows (data has " + n + ", at most " + MAX_BARS + ")" : null;
            case "column" -> s.shape() != Shape.TIME ? "a column chart needs a time field"
                    : s.buckets() < ChartPlanner.MIN_BUCKETS ? "a column chart needs at least " + ChartPlanner.MIN_BUCKETS + " time buckets (has " + s.buckets() + ")" : null;
            case "line" -> s.shape() != Shape.TIME ? "a line chart needs a time field"
                    : s.buckets() < ChartPlanner.LINE_POINTS ? "a line chart needs at least " + ChartPlanner.LINE_POINTS + " points (has " + s.buckets() + ")" : null;
            default -> null;
        };
    }

    /**
     * The statistics of this source that cover the fields and the measure; an exact field match is preferred.
     * No measure means the record count; a named measure must be the statistic's measure or one of its fields.
     */
    private static Stats statsFor(Proposal p, String module, List<String> qualified, List<Stats> stats) {
        Stats covering = null;
        for (var s : stats) {
            if (!p.sourceId().equals(s.sourceId()) || !s.fields().containsAll(qualified) || !measureMatches(p.measure(), module, s)) continue;
            if (s.fields().size() == qualified.size() && new HashSet<>(s.fields()).equals(new HashSet<>(qualified))) return s;
            if (covering == null) covering = s;
        }
        return covering;
    }

    private static boolean measureMatches(String measure, String module, Stats s) {
        if (measure == null) return "count".equals(s.unit());
        return measure.equals(s.measure()) || s.fields().contains(module + "." + measure);
    }
}
