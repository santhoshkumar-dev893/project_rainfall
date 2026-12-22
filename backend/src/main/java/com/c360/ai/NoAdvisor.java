package com.c360.ai;

/** The default: no AI. It sends nothing anywhere and the rules decide everything. */
public final class NoAdvisor implements LayoutAdvisor {
    @Override public String status() { return "off"; }

    @Override public Reply advise(String tenant, String prompt) {
        throw new AdvisorException(AdvisorException.Kind.DISABLED, "AI suggestions are off.", null);
    }
}
