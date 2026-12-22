package com.c360.setup;

import com.c360.engine.ChartSpecValidator;
import com.c360.pack.ChartHint;
import com.c360.pack.DomainPack;
import com.c360.setup.OrgSchema.FieldMeta;
import com.c360.setup.OrgSchema.ModuleMeta;
import com.c360.setup.Validation.Issue;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * Checks an effective configuration against the schema snapshot. With no snapshot (a pack saved directly)
 * only the checks that need none run. floor is the set of "Module.Field" masks that must stay masked.
 */
@Component
public class ConfigValidator {
    private static final Set<String> MONEY = Set.of("currency", "number", "integer", "double", "bigint", "decimal", "long", "formula");
    private static final Set<String> DATES = Set.of("date", "datetime");

    public Validation validate(DomainPack pack, OrgSchema schema, Set<String> floor) {
        var errors = new ArrayList<Issue>();
        var warnings = new ArrayList<Issue>();
        var customerMeta = customer(pack, schema, errors);
        var customerModule = pack.customer() == null ? null : pack.customer().module();
        var seen = new HashSet<String>();
        var masked = pack.maskedFields() == null ? Set.<String>of() : pack.maskedFields();

        for (var h : pack.holdings() == null ? List.<DomainPack.HoldingSource>of() : pack.holdings()) {
            var id = h.module() + "|" + h.relatedList();
            var w = "holdings[" + id + "]";
            if (!seen.add(id)) errors.add(new Issue(w, "Two sources share this id."));
            var m = module(schema, h.module(), w, errors);
            required(m, h.nameField(), w + ".nameField", errors);
            var value = required(m, h.valueField(), w + ".valueField", errors);
            if (value != null && !MONEY.contains(type(value))) {
                errors.add(new Issue(w + ".valueField", "The value field must be a currency or number field, not " + type(value) + "."));
            }
            optional(m, h.statusField(), w + ".statusField", errors);
            optional(m, h.typeField(), w + ".typeField", errors);
            optional(m, h.refField(), w + ".refField", errors);
            var date = optional(m, h.dateField(), w + ".dateField", errors);
            if (date != null && !DATES.contains(type(date))) {
                errors.add(new Issue(w + ".dateField", "The date field must be a date or datetime field, not " + type(date) + "."));
            }
            // No locked() check: a masked date is never sent out, and its due tile says it is hidden.
            // A masked field may only be shown as a masked reference, never as the name, type, status or value.
            locked(floor, h.module(), h.nameField(), w + ".nameField", errors);
            locked(floor, h.module(), h.valueField(), w + ".valueField", errors);
            // The value is a number, which masking cannot hide, so a masked value field would silently show in clear.
            if (h.valueField() != null && masked.contains(h.module() + "." + h.valueField())
                    && !floor.contains(h.module() + "." + h.valueField())) {
                errors.add(new Issue(w + ".valueField", "A number cannot be masked: remove it from the masks or choose another field."));
            }
            locked(floor, h.module(), h.statusField(), w + ".statusField", errors);
            locked(floor, h.module(), h.typeField(), w + ".typeField", errors);
            path(schema, customerMeta, customerModule, h.module(), h.relatedList(), w, errors, warnings);
        }

        for (var t : pack.timeline() == null ? List.<DomainPack.TimelineSource>of() : pack.timeline()) {
            var id = t.module() + "|" + t.relatedList();
            var w = "timeline[" + id + "]";
            if (!seen.add(id)) errors.add(new Issue(w, "Two sources share this id."));
            var m = module(schema, t.module(), w, errors);
            if (t.channel() == null || t.channel().isBlank()) errors.add(new Issue(w + ".channel", "The channel is required."));
            var time = required(m, t.timeField(), w + ".timeField", errors);
            if (time != null && !DATES.contains(type(time))) {
                errors.add(new Issue(w + ".timeField", "The time field must be a date or datetime field, not " + type(time) + "."));
            }
            required(m, t.summaryField(), w + ".summaryField", errors);
            optional(m, t.kindField(), w + ".kindField", errors);
            locked(floor, t.module(), t.summaryField(), w + ".summaryField", errors);
            locked(floor, t.module(), t.kindField(), w + ".kindField", errors);
            path(schema, customerMeta, customerModule, t.module(), t.relatedList(), w, errors, warnings);
        }

        for (var c : pack.contacts()) {
            var id = c.module() + "|" + c.relatedList();
            var w = "contacts[" + id + "]";
            if (!seen.add(id)) errors.add(new Issue(w, "Two sources share this id."));
            var m = module(schema, c.module(), w, errors);
            required(m, c.nameField(), w + ".nameField", errors);
            optional(m, c.emailField(), w + ".emailField", errors);
            optional(m, c.phoneField(), w + ".phoneField", errors);
            optional(m, c.roleField(), w + ".roleField", errors);
            // No locked() check: every contact value is text, so a masked field is simply shown masked.
            path(schema, customerMeta, customerModule, c.module(), c.relatedList(), w, errors, warnings);
        }

        // An accepted AI chart hint may only name a source and fields of this pack, and never a masked field.
        var raw = pack.layout() != null && pack.layout().get(ChartHint.KEY) instanceof List<?> l ? l.size() : 0;
        var hints = ChartHint.from(pack.layout());
        if (raw > hints.size()) {
            errors.add(new Issue("layout.chartHints", "A chart hint is malformed, repeated or over the limit of " + ChartHint.MAX + "."));
        }
        var allowed = hints.isEmpty() || pack.holdings() == null || pack.timeline() == null
                ? new ChartSpecValidator.Allowed(java.util.Map.of(), masked) : ChartSpecValidator.Allowed.fromPack(pack);
        for (var hint : hints) {
            var w = "layout.chartHints[" + hint.id() + "]";
            var module = hint.sourceId().contains("|") ? hint.sourceId().substring(0, hint.sourceId().indexOf('|')) : hint.sourceId();
            var named = new ArrayList<>(hint.fields());
            if (hint.measure() != null) named.add(hint.measure());
            // The mask floor counts too, so a hint cannot name a field the scan always masks.
            named.stream().filter(f -> floor.contains(module + "." + f))
                    .forEach(f -> errors.add(new Issue(w, "Field " + f + " is masked; a chart hint cannot use it.")));
            var problem = ChartSpecValidator.checkAgainstPack(
                    new ChartSpecValidator.Proposal(hint.kind(), hint.sourceId(), hint.fields(), hint.measure(), 1, 0), allowed);
            if (problem != null && errors.stream().noneMatch(i -> i.where().equals(w))) errors.add(new Issue(w, "The chart hint is not valid: " + problem + "."));
        }

        for (var entry : floor) {
            if (!masked.contains(entry) && exists(schema, entry)) {
                errors.add(new Issue("maskedFields[" + entry + "]", entry + " must stay masked."));
            }
        }
        for (var entry : masked) {
            if (!exists(schema, entry) && schema != null) {
                warnings.add(new Issue("maskedFields[" + entry + "]", "This masked field is not in the latest scan."));
            }
        }
        return new Validation(errors.isEmpty(), List.copyOf(errors), List.copyOf(warnings));
    }

