package com.c360.ai;

import java.util.Map;

/**
 * Something that can suggest chart layouts from a prompt. It is advisory only: what it returns is untrusted text,
 * parsed strictly and judged by the same rules as everything else before an admin ever sees it.
 */
public interface LayoutAdvisor {
    /** The model's text and its usage counters (token counts), as the service reported them. */
    record Reply(String text, Map<String, Object> usage) {}

    /** "off" when nothing will ever be sent, "on" otherwise. */
    String status();

    /** One request, one answer. Throws {@link AdvisorException}; the message never holds secrets or the prompt. */
    Reply advise(String tenant, String prompt);
}
