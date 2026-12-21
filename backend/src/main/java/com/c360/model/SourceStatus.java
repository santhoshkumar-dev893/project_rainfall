package com.c360.model;

/** The outcome of one source, so the widget can tell "no data" from "could not read". Carries no values. */
public record SourceStatus(
        String id,          // module + "|" + relatedList, exactly as in the pack
        String panel,       // holdings | timeline | contacts
        String label,       // holding label, or the timeline channel
        SourceState state,
        int count,
        boolean truncated) {}
