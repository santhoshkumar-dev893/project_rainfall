package com.c360.setup;

import com.c360.pack.DomainPack.ContactSource;
import com.c360.pack.DomainPack.HoldingSource;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Default wording and panels per domain. The admin can edit the result before approving. */
final class Layouts {
    private Layouts() {}

    private static final Map<String, List<String>> WORDS = Map.of(
            "banking", List.of("Customer", "Accounts & Loans", "Balance", "Recent interactions"),
            "insurance", List.of("Policyholder", "Policies", "Amount", "Claims & interactions"),
            "healthcare", List.of("Patient", "Plans & Services", "Amount", "Visits & interactions"),
            "real_estate", List.of("Buyer", "Properties", "Value", "Site visits & interactions"),
            "education", List.of("Student", "Enrolments", "Fee", "Interactions"),
            "generic", List.of("Customer", "Holdings", "Value", "Interactions"));

    /** A company (Accounts) has its own header fields and a related-contacts panel. */
    static Map<String, Object> forDomain(String domain, List<HoldingSource> holdings, String customerModule, List<ContactSource> contacts) {
        boolean company = "Accounts".equals(customerModule);
        var w = WORDS.getOrDefault(domain, WORDS.get("generic"));
        var holdingsLabel = "generic".equals(domain) && holdings.size() == 1 ? holdings.getFirst().label() : w.get(1);
        var panels = new ArrayList<Map<String, Object>>();
        panels.add(company
                // A company header shows only the fields it has a value for.
                ? Map.of("type", "profile-card", "hideEmpty", true,
                        "fields", List.of("displayName", "industry", "segment", "owner", "organisation", "email", "phone"))
                : Map.of("type", "profile-card", "fields", List.of("displayName", "organisation", "segment", "email", "phone")));
        panels.add(Map.of("type", "insights"));
        if (!holdings.isEmpty()) {
            panels.add(Map.of("type", "holdings-table", "columns", List.of(
                    Map.of("key", "label", "title", "Name"),
                    Map.of("key", "value", "title", w.get(2), "format", "inr"),
                    Map.of("key", "status", "title", "Status"))));
        }
        var labels = new LinkedHashMap<String, String>(Map.of("customer", company ? "Company" : w.get(0),
                "holdings", holdingsLabel, "timeline", w.get(3)));
        if (!contacts.isEmpty()) {
            panels.add(Map.of("type", "contacts-list"));
            var own = contacts.getFirst().label();
            labels.put("contacts", own == null || own.isBlank() ? "Contacts" : own);
        }
        panels.add(Map.of("type", "timeline", "limit", 20));
        return Map.of("domain", domain,
                "labels", labels,
                "panels", panels);
    }
}
