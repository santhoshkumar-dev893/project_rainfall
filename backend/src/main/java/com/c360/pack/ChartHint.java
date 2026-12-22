package com.c360.pack;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A chart an admin accepted from an AI suggestion, kept in the pack's layout under {@code chartHints}. It is only a
 * hint: at view time the planner uses it when {@code ChartSpecValidator} agrees with the live statistics, and
 * otherwise the rules decide. It can only name a source and fields of the pack, never a masked one (publish checks).
 * measure is null for a record count.
 */
public record ChartHint(String id, String sourceId, String kind, List<String> fields, String measure, String reason) {
    public static final String KEY = "chartHints";
    /** The most hints one pack carries. */
    public static final int MAX = 4;
    private static final List<String> KINDS = List.of("donut", "bar", "column", "line", "table");

    public ChartHint {
        fields = fields == null ? List.of() : List.copyOf(fields);
    }

    /** The hints in a layout; entries that are not well formed are skipped, never an exception. */
    public static List<ChartHint> from(Map<String, Object> layout) {
        var out = new ArrayList<ChartHint>();
        if (layout == null || !(layout.get(KEY) instanceof List<?> list)) return out;
        for (var item : list) {
            if (out.size() >= MAX) break;
            if (!(item instanceof Map<?, ?> m)) continue;
            var h = new ChartHint(str(m.get("id")), str(m.get("sourceId")), str(m.get("kind")), strings(m.get("fields")),
                    str(m.get("measure")), str(m.get("reason")));
            if (h.wellFormed() && out.stream().noneMatch(x -> x.id().equals(h.id()))) out.add(h);
        }
        return out;
    }

    /**
     * id (12 lower-case hex characters, as the server makes them), source, a known kind and at least one field; the
     * reason is at most 200 printable characters without angle brackets (it is shown to admins).
     */
    public boolean wellFormed() {
        return id != null && id.matches("[0-9a-f]{12}") && reasonOk() && sourceId != null && !sourceId.isBlank() && kind != null && KINDS.contains(kind)
                && !fields.isEmpty() && fields.stream().noneMatch(f -> f == null || f.isBlank());
    }

    private boolean reasonOk() {
        return reason == null || (reason.length() <= 200 && reason.indexOf('<') < 0 && reason.indexOf('>') < 0
                && reason.codePoints().noneMatch(Character::isISOControl));
    }

    /** The JSON-friendly form stored in the layout map. */
    public Map<String, Object> toMap() {
        var m = new LinkedHashMap<String, Object>();
        m.put("id", id); m.put("sourceId", sourceId); m.put("kind", kind); m.put("fields", fields);
        m.put("measure", measure); m.put("reason", reason);
        return m;
    }

    private static String str(Object o) { return o instanceof String s ? s : null; }

    private static List<String> strings(Object o) {
        var out = new ArrayList<String>();
        if (o instanceof List<?> l) for (var x : l) out.add(x instanceof String s ? s : null);
        return out;
    }
}
