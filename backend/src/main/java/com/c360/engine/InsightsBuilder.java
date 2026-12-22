package com.c360.engine;

import com.c360.common.Masking;
import com.c360.engine.ChartPlanner.Shape;
import com.c360.engine.ChartPlanner.Stats;
import com.c360.model.Holding;
import com.c360.model.Insights;
import com.c360.model.Insights.Amount;
import com.c360.model.Insights.Kpi;
import com.c360.model.Insights.Point;
import com.c360.model.Insights.State;
import com.c360.model.SourceState;
import com.c360.model.SourceStatus;
import com.c360.model.TimelineEvent;
import com.c360.pack.ChartHint;
import com.c360.pack.DomainPack.HoldingSource;
import com.c360.pack.DomainPack.TimelineSource;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;

/**
 * KPI tiles and up to three charts from the rows already fetched; it makes no CRM calls. Rules: amounts are only
 * ever added within one source and one currency; nothing is derived from a masked field; a source that was not
 * fully read is reported as such, never counted as zero. This class only aggregates; which chart or table each
 * aggregate becomes is decided by {@link ChartPlanner}.
 */
final class InsightsBuilder {
    private InsightsBuilder() {}

    record HoldingData(HoldingSource source, List<Holding> rows, SourceStatus status) {}

    record TimelineData(TimelineSource source, List<TimelineEvent> events, SourceStatus status) {}

    private static final int DUE_DAYS = 60;
    private static final int MONTHS = 12;
    /** Template concepts whose date field means "when this has to be renewed". */
    private static final Set<String> RENEWABLE = Set.of("renewals", "policies");

    static Insights build(Set<String> masked, List<HoldingData> holdings, List<TimelineData> timeline, LocalDate today) {
        return build(masked, holdings, timeline, today, List.of(), null);
    }

    /**
     * hints are the admin's accepted AI suggestions. Each is judged by {@link ChartSpecValidator} against the
     * statistics computed here from the rows already fetched; one that passes sets the kind of its chart (or adds
     * one more chart for another source), and one that fails changes nothing, so the rules decide. allowed is the
     * pack's mapped, non-masked fields; with no hints it is not needed.
     */
    static Insights build(Set<String> masked, List<HoldingData> holdings, List<TimelineData> timeline, LocalDate today,
                          List<ChartHint> hints, ChartSpecValidator.Allowed allowed) {
        Set<String> hidden = masked == null ? Set.of() : masked;
        var kpis = new ArrayList<Kpi>();
        for (var d : holdings) {
            kpis.add(total(hidden, d));
            var h = d.source();
            if (h.dateField() != null && h.concept() != null && RENEWABLE.contains(h.concept())) kpis.add(due(hidden, d, today));
        }
        var stats = new ArrayList<Stats>();
        if (!holdings.isEmpty()) stats.add(amounts(holdings, kpis));
        var breakdown = breakdown(hidden, holdings);
        if (breakdown != null) stats.add(breakdown);
        if (!timeline.isEmpty()) stats.add(activity(hidden, timeline, today));
        var forced = hints == null || hints.isEmpty() || allowed == null ? Map.<String, String>of()
                : applyHints(hints, allowed, stats, holdings, hidden);
        return new Insights(List.copyOf(kpis), ChartPlanner.plan(stats, hidden, ChartPlanner.TOP_N, forced));
    }

    /**
     * Judges each hint with the validator against the live statistics. Returns the kinds to force, by statistics id.
     * A hint for a source and field the rules do not chart yet adds those statistics at the end of the list (after
     * the rules' own charts, which keep their places). Only a status or type field of a holding source, counted by
     * record, has statistics here; any other hint finds none, is rejected by the validator, and the rules decide.
     */
    private static Map<String, String> applyHints(List<ChartHint> hints, ChartSpecValidator.Allowed allowed, List<Stats> stats,
                                                  List<HoldingData> holdings, Set<String> masked) {
        var pool = new ArrayList<>(stats);
        var candidates = new ArrayList<Stats>();
        var proposals = new ArrayList<ChartSpecValidator.Proposal>();
        for (var hint : hints) {
            var fresh = candidate(hint, holdings, masked);
            Stats found = fresh;
            if (fresh != null) {
                var same = stats.stream().filter(s -> s.sourceId().equals(fresh.sourceId()) && s.fields().equals(fresh.fields())).findFirst();
                if (same.isPresent()) found = same.get();
                else if (pool.stream().noneMatch(s -> s.id().equals(fresh.id()))) pool.add(fresh);
            }
            candidates.add(found);
            proposals.add(new ChartSpecValidator.Proposal(hint.kind(), hint.sourceId(), hint.fields(), hint.measure(), 1, 0));
        }
        var verdicts = ChartSpecValidator.validate(proposals, pool, allowed);
        var forced = new LinkedHashMap<String, String>();
        for (int i = 0; i < verdicts.size(); i++) {
            var found = candidates.get(i);
            if (!verdicts.get(i).accepted() || found == null) continue;
            forced.putIfAbsent(found.id(), hints.get(i).kind());
            if (!stats.contains(found)) stats.add(found);
        }
        return forced;
    }

