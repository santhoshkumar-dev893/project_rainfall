package com.c360.setup;

import com.c360.pack.ChartHint;
import com.c360.pack.ConfigOp;
import com.c360.pack.DomainPack;
import com.c360.pack.DomainPack.ContactSource;
import com.c360.pack.DomainPack.CustomerSource;
import com.c360.pack.DomainPack.HoldingSource;
import com.c360.pack.DomainPack.TimelineSource;
import com.c360.setup.Validation.Issue;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * generated draft + typed overrides = effective draft. Pure and deterministic: the same inputs give the same
 * pack. Overrides apply in order. A new override that cannot apply is a bad request (strict); a stored one
 * whose target is gone after a re-scan is kept and reported as a warning.
 */
final class DraftComposer {
    private DraftComposer() {}

    /** One holding, timeline or contacts source, with its id, whether it is switched on and its template concept. */
    record Source(String id, String kind, String module, String label, boolean enabled, String concept) {}

    /**
     * floor is the "Module.Field" masks no override can remove (including the published ones). errors are the overrides that tried to: the
     * field stays masked in pack, and the error keeps the draft from being published.
     */
    record Effective(DomainPack pack, List<Source> sources, Set<String> floor, List<Issue> warnings, List<Issue> errors) {}

    private static final List<String> HOLDING_ROLES = List.of("nameField", "valueField", "statusField", "typeField", "refField", "dateField");
    private static final List<String> TIMELINE_ROLES = List.of("timeField", "summaryField", "kindField");
    private static final List<String> CONTACT_ROLES = List.of("nameField", "emailField", "phoneField", "roleField");
    private static final Set<String> CUSTOMER_ROLES = Set.of("displayName", "organisation", "segment", "email", "phone", "industry", "owner");
    private static final String HOLDING = "HOLDING";
    private static final String TIMELINE = "TIMELINE";
    private static final String CONTACTS = "CONTACTS";

    private static final class Src {
        final String kind;
        boolean enabled = true;
        boolean generated;   // came from the scan, not added by the admin
        final Map<String, String> a = new LinkedHashMap<>();
        Src(String kind) { this.kind = kind; }
        String id() { return a.get("module") + "|" + a.get("relatedList"); }
        boolean supports(String role) {
            return (HOLDING.equals(kind) ? HOLDING_ROLES : CONTACTS.equals(kind) ? CONTACT_ROLES : TIMELINE_ROLES).contains(role);
        }
    }

    private static final class State {
        String customerModule;
        String domain;
        final Map<String, String> customerFields = new LinkedHashMap<>();
        final List<Src> sources = new ArrayList<>();
        final List<ConfigOp> maskOps = new ArrayList<>();
        final Map<String, ChartHint> hints = new LinkedHashMap<>();   // accepted AI suggestions, by id
    }

    /** Ops at index strictFrom or later throw IllegalArgumentException when they cannot apply. */
    static Effective compose(DomainPack generated, OrgSchema schema, List<ConfigOp> ops, int strictFrom) {
        return compose(generated, schema, ops, strictFrom, Set.of());
    }

