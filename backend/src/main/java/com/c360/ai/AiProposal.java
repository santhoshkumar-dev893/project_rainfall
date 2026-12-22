package com.c360.ai;

import com.c360.engine.ChartSpecValidator;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

/**
 * One chart the model proposed: a source, a kind, the fields it reads, an optional measure and a short reason.
 * measure is null for a record count. Only {@link AiProposalParser} makes these, so every string is already
 * length-limited and printable.
 */
public record AiProposal(String sourceId, String kind, List<String> fields, String measure, String reason) {

    /** A stable short id (the same proposal always has the same one), used to accept a suggestion later. */
    public String id() {
        var canonical = String.join("\n", sourceId, kind, String.join("\u001f", fields), measure == null ? "" : measure);
        try {
            var digest = MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, 12);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);   // SHA-256 is required of every JDK
        }
    }

    /** The form the phase 3 validator judges. One series; the category count comes from the statistics, not from here. */
    public ChartSpecValidator.Proposal toSpec() {
        return new ChartSpecValidator.Proposal(kind, sourceId, fields, measure, 1, 0);
    }
}
