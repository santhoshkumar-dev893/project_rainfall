package com.c360.setup;

import com.c360.pack.DomainPack;
import com.c360.pack.DomainPack.ContactSource;
import com.c360.pack.DomainPack.CustomerSource;
import com.c360.pack.DomainPack.HoldingSource;
import com.c360.pack.DomainPack.TimelineSource;
import com.c360.setup.OrgSchema.FieldMeta;
import com.c360.setup.OrgSchema.ModuleMeta;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.stereotype.Component;

/**
 * Turns an org's schema into a proposed DomainPack: which module is the customer (a person, or a company when only
 * the company has records of its own), which modules are
 * their holdings, which are interactions, what to mask and how to label it all.
 */
@Component
public class AutoMapper {
    private static final Set<String> ACTIVITY = Set.of("Calls", "Events", "Tasks", "Cases");
    private static final Set<String> NOT_HOLDINGS = Set.of("Contacts", "Accounts", "Leads", "Campaigns",
            "Solutions", "Vendors", "Price_Books", "Products", "Purchase_Orders");
    /** Standard sales modules: holdings only when the org has nothing more specific. */
    private static final Set<String> SALES = Set.of("Deals", "Invoices", "Quotes", "Sales_Orders", "Purchase_Orders");
    /** The only modules whose records can point at a company through What_Id (Zoho COQL). */
    static final Set<String> WHAT_ID_MODULES = Set.of("Calls", "Events", "Tasks");

    /** The sources that reach one customer module, plus why. */
    record Sources(List<HoldingSource> holdings, List<TimelineSource> timeline, List<ContactSource> contacts,
                   List<String> evidence) {}

    private final DomainDetector detector = new DomainDetector();

    public DomainPack propose(String tenantId, OrgSchema schema) {
        var evidence = new ArrayList<String>();
        var domain = detector.detect(schema);
        evidence.addAll(domain.evidence());

        var customer = pickCustomer(schema, domain.domain());
        evidence.add("Customer record: " + customer.label() + " (" + customer.apiName() + ").");
        if ("Accounts".equals(customer.apiName())) {
            evidence.add("Company view, because holdings link to " + customer.label() + ". The customer module can be changed.");
        } else if (schema.module("Accounts") != null) {
            evidence.add("Not " + schema.module("Accounts").label() + ": the customer is treated as an individual. The customer module can be changed.");
        }

        var sources = sources(schema, customer, domain.domain());
        var holdings = sources.holdings();
        var timeline = sources.timeline();
        var contacts = sources.contacts();
        evidence.addAll(sources.evidence());

        var masked = new LinkedHashSet<String>();
        for (var m : schema.modules()) {
            if (!m.apiName().equals(customer.apiName()) && holdings.stream().noneMatch(h -> h.module().equals(m.apiName()))
                    && contacts.stream().noneMatch(c -> c.module().equals(m.apiName()))) continue;
            for (var f : m.fields()) {
                if (SensitiveFields.alwaysMasked(f)) {
                    masked.add(m.apiName() + "." + f.apiName());
                }
            }
        }
        holdings.stream().filter(h -> h.refField() != null).forEach(h -> masked.add(h.module() + "." + h.refField()));
        if (!masked.isEmpty()) evidence.add("Masked on the server: " + String.join(", ", masked) + ".");

        var fields = customerFields(customer);
        return new DomainPack(tenantId, domain.domain(), domain.confidence(), DomainPack.Status.PROPOSED,
                new CustomerSource(customer.apiName(), fields),
                holdings, timeline, masked,
                Layouts.forDomain(domain.domain(), holdings, customer.apiName(), contacts), evidence, contacts);
    }