    /**
     * published is the masks of the live version. They join the floor, so a new draft or a re-scan can never show
     * one of those fields in clear, and what the preview shows is what publishing would make live.
     */
    static Effective compose(DomainPack generated, OrgSchema schema, List<ConfigOp> ops, int strictFrom, Set<String> published) {
        var st = new State();
        if (generated.customer() != null) {
            st.customerModule = generated.customer().module();
            if (generated.customer().fields() != null) st.customerFields.putAll(generated.customer().fields());
        }
        st.domain = generated.domain();
        for (var h : generated.holdings() == null ? List.<HoldingSource>of() : generated.holdings()) {
            st.sources.add(source(h));
        }
        for (var t : generated.timeline() == null ? List.<TimelineSource>of() : generated.timeline()) {
            st.sources.add(source(t));
        }
        generated.contacts().forEach(c -> st.sources.add(source(c)));

        var warnings = new ArrayList<Issue>();
        for (int i = 0; i < ops.size(); i++) {
            var problem = apply(ops.get(i), st, schema);
            if (problem == null) continue;
            if (i >= strictFrom) throw new IllegalArgumentException("ops[" + (i - strictFrom) + "]: " + problem);
            warnings.add(new Issue("overrides[" + i + "]", "Kept, but not applied: " + problem));
        }

        // Masks last, so the floor follows the customer module and holdings the overrides settled on.
        var modules = new ArrayList<String>();
        if (st.customerModule != null) modules.add(st.customerModule);
        st.sources.stream().filter(s -> s.enabled && !TIMELINE.equals(s.kind)).forEach(s -> modules.add(s.a.get("module")));
        var floor = new TreeSet<String>();
        if (generated.maskedFields() != null) floor.addAll(generated.maskedFields());
        floor.addAll(typedFloor(schema, modules));
        floor.addAll(published);
        var masks = new TreeSet<>(floor);
        st.sources.stream().filter(s -> s.enabled && HOLDING.equals(s.kind) && s.a.get("refField") != null)
                .forEach(s -> masks.add(s.a.get("module") + "." + s.a.get("refField")));
        var errors = new ArrayList<Issue>();
        // Only the last mask override of a field counts: a removal the admin later took back is not an attempt.
        var lastMaskOp = new LinkedHashMap<String, ConfigOp>();
        st.maskOps.forEach(op -> lastMaskOp.put(op.field(), op));
        for (var op : lastMaskOp.values()) {
            if ("ADD_MASK".equals(op.op())) {
                masks.add(op.field());
            } else if (floor.contains(op.field())) {
                // A floor mask stays in the effective draft, so the preview and the engine never show it in clear.
                var issue = new Issue("maskedFields[" + op.field() + "]", op.field() + " must stay masked.");
                errors.add(issue);
            } else {
                masks.remove(op.field());
            }
        }

        var holdings = new ArrayList<HoldingSource>();
        var timeline = new ArrayList<TimelineSource>();
        var contacts = new ArrayList<ContactSource>();
        var sources = new ArrayList<Source>();
        for (var s : st.sources) {
            var a = s.a;
            if (HOLDING.equals(s.kind)) {
                sources.add(new Source(s.id(), s.kind, a.get("module"), a.get("label"), s.enabled, a.get("concept")));
                if (s.enabled) holdings.add(new HoldingSource(a.get("module"), a.get("relatedList"), a.get("label"), a.get("nameField"),
                        a.get("valueField"), a.get("statusField"), a.get("typeField"), a.get("refField"), a.get("concept"), null,
                        // Not editable: it follows from the module, so an added source cannot skip the currency check.
                        schema == null ? a.get("currencyField") : AutoMapper.currencyField(schema.module(a.get("module"))),
                        a.get("dateField")));
            } else if (CONTACTS.equals(s.kind)) {
                sources.add(new Source(s.id(), s.kind, a.get("module"), a.get("label"), s.enabled, null));
                if (s.enabled) contacts.add(new ContactSource(a.get("module"), a.get("relatedList"), a.get("label"), a.get("nameField"),
                        a.get("emailField"), a.get("phoneField"), a.get("roleField")));
            } else {
                sources.add(new Source(s.id(), s.kind, a.get("module"), a.get("channel"), s.enabled, null));
                if (s.enabled) timeline.add(new TimelineSource(a.get("module"), a.get("relatedList"), a.get("channel"),
                        a.get("timeField"), a.get("summaryField"), a.get("kindField")));
            }
        }
        var customer = generated.customer() == null && st.customerModule == null ? null
                : new CustomerSource(st.customerModule, Collections.unmodifiableMap(new LinkedHashMap<>(st.customerFields)));
        var layout = Layouts.forDomain(generated.domain(), holdings, st.customerModule, contacts);
        if (!st.hints.isEmpty()) {
            // Accepted AI suggestions ride along in the layout as hints. They change nothing until published, and the
            // engine uses one only when the validator agrees with the live data; publish rejects a bad one.
            var withHints = new LinkedHashMap<String, Object>(layout);
            withHints.put(ChartHint.KEY, st.hints.values().stream().map(ChartHint::toMap).toList());
            layout = Collections.unmodifiableMap(withHints);
        }
        var pack = new DomainPack(generated.tenantId(), generated.domain(), generated.confidence(), DomainPack.Status.PROPOSED,
                customer, List.copyOf(holdings), List.copyOf(timeline), Collections.unmodifiableSet(masks),
                layout, generated.evidence(), List.copyOf(contacts));
        return new Effective(pack, List.copyOf(sources), Collections.unmodifiableSet(floor), List.copyOf(warnings), List.copyOf(errors));
    }

