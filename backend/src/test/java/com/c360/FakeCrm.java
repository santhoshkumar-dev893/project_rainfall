package com.c360;

import com.c360.zoho.CrmClient;
import com.c360.zoho.RowPage;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** An in-memory CRM org: metadata for the auto-mapper, records for the engine. */
class FakeCrm implements CrmClient {
    final List<Map<String, Object>> modules = new ArrayList<>();
    final Map<String, List<Map<String, Object>>> fields = new HashMap<>();
    final Map<String, List<Map<String, Object>>> relatedLists = new HashMap<>();
    final Map<String, Map<String, Object>> records = new HashMap<>();
    final Map<String, List<Map<String, Object>>> related = new HashMap<>();

    FakeCrm module(String api, String label, Map<String, Object>... fs) {
        modules.add(Map.of("api_name", api, "plural_label", label, "api_supported", true, "status", "visible"));
        fields.put(api, List.of(fs));
        return this;
    }

    FakeCrm relatedList(String parent, String childModule, String listName) {
        relatedLists.computeIfAbsent(parent, k -> new ArrayList<>())
                .add(Map.of("api_name", listName, "module", Map.of("api_name", childModule)));
        return this;
    }

    static Map<String, Object> f(String api, String label, String type) {
        return Map.of("api_name", api, "field_label", label, "data_type", type);
    }

    static Map<String, Object> pick(String api, String label, String... values) {
        return Map.of("api_name", api, "field_label", label, "data_type", "picklist",
                "pick_list_values", java.util.Arrays.stream(values).map(v -> Map.of("display_value", v)).toList());
    }

    static Map<String, Object> lookup(String api, String label, String module) {
        return Map.of("api_name", api, "field_label", label, "data_type", "lookup",
                "lookup", Map.of("module", Map.of("api_name", module)));
    }

    // runtime behaviour, keyed like related / byLookup entries
    final Map<String, RuntimeException> failing = new HashMap<>();
    final Map<String, Long> delays = new HashMap<>();
    final java.util.Set<String> truncated = new java.util.HashSet<>();
    final List<String> requested = new java.util.concurrent.CopyOnWriteArrayList<>();
    final List<String> recordFields = new java.util.concurrent.CopyOnWriteArrayList<>();
    final List<String> orderBys = new java.util.concurrent.CopyOnWriteArrayList<>();
    final java.util.concurrent.atomic.AtomicInteger inFlight = new java.util.concurrent.atomic.AtomicInteger();
    final java.util.concurrent.atomic.AtomicInteger maxInFlight = new java.util.concurrent.atomic.AtomicInteger();

    private RowPage serve(String key) {
        int now = inFlight.incrementAndGet();
        maxInFlight.accumulateAndGet(now, Math::max);
        try {
            var delay = delays.get(key);
            if (delay != null) {
                try { Thread.sleep(delay); } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(e); }
            }
            var failure = failing.get(key);
            if (failure != null) throw failure;
            return new RowPage(related.getOrDefault(key, List.of()), truncated.contains(key));
        } finally {
            inFlight.decrementAndGet();
        }
    }

    @Override public RowPage relatedPage(String module, String id, String list, String f) {
        return serve(module + "/" + id + "/" + list);
    }
    @Override public RowPage byLookupPage(String module, String field, String id, String f, int limit, String orderByDesc) {
        orderBys.add(module + ":" + orderByDesc);
        requested.add(f);
        return serve(module + "?" + field + "=" + id);
    }

    @Override public Optional<Map<String, Object>> getRecord(String module, String id, String f) {
        recordFields.add(f);
        return Optional.ofNullable(records.get(module + "/" + id));
    }
    @Override public List<Map<String, Object>> related(String module, String id, String list, String f) {
        return related.getOrDefault(module + "/" + id + "/" + list, List.of());
    }
    @Override public List<Map<String, Object>> byLookup(String module, String field, String id, String f, int limit) {
        return related.getOrDefault(module + "?" + field + "=" + id, List.of());
    }
    @Override public List<Map<String, Object>> modules() { return modules; }
    @Override public List<Map<String, Object>> fields(String module) { return fields.getOrDefault(module, List.of()); }
    @Override public List<Map<String, Object>> relatedLists(String module) { return relatedLists.getOrDefault(module, List.of()); }

    /** Contacts + Calls + Cases, shared by every test org. */
    static FakeCrm withBasics() {
        var crm = new FakeCrm()
                .module("Contacts", "Contacts", f("Full_Name", "Contact Name", "text"), f("Email", "Email", "email"),
                        f("Phone", "Phone", "phone"), lookup("Account_Name", "Account Name", "Accounts"),
                        pick("Lead_Source", "Lead Source", "Web", "Referral"))
                .module("Accounts", "Accounts", f("Account_Name", "Account Name", "text"))
                .module("Calls", "Calls", f("Subject", "Subject", "text"), f("Call_Start_Time", "Call Start Time", "datetime"),
                        pick("Call_Type", "Call Type", "Inbound", "Outbound"), lookup("Who_Id", "Contact Name", "Contacts"))
                .module("Cases", "Cases", f("Subject", "Subject", "text"), f("Created_Time", "Created Time", "datetime"),
                        pick("Status", "Status", "New", "Closed"), lookup("Related_To", "Contact Name", "Contacts"))
                .module("Reports", "Reports");
        crm.relatedList("Contacts", "Calls", "Calls").relatedList("Contacts", "Cases", "Cases");
        return crm;
    }
}