    /** Every source that reaches the given customer module. */
    static Sources sources(OrgSchema schema, ModuleMeta customer, String domain) {
        var evidence = new ArrayList<String>();
        var holdings = new ArrayList<HoldingSource>();
        holdingModules(schema, customer).forEach(m -> {
            var match = DomainTemplates.match(domain, m);
            var concept = match.concept();
            var name = nameField(m);
            var h = new HoldingSource(m.apiName(), relatedList(customer, m), m.label(),
                    name, preferred(moneyFields(m), concept == null ? List.of() : concept.value())
                            .or(() -> money(m)).map(FieldMeta::apiName).orElse(null),
                    pick(m, f -> isPicklist(f) && !isSystem(f) && f.words().matches(".*\\b(status|stage)\\b.*")),
                    pick(m, f -> isPicklist(f) && f.words().matches(".*\\b(type|product|plan|category)\\b.*")),
                    refField(m, name, concept),
                    concept == null ? null : concept.id(),
                    match.startsOff() ? Boolean.TRUE : null,
                    currencyField(m),
                    renewalDate(m, concept));
            holdings.add(h);
            evidence.add("Holding: " + m.label() + ", because it links to " + customer.label()
                    + " and has an amount field (" + h.valueField() + ").");
            if (concept != null) {
                evidence.add(m.label() + " looks like " + concept.label() + " (by its name and fields)."
                        + (concept.onByDefault() ? "" : " Off by default: switch it on if you want it."));
            } else if (!match.tied().isEmpty()) {
                var others = match.tied().stream().map(DomainTemplates.Concept::label).collect(Collectors.joining(" and "));
                evidence.add(m.label() + " matches " + match.guess().label() + " and " + others + " equally, so it is left generic."
                        + (match.startsOff() ? " Off by default: switch it on if you want it." : ""));
            } else if (match.guess() != null) {
                evidence.add(m.label() + " might be " + match.guess().label() + ", but the match is weak, so it is left generic.");
            }
        });

        // In a recognised domain, domain modules (Loans, Policies, Units) are the holdings; generic sales
        // modules (Deals, Invoices) stay only when nothing more specific was found.
        Predicate<HoldingSource> plainSales = h -> SALES.contains(h.module()) && h.concept() == null;
        if (!"generic".equals(domain) && holdings.stream().anyMatch(plainSales.negate())) {
            var dropped = holdings.stream().filter(plainSales).map(HoldingSource::module).toList();
            if (!dropped.isEmpty()) {
                holdings.removeIf(plainSales);
                evidence.removeIf(e -> dropped.stream().anyMatch(d -> e.startsWith("Holding: " + schema.module(d).label() + ",")));
                evidence.add("Left out as holdings in a " + domain + " org: " + String.join(", ", dropped) + ".");
            }
        }
        holdings.sort(Comparator.comparingInt(h -> DomainTemplates.order(domain, h.concept())));

        // A module that matches a concept but has no amount cannot be a holding: say so instead of dropping it silently.
        schema.modules().stream()
                .filter(m -> !ACTIVITY.contains(m.apiName()) && !NOT_HOLDINGS.contains(m.apiName()))
                .filter(m -> !m.apiName().equals(customer.apiName()) && linksTo(m, customer) && money(m).isEmpty())
                .forEach(m -> {
                    var concept = DomainTemplates.match(domain, m).concept();
                    if (concept != null) {
                        evidence.add(m.label() + " looks like " + concept.label() + " but has no amount field, so it is not shown.");
                    }
                });

        var timeline = new ArrayList<TimelineSource>();
        addTimeline(timeline, schema, customer, "Calls", "CALL", "Call_Start_Time", "Subject", "Call_Type");
        addTimeline(timeline, schema, customer, "Events", "MEETING", "Start_DateTime", "Event_Title", null);
        addTimeline(timeline, schema, customer, "Cases", "CASE", "Created_Time", "Subject", "Status");
        addTimeline(timeline, schema, customer, "Tasks", "TASK", "Due_Date", "Subject", "Status");
        timeline.forEach(t -> evidence.add("Timeline: " + t.module() + " as " + t.channel() + "."));

        var contacts = contacts(schema, customer);
        contacts.forEach(c -> evidence.add("Related contacts: " + c.module() + " under " + customer.label() + "."));
        return new Sources(holdings, timeline, contacts, evidence);
    }

    /** The people under a company. A person as the customer has none. */
    private static List<ContactSource> contacts(OrgSchema schema, ModuleMeta customer) {
        var m = schema.module("Contacts");
        if (m == null || "Contacts".equals(customer.apiName()) || !linksTo(m, customer)) return List.of();
        var name = Stream.of("Full_Name", "Name", "Last_Name").filter(m::has).findFirst().orElse(null);
        if (name == null) return List.of();
        return List.of(new ContactSource("Contacts", relatedList(customer, m), m.label(), name,
                pick(m, f -> "email".equals(f.dataType())), pick(m, f -> "phone".equals(f.dataType())),
                pick(m, f -> (isText(f) || isPicklist(f)) && f.words().matches(".*\\b(title|designation|role)\\b.*"))));
    }

    private static List<ModuleMeta> holdingModules(OrgSchema schema, ModuleMeta customer) {
        return schema.modules().stream()
                .filter(m -> !ACTIVITY.contains(m.apiName()) && !NOT_HOLDINGS.contains(m.apiName()))
                .filter(m -> !m.apiName().equals(customer.apiName()) && linksTo(m, customer) && money(m).isPresent())
                .sorted(Comparator.comparing(ModuleMeta::apiName))
                .toList();
    }

