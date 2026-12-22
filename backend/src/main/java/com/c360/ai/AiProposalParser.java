package com.c360.ai;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Reads the model's text as untrusted input. Strict JSON, at most one leading and one trailing code fence removed,
 * and only the exact schema survives: a list of {sourceId, kind, fields[], measure|null, reason}. Anything that
 * does not match is dropped, unknown keys are ignored and never carried, and caps limit the proposals, every string
 * and the reply as a whole. Garbage in gives an empty list, never an exception.
 */
public final class AiProposalParser {
    private AiProposalParser() {}

    private static final Logger log = LoggerFactory.getLogger(AiProposalParser.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    public static final Set<String> KINDS = Set.of("donut", "bar", "column", "line", "table");
    public static final int MAX_REPLY_CHARS = 20_000;
    public static final int MAX_PROPOSALS = 8;
    public static final int MAX_FIELDS = 4;
    public static final int MAX_SOURCE_ID = 200;
    public static final int MAX_NAME = AiText.NAME_MAX;
    public static final int MAX_REASON = 200;

    /** wellFormed is false when the text was not usable JSON at all (as opposed to valid JSON with nothing in it). */
    public record Parsed(List<AiProposal> proposals, boolean wellFormed, int dropped) {}

    public static List<AiProposal> parse(String text) { return parseDetailed(text).proposals(); }

    public static Parsed parseDetailed(String text) {
        var bad = new Parsed(List.of(), false, 0);
        if (text == null || text.isBlank() || text.length() > MAX_REPLY_CHARS) return bad;
        JsonNode root;
        try {
            root = JSON.readTree(stripFence(text.strip()));
        } catch (RuntimeException e) {
            return bad;
        }
        var list = root.isArray() ? root : root.isObject() && root.path("proposals").isArray() ? root.path("proposals") : null;
        if (list == null) return bad;
        var out = new LinkedHashMap<String, AiProposal>();
        int dropped = 0;
        for (var item : list) {
            var p = one(item);
            if (p == null || (out.size() >= MAX_PROPOSALS && !out.containsKey(p.id()))) { dropped++; continue; }
            out.putIfAbsent(p.id(), p);
        }
        if (dropped > 0) log.info("ai.parse dropped={} kept={}", dropped, out.size());
        return new Parsed(List.copyOf(out.values()), true, dropped);
    }

    /** Removes one leading fence line and one trailing fence; a second fence is left in, so the text then fails to parse. */
    private static String stripFence(String s) {
        if (!s.startsWith("```")) return s;
        int nl = s.indexOf('\n');
        var body = nl < 0 ? "" : s.substring(nl + 1);
        var trimmed = body.stripTrailing();
        return trimmed.endsWith("```") ? trimmed.substring(0, trimmed.length() - 3) : body;
    }

    private static AiProposal one(JsonNode n) {
        if (!n.isObject()) return null;
        var kind = text(n.path("kind"));
        if (kind == null || !KINDS.contains(kind)) return null;
        var sourceId = text(n.path("sourceId"));
        if (sourceId == null || sourceId.isBlank() || sourceId.length() > MAX_SOURCE_ID || !AiText.printable(sourceId)) return null;
        var fieldsNode = n.path("fields");
        if (!fieldsNode.isArray() || fieldsNode.isEmpty() || fieldsNode.size() > MAX_FIELDS) return null;
        var fields = new ArrayList<String>();
        for (var f : fieldsNode) {
            var name = text(f);
            if (name == null || name.isBlank() || name.length() > MAX_NAME || !AiText.printable(name)) return null;
            fields.add(name);
        }
        String measure = null;
        var m = n.path("measure");
        if (!m.isMissingNode() && !m.isNull()) {
            measure = text(m);
            if (measure == null || measure.isBlank() || measure.length() > MAX_NAME || !AiText.printable(measure)) return null;
        }
        var reasonNode = n.path("reason");
        // The reason is shown to an admin; angle brackets are removed so it can never be read as markup.
        var reason = reasonNode.isString() ? AiText.limit(reasonNode.asString(), MAX_REASON).replace("<", "").replace(">", "") : "";
        return new AiProposal(sourceId, kind, List.copyOf(fields), measure, reason);
    }

    private static String text(JsonNode n) { return n.isString() ? n.asString() : null; }
}
