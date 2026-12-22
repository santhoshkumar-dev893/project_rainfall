package com.c360.ai;

import java.util.List;

/**
 * What the advisor produced for a draft, as the setup editor sees it. state is off (no advisor), ok (the model
 * answered; accepted and rejected may both be empty), failed (the call or its reply was unusable) or skipped (not
 * called: daily cap, breaker, nothing to propose). A proposal is accepted here only when it passed the pack checks
 * of {@link com.c360.engine.ChartSpecValidator}; the statistics are checked again when a chart is drawn. note is a
 * short fixed sentence on why a call was skipped or failed, never text from the model.
 */
public record AiSuggestions(String state, String generatedAt, List<Accepted> accepted, List<Rejected> rejected, String note) {

    /** id is what an admin sends to accept it (ACCEPT_CHART_HINT). verdict is the validator's wording. */
    public record Accepted(String id, AiProposal proposal, String verdict) {}
    public record Rejected(AiProposal proposal, String reason) {}

    public AiSuggestions {
        accepted = accepted == null ? List.of() : List.copyOf(accepted);
        rejected = rejected == null ? List.of() : List.copyOf(rejected);
    }

    public static AiSuggestions off() { return new AiSuggestions("off", null, List.of(), List.of(), null); }

    public static AiSuggestions skipped(String at, String note) { return new AiSuggestions("skipped", at, List.of(), List.of(), note); }

    public static AiSuggestions failed(String at, String note) { return new AiSuggestions("failed", at, List.of(), List.of(), note); }
}