    /**
     * The person (Contacts) by default: the customer is an individual. The company (Accounts) only when it has
     * holdings and people have none, or when the domain modules (loans, policies) link to the company and not to
     * people. Every org links Deals to both, so sales records alone never move the customer off the person.
     */
    private static ModuleMeta pickCustomer(OrgSchema schema, String domain) {
        var contacts = schema.module("Contacts");
        var accounts = schema.module("Accounts");
        if (accounts != null && (accounts.has("Account_Name") || accounts.has("Name"))) {
            var company = holdingModules(schema, accounts);
            var person = contacts == null ? List.<ModuleMeta>of() : holdingModules(schema, contacts);
            if (!company.isEmpty() && (person.isEmpty()
                    || hasDomainModule(company, domain) && !hasDomainModule(person, domain))) {
                return accounts;
            }
        }
        if (contacts != null) return contacts;
        return schema.modules().stream()
                .filter(m -> m.fields().stream().anyMatch(f -> "email".equals(f.dataType())))
                .filter(m -> m.fields().stream().anyMatch(f -> "phone".equals(f.dataType())))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("No module looks like a customer (needs email and phone fields)."));
    }

    private static boolean hasDomainModule(List<ModuleMeta> modules, String domain) {
        return modules.stream().anyMatch(m -> !SALES.contains(m.apiName()) || DomainTemplates.match(domain, m).concept() != null);
    }

    private static Map<String, String> customerFields(ModuleMeta c) {
        boolean company = "Accounts".equals(c.apiName());
        var map = new LinkedHashMap<String, String>();
        put(map, "displayName", c, f -> f.apiName().equals("Full_Name") || f.apiName().equals("Name")
                || (company && f.apiName().equals("Account_Name")));
        if (!company) put(map, "organisation", c, f -> "lookup".equals(f.dataType()) && "Accounts".equals(f.lookupModule()));
        if (company) {
            put(map, "industry", c, f -> isPicklist(f) && f.words().matches(".*\\bindustry\\b.*"));
            put(map, "owner", c, f -> f.apiName().equals("Owner"));
        }
        put(map, "email", c, f -> "email".equals(f.dataType()));
        put(map, "phone", c, f -> "phone".equals(f.dataType()));
        put(map, "segment", c, f -> isPicklist(f) && f.words().matches(".*\\b(segment|tier)\\b.*"));
        if (!map.containsKey("segment")) put(map, "segment", c, f -> isPicklist(f) && f.words().matches(".*\\bcategory\\b.*"));
        if (!map.containsKey("segment")) put(map, "segment", c, f -> isPicklist(f) && f.words().matches(".*\\bsource\\b.*"));
        if (company && !map.containsKey("segment")) put(map, "segment", c, f -> isPicklist(f) && f.words().matches(".*\\b(account type|rating)\\b.*"));
        return map;
    }

    private static void put(Map<String, String> map, String key, ModuleMeta m, Predicate<FieldMeta> p) {
        m.fields().stream().filter(p).findFirst().ifPresent(f -> map.put(key, f.apiName()));
    }

    private static void addTimeline(List<TimelineSource> out, OrgSchema s, ModuleMeta customer, String module,
                                    String channel, String time, String summary, String kind) {
        var m = s.module(module);
        if (m == null || !m.has(time) || !m.has(summary)) return;
        // Activities link to a person through Who_Id; querying it is reliable, while Contacts' activity
        // related lists differ between orgs and can come back empty. They link to a company through What_Id.
        String source;
        if ("Contacts".equals(customer.apiName())) {
            source = m.has("Who_Id") ? "lookup:Who_Id" : relatedList(customer, m);
        } else if (WHAT_ID_MODULES.contains(module) && m.has("What_Id")) {
            source = "lookup:What_Id";
        } else if (linksTo(m, customer)) {
            source = relatedList(customer, m);
        } else {
            return;   // no way from this company to these records
        }
        out.add(new TimelineSource(module, source, channel, time, summary,
                kind != null && m.has(kind) ? kind : null));
    }

    private static boolean linksTo(ModuleMeta m, ModuleMeta customer) {
        return customer.relatedLists().containsKey(m.apiName())
                || m.fields().stream().anyMatch(f -> customer.apiName().equals(f.lookupModule()));
    }

    /**
     * How to fetch a customer's records of module m: its related list when the customer has one,
     * otherwise "lookup:<field>", a query on m's own lookup to the customer (activities use Who_Id,
     * which points at contacts only).
     */
    private static String relatedList(ModuleMeta customer, ModuleMeta m) {
        var list = customer.relatedLists().get(m.apiName());
        if (list != null) return list;
        var lookup = pick(m, f -> customer.apiName().equals(f.lookupModule()));
        if (lookup == null && m.has("Who_Id") && "Contacts".equals(customer.apiName())) lookup = "Who_Id";
        return lookup != null ? "lookup:" + lookup : m.apiName();
    }

    private static List<FieldMeta> moneyFields(ModuleMeta m) {
        // Charges and deductions (tax, discount, duty) are never the headline value of a holding, nor is a required minimum.
        return m.fields().stream().filter(f -> "currency".equals(f.dataType()))
                .filter(f -> !f.words().matches(".*\\b(discount|tax|duty|excise|vat|gst|adjustment|fee|commission|minimum|min)\\b.*")).toList();
    }

    /** The first field matching the template's words, in the template's order of preference. */
    private static Optional<FieldMeta> preferred(List<FieldMeta> fields, List<String> words) {
        return words.stream().flatMap(w -> fields.stream().filter(f -> f.words().matches(".*\\b(?:" + w + ")\\b.*"))).findFirst();
    }

    private static String refField(ModuleMeta m, String name, DomainTemplates.Concept concept) {
        var texts = m.fields().stream().filter(f -> isText(f) && !f.apiName().equals(name)).toList();
        return preferred(texts, concept == null ? List.of() : concept.ref())
                .or(() -> preferred(texts, List.of("number|no|num|ref|reference")))
                .map(FieldMeta::apiName).orElse(null);
    }

    private static Optional<FieldMeta> money(ModuleMeta m) {
        var all = moneyFields(m);
        // On an insurance record the premium is what the customer pays; the sum assured or insured is only the cover.
        var money = all.stream().noneMatch(f -> f.words().matches(".*\\bpremium\\b.*")) ? all : all.stream()
                .filter(f -> !f.words().matches(".*\\b(sum (assured|insured)|coverage|cover amount|insured( declared)? (value|amount)|idv)\\b.*"))
                .toList();
        // What the customer holds right now (outstanding, balance) beats what was agreed (sanctioned, limit).
        var held = money.stream().filter(f -> f.words().matches(".*\\b(outstanding|balance)\\b.*")).toList();
        // Among balances, the current or available one is what is held; an opening or closing one is history.
        return held.stream().filter(f -> f.words().matches(".*\\b(outstanding|current balance|available balance)\\b.*")).findFirst()
                .or(() -> held.stream().findFirst())
                .or(() -> money.stream().filter(f -> f.words().matches(".*\\bgrand total\\b.*")).findFirst())
                .or(() -> money.stream()
                        .filter(f -> f.words().matches(".*\\b(amount|balance|premium|sum|value|outstanding|price|total)\\b.*"))
                        .findFirst())
                .or(() -> money.stream().findFirst());
    }

    /** Zoho adds a Currency field to records only in multi-currency orgs; without it every amount is in one currency. */
    static String currencyField(ModuleMeta m) {
        return m != null && m.has("Currency") ? "Currency" : null;
    }

    /** The date a policy or renewal falls due; other concepts have none. */
    private static String renewalDate(ModuleMeta m, DomainTemplates.Concept concept) {
        if (concept == null || !("policies".equals(concept.id()) || "renewals".equals(concept.id()))) return null;
        var dates = m.fields().stream()
                .filter(f -> ("date".equals(f.dataType()) || "datetime".equals(f.dataType())) && !isSystem(f)).toList();
        // A renewals record may only call it "due date"; on a policy that would be a premium's due date.
        var words = "renewals".equals(concept.id()) ? List.of("renewal", "expiry", "expiration", "due")
                : List.of("renewal", "expiry", "expiration");
        return preferred(dates, words).map(FieldMeta::apiName).orElse(null);
    }

    private static String nameField(ModuleMeta m) {
        // Address parts such as Billing_..._Name are text fields ending in _Name, but never the record's name.
        Predicate<FieldMeta> notAddress = f -> !f.words().matches(".*\\b(billing|shipping|mailing|address|street|flat|house|building|city|state|zip|code|country)\\b.*");
        var subject = pick(m, f -> isText(f) && f.apiName().equals("Subject"));
        if (subject != null) return subject;
        var named = pick(m, f -> isText(f) && notAddress.test(f) && f.apiName().endsWith("_Name") && !f.apiName().equals("Account_Name"));
        return named != null ? named : pick(m, f -> isText(f) && f.apiName().equals("Name"));
    }

    private static String pick(ModuleMeta m, Predicate<FieldMeta> p) {
        return m.fields().stream().filter(p).map(FieldMeta::apiName).findFirst().orElse(null);
    }

    /** Zoho system fields such as Record_Status__s describe the record, not the business. */
    private static boolean isSystem(FieldMeta f) { return f.apiName().endsWith("__s"); }
    private static boolean isPicklist(FieldMeta f) { return "picklist".equals(f.dataType()); }
    private static boolean isText(FieldMeta f) { return "text".equals(f.dataType()); }
}