    /** The statistics a hint would be drawn from: records of one holding source grouped by its status or type field. */
    private static Stats candidate(ChartHint hint, List<HoldingData> holdings, Set<String> masked) {
        if (hint.measure() != null || hint.fields().size() != 1) return null;
        var field = hint.fields().getFirst();
        for (var d : holdings) {
            var h = d.source();
            if (!id(h).equals(hint.sourceId()) || hidden(masked, h.module(), field)) continue;
            boolean status = field.equals(h.statusField());
            if (!status && !field.equals(h.typeField())) return null;
            var chart = groups(h.label() + " by " + (status ? "status" : "type"), status ? "Status" : "Type", qualified(h.module(), field), d,
                    status ? Holding::status : Holding::type);
            // The same statistics the rules would use, under a hint id (applyHints reuses the rules' own when it is the same chart).
            return new Stats("hint:" + hint.id(), chart.sourceId(), chart.shape(), chart.title(), chart.dimension(), chart.measure(),
                    chart.unit(), chart.currency(), chart.mixedCurrency(), chart.state(), chart.partial(), chart.rows(), chart.spanMonths(),
                    chart.points(), chart.fields(), chart.notes());
        }
        return null;
    }

    // ---- tiles

    private static String id(HoldingSource h) { return h.module() + "|" + h.relatedList(); }

    private static String qualified(String module, String field) { return module + "." + field; }

    private static boolean hidden(Set<String> masked, String module, String field) {
        return field != null && masked.contains(module + "." + field);
    }

    /** One source: how many records, and the sum of its value field per currency. */
    private static Kpi total(Set<String> masked, HoldingData d) {
        var h = d.source();
        var measure = h.valueField() == null ? null : h.valueField().replace('_', ' ').trim();
        var problem = problem(d.status().state());
        if (problem != null) return new Kpi(id(h), h.label(), measure, null, List.of(), problem, false, List.of());
        boolean partial = d.status().truncated();
        var notes = new ArrayList<String>();
        if (partial) notes.add("Only the first " + d.rows().size() + " records were read.");
        int count = d.rows().size();
        if (count == 0) return new Kpi(id(h), h.label(), measure, 0, List.of(), State.NO_DATA, partial, notes);
        if (hidden(masked, h.module(), h.valueField()) || hidden(masked, h.module(), h.currencyField())) {
            notes.add("Amounts are hidden because a field they come from is masked.");
            return new Kpi(id(h), h.label(), measure, count, List.of(), State.HIDDEN, partial, notes);
        }
        // A value such as "Rupee" or "Dollar" cannot be told apart safely, so nothing from this source is added.
        if (d.rows().stream().anyMatch(row -> currency(row) == null)) {
            notes.add("Currency values are not recognised codes, so amounts are not added.");
            return new Kpi(id(h), h.label(), measure, count, List.of(), State.MIXED_CURRENCY, partial, notes);
        }
        var sums = new TreeMap<String, BigDecimal>();   // "" stands for the org's only currency
        int noValue = 0;
        for (var row : d.rows()) {
            if (row.value() == null) { noValue++; continue; }
            sums.merge(currency(row), row.value(), BigDecimal::add);
        }
        if (noValue > 0) notes.add(noValue + " of " + count + " records have no amount.");
        // Next to real currency codes, a record without one could be any of them, so it is not added.
        if (sums.size() > 1 && sums.remove("") != null) {
            partial = true;
            notes.add("Records without a currency are not added.");
        }
        var out = sums.entrySet().stream()
                .map(e -> new Amount(e.getKey().isEmpty() ? null : e.getKey(), e.getValue())).toList();
        var state = out.isEmpty() ? State.NO_DATA : out.size() > 1 ? State.MIXED_CURRENCY : State.OK;
        if (state == State.MIXED_CURRENCY) notes.add("Several currencies, shown separately and not added.");
        return new Kpi(id(h), h.label(), measure, count, out, state, partial, notes);
    }

