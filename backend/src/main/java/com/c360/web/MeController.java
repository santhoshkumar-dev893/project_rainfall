package com.c360.web;

import com.c360.security.Caller;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RestController;

/**
 * Tells the widget which org the caller belongs to, as Zoho reports it for the caller's own token.
 * Observed on the live CRM, not verified in this repo: ZOHO.CRM.CONFIG.getOrgInfo() inside a widget gave an id the
 * engine refused as another org's. The widget asks here instead and uses the answer as its tenant. It can only ever learn its own org.
 */
@RestController
public class MeController {
    @GetMapping("/api/v1/me")
    public Map<String, Object> me(@RequestAttribute(Caller.ATTRIBUTE) Caller caller) {
        return Map.of("orgId", caller.orgId());
    }
}