    private static ModuleMeta customer(DomainPack pack, OrgSchema schema, List<Issue> errors) {
        var c = pack.customer();
        if (c == null || c.module() == null) {
            errors.add(new Issue("customer.module", "No customer module is chosen."));
            return null;
        }
        var m = schema == null ? null : schema.module(c.module());
        if (schema != null && m == null) errors.add(new Issue("customer.module", "Module " + c.module() + " is not in the latest scan."));
        var fields = c.fields() == null ? java.util.Map.<String, String>of() : c.fields();
        if (fields.get("displayName") == null || fields.get("displayName").isBlank()) {
            errors.add(new Issue("customer.fields.displayName", "Pick the field that holds the customer's name."));
        }
        for (var e : fields.entrySet()) {
            if (m != null && e.getValue() != null && !m.has(e.getValue())) {
                errors.add(new Issue("customer.fields." + e.getKey(), "Field " + e.getValue() + " is not in " + c.module() + "."));
            }
        }
        return m;
    }

    private static ModuleMeta module(OrgSchema schema, String name, String where, List<Issue> errors) {
        if (schema == null) return null;
        var m = name == null ? null : schema.module(name);
        if (m == null) errors.add(new Issue(where + ".module", "Module " + name + " is not in the latest scan."));
        return m;
    }