    /** The row's ISO code; "" when it has none (the org's own currency); null when its value is not a code. */
    private static String currency(Holding row) {
        var c = row.attributes() == null ? null : row.attributes().get("currency");
        if (c == null || c.toString().isBlank()) return "";
        return c.toString().matches("[A-Z]{3}") ? c.toString() : null;
    }

    private static Kpi due(Set<String> masked, HoldingData d, LocalDate today) {
        var h = d.source();
        var id = "due:" + id(h);
        var label = h.label() + " due in " + DUE_DAYS + " days";
        var problem = problem(d.status().state());
        if (problem != null) return new Kpi(id, label, null, null, List.of(), problem, false, List.of());
        if (hidden(masked, h.module(), h.dateField())) {
            return new Kpi(id, label, null, null, List.of(), State.HIDDEN, false, List.of("The date field is masked."));
        }
        boolean partial = d.status().truncated();
        var notes = new ArrayList<String>();
        if (partial) notes.add("Only the first " + d.rows().size() + " records were read.");
        if (d.rows().isEmpty()) return new Kpi(id, label, null, 0, List.of(), State.NO_DATA, partial, notes);
        int due = 0;
        int undated = 0;
        for (var row : d.rows()) {
            var date = date(row.attributes() == null ? null : row.attributes().get("due"));
            if (date == null) undated++;
            else if (!date.isBefore(today) && !date.isAfter(today.plusDays(DUE_DAYS))) due++;
        }
        if (undated > 0) notes.add(undated + " of " + d.rows().size() + " records have no date.");
        if (undated == d.rows().size()) return new Kpi(id, label, null, null, List.of(), State.NO_DATA, partial, notes);
        return new Kpi(id, label, null, due, List.of(), State.OK, partial, notes);
    }

    // ---- charts

    /** One value per source, side by side and never stacked: each measures something different. */
    private static Stats amounts(List<HoldingData> holdings, List<Kpi> kpis) {
        var byId = new LinkedHashMap<String, Kpi>();
        kpis.forEach(k -> byId.putIfAbsent(k.id(), k));
        var points = new ArrayList<Point>();
        var currencies = new java.util.HashSet<String>();
        var notes = new ArrayList<String>();
        var fields = new ArrayList<String>();
        boolean partial = false;
        boolean mixed = false;
        boolean hidden = false;
        for (var d : holdings) {
            var k = byId.get(id(d.source()));
            if (k.state() == State.FAILED || k.state() == State.NOT_PERMITTED) {
                partial = true;
                notes.add("Not included: " + k.label() + (k.state() == State.FAILED ? " (could not be read)." : " (no access)."));
                continue;
            }
            partial |= k.partial();
            if (k.state() == State.HIDDEN) {
                hidden = true;
                notes.add("Not included: " + k.label() + " (masked).");
            }
            if (k.state() == State.MIXED_CURRENCY) mixed = true;
            if (k.amounts().size() != 1) continue;
            var amount = k.amounts().getFirst();
            currencies.add(amount.currency() == null ? "" : amount.currency());
            points.add(new Point(k.label() + ": " + k.measure(), amount.value(), k.partial()));
            // Only the fields a drawn point came from: a hidden source must not hide the others.
            var h = d.source();
            fields.add(qualified(h.module(), h.valueField()));
            if (h.currencyField() != null) fields.add(qualified(h.module(), h.currencyField()));
        }
        var title = "Amounts by source (not added together)";
        // Mixed currencies and "one value" are decided by the planner; here only why there is nothing, if so.
        var state = !points.isEmpty() ? State.OK
                : hidden ? State.HIDDEN : emptyState(holdings.stream().map(HoldingData::status).toList());
        var single = currencies.size() == 1 ? currencies.iterator().next() : "";
        return new Stats("amounts", "*", Shape.SOURCES, title, "Source", "Amount", "money", single.isEmpty() ? null : single,
                mixed || currencies.size() > 1, state, partial, 0, 0, points, fields, notes);
    }

    /**
     * Records by status (else by type) for the first source, in template order, that has at least two groups.
     * Sources are not combined, because "Active" means something different in each. Null when no source maps
     * an unmasked status or type field.
     */
    private static Stats breakdown(Set<String> masked, List<HoldingData> holdings) {
        Stats fallback = null;
        for (var by : List.of("status", "type")) {
            for (var d : holdings) {
                var h = d.source();
                var field = "status".equals(by) ? h.statusField() : h.typeField();
                if (field == null || hidden(masked, h.module(), field)) continue;
                Function<Holding, String> group = "status".equals(by) ? Holding::status : Holding::type;
                var chart = groups(h.label() + " by " + by, "status".equals(by) ? "Status" : "Type", qualified(h.module(), field), d, group);
                if (chart.state() == State.OK) return chart;
                if (fallback == null || fallback.state() != State.NOT_ENOUGH) fallback = chart;
            }
        }
        return fallback;
    }