    private static Src source(HoldingSource h) {
        var s = new Src(HOLDING);
        s.generated = true;
        s.enabled = DomainTemplates.onByDefault(h.concept()) && !Boolean.TRUE.equals(h.startsOff());
        s.a.put("module", h.module()); s.a.put("relatedList", h.relatedList()); s.a.put("label", h.label());
        s.a.put("nameField", h.nameField()); s.a.put("valueField", h.valueField()); s.a.put("statusField", h.statusField());
        s.a.put("typeField", h.typeField()); s.a.put("refField", h.refField()); s.a.put("concept", h.concept());
        s.a.put("currencyField", h.currencyField()); s.a.put("dateField", h.dateField());
        return s;
    }

    private static Src source(TimelineSource t) {
        var s = new Src(TIMELINE);
        s.generated = true;
        s.a.put("module", t.module()); s.a.put("relatedList", t.relatedList()); s.a.put("channel", t.channel());
        s.a.put("timeField", t.timeField()); s.a.put("summaryField", t.summaryField()); s.a.put("kindField", t.kindField());
        return s;
    }

    private static Src source(ContactSource c) {
        var s = new Src(CONTACTS);
        s.generated = true;
        s.a.put("module", c.module()); s.a.put("relatedList", c.relatedList()); s.a.put("label", c.label());
        s.a.put("nameField", c.nameField()); s.a.put("emailField", c.emailField()); s.a.put("phoneField", c.phoneField());
        s.a.put("roleField", c.roleField());
        return s;
    }

    /**
     * After a customer module change, points the scanned sources at the new module and adds the ones only it has,
     * keeping what the admin edited. A source with no way to the new module stays, and the validator warns about it.
     * Sources the admin added are left alone.
     */
    private static void repath(State st, OrgSchema schema) {
        var customer = schema.module(st.customerModule);
        var fresh = AutoMapper.sources(schema, customer, st.domain);
        var found = new ArrayList<Src>();
        fresh.holdings().forEach(h -> found.add(source(h)));
        fresh.timeline().forEach(t -> found.add(source(t)));
        fresh.contacts().forEach(c -> found.add(source(c)));
        // A person has no related contacts.
        st.sources.removeIf(s -> CONTACTS.equals(s.kind) && fresh.contacts().isEmpty());
        for (var f : found) {
            var same = st.sources.stream()
                    .filter(s -> s.generated && s.kind.equals(f.kind) && s.a.get("module").equals(f.a.get("module")))
                    .findFirst().orElse(null);
            if (!find(st, f.id()).isEmpty()) continue;
            if (same != null) same.a.put("relatedList", f.a.get("relatedList"));
            else st.sources.add(f);
        }
    }

    /** Fields of these modules the scan always masks: email and phone typed, masked in Zoho, or named like an identifier. */
    static Set<String> typedFloor(OrgSchema schema, Collection<String> modules) {
        var out = new TreeSet<String>();
        if (schema == null) return out;
        for (var name : modules) {
            var m = schema.module(name);
            if (m == null) continue;
            for (var f : m.fields()) {
                if (SensitiveFields.alwaysMasked(f)) out.add(name + "." + f.apiName());
            }
        }
        return out;
    }

