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

    /** kind is "bar" or "column"; unit is "money" or "count". points are empty unless the state is OK. */
    public record Chart(String id, String title, String kind, String unit, String currency,
                        State state, boolean partial, List<Point> points, List<String> notes) {}
}