    /** Every group, largest first; the planner decides how many to show and as what. */
    private static Stats groups(String title, String dimension, String field, HoldingData d, Function<Holding, String> group) {
        var problem = problem(d.status().state());
        if (problem != null) {
            return new Stats("breakdown", id(d.source()), Shape.CATEGORY, title, dimension, "Records", "count", null, false,
                    problem, false, 0, 0, List.of(), List.of(field), List.of());
        }
        var counts = new LinkedHashMap<String, Integer>();
        for (var row : d.rows()) {
            var value = group.apply(row);
            // Scrubbed as well, in case free text was mapped as the status or type.
            counts.merge(value == null || value.isBlank() ? "Not set" : Masking.scrub(value), 1, Integer::sum);
        }
        boolean partial = d.status().truncated();
        var points = counts.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue(Comparator.reverseOrder()))
                .map(e -> new Point(e.getKey(), BigDecimal.valueOf(e.getValue()), partial)).toList();
        var state = d.rows().isEmpty() ? State.NO_DATA : counts.size() < 2 ? State.NOT_ENOUGH : State.OK;
        var notes = partial ? List.of("Only the first " + d.rows().size() + " records were counted.") : List.<String>of();
        return new Stats("breakdown", id(d.source()), Shape.CATEGORY, title, dimension, "Records", "count", null, false,
                state, partial, d.rows().size(), 0, state == State.OK ? points : List.of(), List.of(field), notes);
    }

    /** Interactions per month over the last 12 months, from every row fetched, not just the timeline shown. */
    private static Stats activity(Set<String> masked, List<TimelineData> timeline, LocalDate today) {
        var months = new LinkedHashMap<YearMonth, Integer>();
        for (int i = MONTHS - 1; i >= 0; i--) months.put(YearMonth.from(today).minusMonths(i), 0);
        var notes = new ArrayList<String>();
        var fields = new ArrayList<String>();
        boolean partial = false;
        int hidden = 0;
        int counted = 0;
        var read = new ArrayList<SourceStatus>();
        for (var d : timeline) {
            var t = d.source();
            if (hidden(masked, t.module(), t.timeField())) {
                hidden++;
                notes.add("Not included: " + t.channel() + " (date is masked).");
                continue;
            }
            read.add(d.status());
            fields.add(qualified(t.module(), t.timeField()));
            var problem = problem(d.status().state());
            if (problem != null) {
                partial = true;
                notes.add("Not included: " + t.channel() + (problem == State.FAILED ? " (could not be read)." : " (no access)."));
                continue;
            }
            if (d.status().truncated()) {
                partial = true;
                notes.add("Some " + t.channel() + " records were not read, so months may be undercounted.");
            }
            for (var e : d.events()) {
                var date = date(e.at());
                if (date == null || date.isAfter(today)) continue;
                if (months.computeIfPresent(YearMonth.from(date), (m, n) -> n + 1) != null) counted++;
            }
        }
        var state = counted > 0 ? State.OK
                : hidden == timeline.size() ? State.HIDDEN : emptyState(read);
        var points = state != State.OK ? List.<Point>of() : months.entrySet().stream()
                .map(e -> new Point(e.getKey().toString(), BigDecimal.valueOf(e.getValue()), false)).toList();
        return new Stats("activity", "*", Shape.TIME, "Activity, last 12 months", "Month", "Interactions", "count", null, false,
                state, partial, counted, MONTHS, points, fields, notes);
    }

    // ---- states

    /** Null when the source was read. */
    private static State problem(SourceState state) {
        return switch (state) {
            case OK, EMPTY -> null;
            case NO_PERMISSION -> State.NOT_PERMITTED;
            case TIMEOUT, SOURCE_ERROR, RATE_LIMITED -> State.FAILED;
        };
    }

    /** Why there is nothing to draw: "no data" only when every source answered. */
    private static State emptyState(List<SourceStatus> sources) {
        var problems = sources.stream().map(s -> problem(s.state())).filter(p -> p != null).toList();
        if (problems.isEmpty()) return State.NO_DATA;
        return problems.contains(State.FAILED) ? State.FAILED : State.NOT_PERMITTED;
    }

    private static LocalDate date(Object value) {
        if (value == null || value.toString().length() < 10) return null;
        try {
            return LocalDate.parse(value.toString().substring(0, 10));
        } catch (DateTimeParseException e) {
            return null;
        }
    }
}
