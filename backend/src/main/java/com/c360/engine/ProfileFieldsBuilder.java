package com.c360.engine;

import com.c360.model.ProfileField;
import com.c360.pack.DomainPack;
import com.c360.setup.OrgSchema.FieldMeta;
import com.c360.setup.SchemaScanner;
import com.c360.setup.SensitiveFields;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * profile.fields: the customer record's other fields, so the widget can show a Profile tab for any org without a
 * per-field setup step. Which fields exist comes from the CRM's own field list; whether a value may be shown comes
 * from the pack's masks plus the mask floor (SensitiveFields), applied here on the server.
 *
 * <p>A masked text is sent through the engine's emit() (last four characters, or a masked email). A masked date,
 * number, amount, yes/no or long text is sent as no value at all, because even a few characters of it reveal too much.
 */
final class ProfileFieldsBuilder {
    private ProfileFieldsBuilder() {}

    /** Most fields sent, most characters per value, and most field names asked of Zoho (its limit per record read is 50). */
    static final int MAX_FIELDS = 30;
    static final int MAX_VALUE = 200;
    static final int MAX_REQUESTED = 50;

    /** System bookkeeping that tells a person nothing about the customer. */
    private static final Set<String> NOISE = Set.of("id", "Created_By", "Modified_By", "Created_Time", "Modified_Time",
            "Last_Activity_Time", "Tag", "Layout", "Record_Image", "Unsubscribed_Mode", "Unsubscribed_Time");

    /** Types whose masked value is hidden entirely, not shortened. */
    private static final Set<String> HIDE_WHEN_MASKED = Set.of("date", "datetime", "number", "currency", "boolean", "textarea");

    private static final Pattern ADDRESS = Pattern.compile(
            ".*\\b(street|city|state|country|zip|postal|pincode|pin code|address|locality|district)\\b.*");

    /** A field of the customer module that may be shown, with the widget type it is shown as. */
    record Candidate(String api, String label, String type, FieldMeta meta) {}

    /** The field list reduced to the showable fields, in the CRM's order. Unknown or unsafe types are left out. */
    static List<Candidate> candidates(List<Map<String, Object>> metadata) {
        var out = new ArrayList<Candidate>();
        for (var m : metadata == null ? List.<Map<String, Object>>of() : metadata) {
            if (Boolean.FALSE.equals(m.get("visible"))) continue;
            var meta = SchemaScanner.fieldMeta(m);
            var api = meta.apiName();
            if (api == null || !api.matches("[A-Za-z][A-Za-z0-9_]*") || NOISE.contains(api) || api.endsWith("__s")) continue;
            var type = type(meta.dataType());
            if (type == null) continue;
            out.add(new Candidate(api, meta.label() == null || meta.label().isBlank() ? api.replace('_', ' ') : meta.label(), type, meta));
        }
        return out;
    }

    static List<ProfileField> build(DomainPack pack, String module, List<Candidate> candidates, Map<String, Object> record) {
        var out = new ArrayList<ProfileField>();
        for (var c : candidates) {
            if (out.size() >= MAX_FIELDS) break;
            var raw = text(record.get(c.api()));
            if (raw == null || raw.isBlank()) continue;
            // The pack's masks and the floor both apply: a field added after the last scan is still masked by its name or type.
            boolean masked = pack.maskedFields().contains(module + "." + c.api()) || SensitiveFields.alwaysMasked(c.meta());
            // Hidden types send no value; masked text goes through the engine's one masking path (a date written as text gives null).
            var value = masked && HIDE_WHEN_MASKED.contains(c.type()) ? null
                    : Customer360Engine.emitValue(masked, raw, "textarea".equals(c.type()));
            out.add(new ProfileField(c.api(), c.label(), cut(value), group(c), c.type(), masked));
        }
        return List.copyOf(out);
    }

    private static String cut(String v) {
        return v == null || v.length() <= MAX_VALUE ? v : v.substring(0, MAX_VALUE - 1) + "…";
    }

    /** Zoho's data_type as the widget's type; null for types that are not plain values (files, images, sub-forms). */
    private static String type(String dataType) {
        if (dataType == null) return null;
        return switch (dataType) {
            case "text", "string" -> "text";
            case "textarea" -> "textarea";
            case "email" -> "email";
            case "phone" -> "phone";
            case "website" -> "url";
            case "picklist", "multiselectpicklist" -> "picklist";
            case "lookup", "ownerlookup" -> "lookup";
            case "date" -> "date";
            case "datetime" -> "datetime";
            case "integer", "bigint", "double", "autonumber", "percent" -> "number";
            case "currency" -> "currency";
            case "boolean" -> "boolean";
            default -> null;
        };
    }

    private static String group(Candidate c) {
        if (Set.of("email", "phone", "url").contains(c.type())) return "contact";
        if (ADDRESS.matcher(c.meta().words()).matches()) return "address";
        if (c.type().equals("date") || c.type().equals("datetime")) return "dates";
        return "details";
    }

    /** A CRM value as plain text: lookups by name, lists joined, numbers without exponent. */
    private static String text(Object o) {
        if (o == null) return null;
        if (o instanceof Map<?, ?> m) return Objects.toString(m.get("name"), null);
        if (o instanceof List<?> l) {
            var parts = l.stream().map(ProfileFieldsBuilder::text).filter(p -> p != null && !p.isBlank()).toList();
            return parts.isEmpty() ? null : String.join(", ", parts);
        }
        if (o instanceof Number n) return new BigDecimal(n.toString()).stripTrailingZeros().toPlainString();
        return o.toString().trim();
    }
}
