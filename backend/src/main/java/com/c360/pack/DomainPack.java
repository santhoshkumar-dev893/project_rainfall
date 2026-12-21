package com.c360.pack;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Everything the engine needs to build Customer 360 for one tenant, as data instead of code.
 * The auto-mapper proposes it; an admin approves or edits it; the engine follows it.
 */
public record DomainPack(
        String tenantId,
        String domain,                 // banking, insurance, healthcare, real_estate, education, generic
        double confidence,             // 0..1, how sure the auto-mapper is about the domain
        Status status,
        CustomerSource customer,
        List<HoldingSource> holdings,
        List<TimelineSource> timeline,
        Set<String> maskedFields,      // "Module.Field" values masked on the server
        Map<String, Object> layout,    // labels + panels for the widget
        List<String> evidence,         // why the auto-mapper decided what it did, shown to the admin
        List<ContactSource> contacts) { // the people under a company customer; empty when the customer is a person

    public DomainPack {
        contacts = contacts == null ? List.of() : contacts;
    }

    /** A pack without a related-contacts source. */
    public DomainPack(String tenantId, String domain, double confidence, Status status, CustomerSource customer,
                      List<HoldingSource> holdings, List<TimelineSource> timeline, Set<String> maskedFields,
                      Map<String, Object> layout, List<String> evidence) {
        this(tenantId, domain, confidence, status, customer, holdings, timeline, maskedFields, layout, evidence, List.of());
    }

    public enum Status { PROPOSED, APPROVED }

    public record CustomerSource(String module, Map<String, String> fields) {}   // canonical -> source field

    public record HoldingSource(String module, String relatedList, String label,
                                String nameField, String valueField, String statusField,
                                String typeField, String refField,
                                String concept,     // domain template concept id; null when the module is generic
                                Boolean startsOff,  // true when a generic module is proposed switched off; else null
                                String currencyField, // the record's currency; null when the org has one currency
                                String dateField) {   // renewal or expiry date; null when the source has none

        public HoldingSource(String module, String relatedList, String label, String nameField, String valueField,
                             String statusField, String typeField, String refField, String concept, Boolean startsOff) {
            this(module, relatedList, label, nameField, valueField, statusField, typeField, refField, concept, startsOff, null, null);
        }

        public HoldingSource withCurrencyField(String field) {
            return new HoldingSource(module, relatedList, label, nameField, valueField, statusField, typeField, refField,
                    concept, startsOff, field, dateField);
        }

        public HoldingSource(String module, String relatedList, String label, String nameField, String valueField,
                             String statusField, String typeField, String refField, String concept) {
            this(module, relatedList, label, nameField, valueField, statusField, typeField, refField, concept, null);
        }

        public HoldingSource(String module, String relatedList, String label, String nameField, String valueField,
                             String statusField, String typeField, String refField) {
            this(module, relatedList, label, nameField, valueField, statusField, typeField, refField, null);
        }
    }

    /** Where a company's people come from. */
    public record ContactSource(String module, String relatedList, String label,
                                String nameField, String emailField, String phoneField, String roleField) {}

    public record TimelineSource(String module, String relatedList, String channel,
                                 String timeField, String summaryField, String kindField) {}

    public DomainPack withStatus(Status s) {
        return new DomainPack(tenantId, domain, confidence, s, customer, holdings, timeline, maskedFields, layout, evidence, contacts);
    }
}