    /** Returns null when applied, otherwise why it could not be. */
    private static String apply(ConfigOp op, State st, OrgSchema schema) {
        var kind = op.op() == null ? "" : op.op();
        switch (kind) {
            case "DISABLE_SOURCE", "ENABLE_SOURCE" -> {
                var hits = find(st, op.sourceId());
                if (hits.isEmpty()) return "unknown source " + op.sourceId();
                hits.forEach(s -> s.enabled = "ENABLE_SOURCE".equals(kind));
            }
            case "SET_FIELD" -> {
                var hits = find(st, op.sourceId());
                if (hits.isEmpty()) return "unknown source " + op.sourceId();
                var usable = hits.stream().filter(s -> s.supports(String.valueOf(op.role()))).toList();
                if (usable.isEmpty()) return "role " + op.role() + " does not apply to " + op.sourceId();
                usable.forEach(s -> s.a.put(op.role(), blank(op.field())));
            }
            case "SET_LABEL" -> {
                var hits = find(st, op.sourceId()).stream().filter(s -> !TIMELINE.equals(s.kind)).toList();
                if (hits.isEmpty()) return "no holding " + op.sourceId();
                if (op.label() == null || op.label().isBlank()) return "label is required";
                hits.forEach(s -> s.a.put("label", op.label()));
            }
            case "SET_CUSTOMER_FIELD" -> {
                if (op.role() == null || !CUSTOMER_ROLES.contains(op.role())) return "unknown customer role " + op.role();
                if (blank(op.field()) == null) st.customerFields.remove(op.role()); else st.customerFields.put(op.role(), op.field());
            }
            case "SET_CUSTOMER_MODULE" -> {
                if (blank(op.module()) == null) return "module is required";
                if (schema != null && schema.module(op.module()) == null) return "module " + op.module() + " is not in the latest scan";
                boolean changed = !op.module().equals(st.customerModule);
                st.customerModule = op.module();
                st.customerFields.clear();   // the admin picks the fields again for the new module
                if (changed && schema != null) repath(st, schema);
            }
            case "ADD_HOLDING", "ADD_TIMELINE" -> {
                var holding = "ADD_HOLDING".equals(kind);
                if (blank(op.module()) == null || blank(op.relatedList()) == null) return "module and relatedList are required";
                if (!holding && blank(op.channel()) == null) return "channel is required";
                var s = new Src(holding ? HOLDING : TIMELINE);
                s.a.put("module", op.module()); s.a.put("relatedList", op.relatedList());
                if (holding) s.a.put("label", blank(op.label()) != null ? op.label() : labelOf(schema, op.module()));
                else s.a.put("channel", op.channel());
                for (var role : holding ? HOLDING_ROLES : TIMELINE_ROLES) s.a.put(role, null);
                if (op.fields() != null) {
                    for (var e : op.fields().entrySet()) {
                        if (!s.supports(e.getKey())) return "role " + e.getKey() + " does not apply";
                        s.a.put(e.getKey(), blank(e.getValue()));
                    }
                }
                if (!find(st, s.id()).isEmpty()) return "source " + s.id() + " already exists";
                st.sources.add(s);
            }
            case "ADD_MASK", "REMOVE_MASK" -> {
                if (op.field() == null || !op.field().matches("[^.\\s]+\\.[^.\\s]+")) return "field must look like Module.Field";
                st.maskOps.add(op);
            }
            case "ACCEPT_CHART_HINT" -> {
                var h = op.hint();
                if (h == null || !h.wellFormed()) return "the chart hint is missing or incomplete";
                if (st.hints.size() >= ChartHint.MAX && !st.hints.containsKey(h.id())) return "at most " + ChartHint.MAX + " chart hints";
                st.hints.put(h.id(), h);
            }
            case "REMOVE_CHART_HINT" -> {
                var id = op.suggestionId();
                if (id == null || !id.matches("[0-9a-f]{12}")) return "the suggestion id is missing or malformed";
                st.hints.remove(id);   // not in the draft: nothing to do
            }
            default -> { return "unknown op " + op.op(); }
        }
        return null;
    }

    private static List<Src> find(State st, String id) {
        return st.sources.stream().filter(s -> s.id().equals(id)).toList();
    }

    private static String labelOf(OrgSchema schema, String module) {
        var m = schema == null ? null : schema.module(module);
        return m != null && m.label() != null ? m.label() : module;
    }

    private static String blank(String s) { return s == null || s.isBlank() ? null : s; }
}
