package com.c360.model;

import java.util.List;

public record Customer360(
        String domain,
        CustomerProfile profile,
        List<Holding> holdings,
        List<TimelineEvent> timeline,
        Insights insights,
        List<SourceStatus> sources,     // additive: one entry per holdings / timeline / contacts source
        List<RelatedContact> contacts) { // additive: the people under a company customer

    public Customer360(String domain, CustomerProfile profile, List<Holding> holdings,
                       List<TimelineEvent> timeline, Insights insights, List<SourceStatus> sources) {
        this(domain, profile, holdings, timeline, insights, sources, List.of());
    }

    public Customer360(String domain, CustomerProfile profile, List<Holding> holdings,
                       List<TimelineEvent> timeline, Insights insights) {
        this(domain, profile, holdings, timeline, insights, List.of());
    }
}
