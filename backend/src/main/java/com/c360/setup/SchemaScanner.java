package com.c360.setup;

import com.c360.setup.OrgSchema.FieldMeta;
import com.c360.setup.OrgSchema.ModuleMeta;
import com.c360.zoho.CrmClient;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.stereotype.Component;

/** Reads the org's modules, fields and related lists through the CRM metadata API. Reads no records. */
@Component
public class SchemaScanner {
    /** Zoho system modules that never hold customer data. */
    private static final Set<String> SKIP = Set.of("Home", "Workqueue", "Reports", "Analytics", "Dashboards",
            "Feeds", "Approvals", "My_Jobs", "Documents", "Visits", "Social", "Google_AdWords", "Emails",
            "Email_Analytics", "Email_Template_Analytics", "EmailSentiment", "Calendar_Bookings",
            "Email_Templates", "Email_Drafts", "Functions", "Locking_Information", "ReactionConfigurations",
            "Unknown", "Forecasts", "SalesInbox", "Desk", "Projects", "Integration_logs");

    /** Reads the org's structure through the given client (the calling admin's own token). */
    public OrgSchema scan(CrmClient crm) {
        var modules = new ArrayList<ModuleMeta>();
        for (var m : crm.modules()) {
            var api = str(m.get("api_name"));
            if (api == null || SKIP.contains(api) || !Boolean.TRUE.equals(m.get("api_supported"))
                    || !"visible".equals(m.get("status"))) continue;
            modules.add(new ModuleMeta(api, str(m.get("plural_label")), fields(crm, api), relatedLists(crm, api)));
        }
        return new OrgSchema(modules);
    }

    private static List<FieldMeta> fields(CrmClient crm, String module) {
        var out = new ArrayList<FieldMeta>();
        for (var f : crm.fields(module)) out.add(fieldMeta(f));
        return out;
    }

    /** One CRM field description (as the metadata API returns it) reduced to what the mapper and the mask floor read. */
    @SuppressWarnings("unchecked")
    public static FieldMeta fieldMeta(Map<String, Object> f) {
        var lookup = f.get("lookup") instanceof Map<?, ?> l && l.get("module") instanceof Map<?, ?> lm
                ? str(lm.get("api_name")) : null;
        var picks = f.get("pick_list_values") instanceof List<?> pl
                ? pl.stream().map(v -> str(((Map<String, Object>) v).get("display_value"))).filter(Objects::nonNull).toList()
                : List.<String>of();
        var type = str(f.get("data_type"));
        // Totals such as Grand_Total are formula fields that return currency: treat them as money.
        if ("formula".equals(type) && f.get("formula") instanceof Map<?, ?> fm && "currency".equals(fm.get("return_type"))) {
            type = "currency";
        }
        return new FieldMeta(str(f.get("api_name")), str(f.get("field_label")), type,
                lookup, picks, isMasked(f), aiAllowed(f));
    }

    private static Map<String, String> relatedLists(CrmClient crm, String module) {
        var out = new HashMap<String, String>();
        for (var r : crm.relatedLists(module)) {
            if (r.get("module") instanceof Map<?, ?> m && m.get("api_name") != null && r.get("api_name") != null) {
                out.putIfAbsent(str(m.get("api_name")), str(r.get("api_name")));
            }
        }
        return out;
    }

    /** Zoho's own field masking setting. */
    private static boolean isMasked(Map<String, Object> f) {
        return f.get("mask_details") instanceof Map<?, ?>;
    }

    /**
     * Zoho's AI governance setting: may this field's data be sent to external AI models? A field with no governance
     * setting is allowed (the org never restricted it); one with a setting we cannot read as a list is not.
     */
    private static boolean aiAllowed(Map<String, Object> f) {
        if (!(f.get("ai_governance") instanceof Map<?, ?> g)) return true;
        return g.get("accessible_to_models") instanceof List<?> l && l.contains("external");
    }

    private static String str(Object o) { return o == null ? null : o.toString(); }
}