    /** A required field: must be set, and exist in the module. Returns it when it can be checked further. */
    private static FieldMeta required(ModuleMeta m, String field, String where, List<Issue> errors) {
        if (field == null || field.isBlank()) {
            errors.add(new Issue(where, "This field is required."));
            return null;
        }
        return optional(m, field, where, errors);
    }

    private static FieldMeta optional(ModuleMeta m, String field, String where, List<Issue> errors) {
        if (field == null || m == null) return null;
        var found = m.fields().stream().filter(f -> field.equals(f.apiName())).findFirst().orElse(null);
        if (found == null) errors.add(new Issue(where, "Field " + field + " is not in " + m.apiName() + "."));
        return found;
    }

    private static void locked(Set<String> floor, String module, String field, String where, List<Issue> errors) {
        if (field != null && floor.contains(module + "." + field)) {
            errors.add(new Issue(where, module + "." + field + " is masked; it can only be used as a reference field."));
        }
    }

    private static void path(OrgSchema schema, ModuleMeta customerMeta, String customerModule, String module, String relatedList,
                             String where, List<Issue> errors, List<Issue> warnings) {
        var w = where + ".relatedList";
        if (relatedList == null || relatedList.isBlank()) {
            errors.add(new Issue(w, "How to reach this module from the customer is missing."));
            return;
        }
        if (schema == null) return;
        // What_Id points at whatever the activity is about (a company, a deal, ...), so it has no single lookup module.
        if ("lookup:What_Id".equals(relatedList) && AutoMapper.WHAT_ID_MODULES.contains(module)) {
            var m = schema.module(module);
            if (m == null) return;
            if (!m.has("What_Id")) errors.add(new Issue(w, "Lookup field What_Id is not in " + module + "."));
            else if ("Contacts".equals(customerModule)) warnings.add(new Issue(w, "What_Id does not point at contacts; use Who_Id."));
            return;
        }
        if (relatedList.startsWith("lookup:")) {
            var name = relatedList.substring("lookup:".length());
            var m = schema.module(module);
            if (m == null) return;   // already reported as a missing module
            var f = m.fields().stream().filter(x -> name.equals(x.apiName())).findFirst().orElse(null);
            if (f == null) {
                errors.add(new Issue(w, "Lookup field " + name + " is not in " + module + "."));
            } else if (!"lookup".equals(type(f))) {
                warnings.add(new Issue(w, name + " is a " + type(f) + " field, not a lookup."));
            } else if (f.lookupModule() != null && !f.lookupModule().equals(customerModule)) {
                warnings.add(new Issue(w, "Who_Id".equals(name) && !"Contacts".equals(customerModule)
                        ? "Who_Id points at contacts only, but the customer module is " + customerModule + "."
                        : name + " points at " + f.lookupModule() + ", not the customer module " + customerModule + "."));
            }
        } else if (customerMeta != null && !customerMeta.relatedLists().containsValue(relatedList)) {
            errors.add(new Issue(w, relatedList + " is not a related list of " + customerModule + "."));
        }
    }

    private static boolean exists(OrgSchema schema, String entry) {
        if (schema == null) return true;
        int dot = entry.indexOf('.');
        if (dot <= 0) return false;
        var m = schema.module(entry.substring(0, dot));
        return m != null && m.has(entry.substring(dot + 1));
    }

    private static String type(FieldMeta f) { return f.dataType() == null ? "" : f.dataType().toLowerCase(); }
}
