package com.c360.model;

import java.math.BigDecimal;
import java.util.List;

/**
 * KPI tiles and charts, computed on the server from the rows the 360 already fetched. A figure that cannot be
 * given honestly carries a state instead of a number, so the widget never shows a zero that only looks real.
 */
public record Insights(List<Kpi> kpis, List<Chart> charts) {

    public enum State { OK, NO_DATA, NOT_PERMITTED, FAILED, HIDDEN, MIXED_CURRENCY, NOT_ENOUGH }

    /** currency is an ISO code, or null when the org has one currency. Amounts in different currencies stay apart. */
    public record Amount(String currency, BigDecimal value) {}

    /** count and amounts are empty when the state says why. partial: more records exist than were added up. */
    public record Kpi(String id, String label, String measure, Integer count, List<Amount> amounts,
                      State state, boolean partial, List<String> notes) {}

    public record Point(String label, BigDecimal value, boolean partial) {}

    /**
     * kind is "donut", "bar", "column", "line", "table" or "kpi" (older servers sent only "bar" and "column"); unit is
     * "money" or "count". points are empty unless the state is OK. why is a short reason the planner chose this kind,
     * fallback the kind to use where this one cannot be drawn (null when there is none), and columns the named
     * columns of a "table" (empty otherwise). A "kpi" chart is not drawn: the value is already a tile.
     */
    public record Chart(String id, String title, String kind, String unit, String currency,
                        State state, boolean partial, List<Point> points, List<String> notes,
                        String why, String fallback, List<String> columns) {

        public Chart {
            columns = columns == null ? List.of() : columns;
        }

        /** A chart without a reason, fallback or named columns, as before the planner existed. */
        public Chart(String id, String title, String kind, String unit, String currency,
                     State state, boolean partial, List<Point> points, List<String> notes) {
            this(id, title, kind, unit, currency, state, partial, points, notes, null, null, List.of());
        }
    }
}
