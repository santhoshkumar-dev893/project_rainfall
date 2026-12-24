package com.c360.pack;

import java.util.Map;

/**
 * One typed override on top of the generated draft. op is one of DISABLE_SOURCE, ENABLE_SOURCE, SET_FIELD,
 * SET_LABEL, SET_CUSTOMER_FIELD, SET_CUSTOMER_MODULE, ADD_HOLDING, ADD_TIMELINE, ADD_MASK, REMOVE_MASK,
 * ACCEPT_CHART_HINT, REMOVE_CHART_HINT; which of the other fields it uses depends on the op. A source id is module + "|" + relatedList.
 * ACCEPT_CHART_HINT is sent with only a suggestionId; the server replaces it with the stored suggestion as hint
 * (a hint sent by a client is never trusted). REMOVE_CHART_HINT takes the same suggestionId and drops that hint
 * from the draft; the suggestion itself stays available.
 */
public record ConfigOp(String op, String sourceId, String role, String field, String label, String module,
                       String relatedList, String channel, Map<String, String> fields,
                       String suggestionId, ChartHint hint) {

    /** The shape before chart hints existed. */
    public ConfigOp(String op, String sourceId, String role, String field, String label, String module,
                    String relatedList, String channel, Map<String, String> fields) {
        this(op, sourceId, role, field, label, module, relatedList, channel, fields, null, null);
    }

    public static ConfigOp disableSource(String id) { return new ConfigOp("DISABLE_SOURCE", id, null, null, null, null, null, null, null); }
    public static ConfigOp enableSource(String id) { return new ConfigOp("ENABLE_SOURCE", id, null, null, null, null, null, null, null); }
    public static ConfigOp setField(String id, String role, String field) { return new ConfigOp("SET_FIELD", id, role, field, null, null, null, null, null); }
    public static ConfigOp setLabel(String id, String label) { return new ConfigOp("SET_LABEL", id, null, null, label, null, null, null, null); }
    public static ConfigOp setCustomerField(String role, String field) { return new ConfigOp("SET_CUSTOMER_FIELD", null, role, field, null, null, null, null, null); }
    public static ConfigOp setCustomerModule(String module) { return new ConfigOp("SET_CUSTOMER_MODULE", null, null, null, null, module, null, null, null); }
    public static ConfigOp addMask(String field) { return new ConfigOp("ADD_MASK", null, null, field, null, null, null, null, null); }
    public static ConfigOp removeMask(String field) { return new ConfigOp("REMOVE_MASK", null, null, field, null, null, null, null, null); }
    /** What an admin sends: the id of one accepted AI suggestion. */
    public static ConfigOp acceptChartHint(String suggestionId) {
        return new ConfigOp("ACCEPT_CHART_HINT", null, null, null, null, null, null, null, null, suggestionId, null);
    }
    /** What an admin sends to take an accepted AI chart back out of the draft. */
    public static ConfigOp removeChartHint(String suggestionId) {
        return new ConfigOp("REMOVE_CHART_HINT", null, null, null, null, null, null, null, null, suggestionId, null);
    }
    /** What the server stores: the suggestion resolved to a hint. */
    public static ConfigOp acceptChartHint(String suggestionId, ChartHint hint) {
        return new ConfigOp("ACCEPT_CHART_HINT", null, null, null, null, null, null, null, null, suggestionId, hint);
    }
    public static ConfigOp addHolding(String module, String relatedList, String label, Map<String, String> fields) {
        return new ConfigOp("ADD_HOLDING", null, null, null, label, module, relatedList, null, fields);
    }
    public static ConfigOp addTimeline(String module, String relatedList, String channel, Map<String, String> fields) {
        return new ConfigOp("ADD_TIMELINE", null, null, null, null, module, relatedList, channel, fields);
    }
}
