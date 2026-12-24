package com.c360.web;

import com.c360.engine.Customer360Engine;
import com.c360.model.Customer360;
import com.c360.pack.ConfigOp;
import com.c360.pack.DomainPack;
import com.c360.security.ApiAccessException;
import com.c360.security.Caller;
import com.c360.setup.DraftView;
import com.c360.setup.SetupService;
import com.c360.setup.Validation;
import com.c360.zoho.CrmClients;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Tenant = the Zoho org ID. The org in the URL must be the org Zoho confirmed for the caller's token
 * (AuthInterceptor), and setup is for that org's CRM administrators only.
 */
@RestController
@RequestMapping("/api/v1/tenants/{tenant}")
public class Customer360Controller {
    private final Customer360Engine engine;
    private final SetupService setup;
    private final CrmClients crm;

    public Customer360Controller(Customer360Engine engine, SetupService setup, CrmClients crm) {
        this.engine = engine; this.setup = setup; this.crm = crm;
    }

    @GetMapping("/customers/{id}/360")
    public Customer360 customer(@PathVariable String tenant, @PathVariable String id,
                                @RequestAttribute(Caller.ATTRIBUTE) Caller caller) {
        ownOrg(tenant, caller);
        if (!id.matches("\\d{1,25}")) throw new IllegalArgumentException("Bad record id");
        return engine.build(tenant, id, crm.forCaller(caller), caller.userId());
    }

    @GetMapping("/ui-config")
    public Map<String, Object> uiConfig(@PathVariable String tenant, @RequestAttribute(Caller.ATTRIBUTE) Caller caller) {
        ownOrg(tenant, caller);
        var layout = engine.approvedPack(tenant).layout();
        var out = new LinkedHashMap<String, Object>(layout == null ? Map.<String, Object>of() : layout);
        out.remove(com.c360.pack.ChartHint.KEY);   // admin-side hints; the widget gets drawn charts, never the hints
        var version = setup.liveVersion(tenant);
        out.put("configVersion", version == null ? 0 : version);
        return out;
    }

    @PostMapping("/setup/scan")
    public DomainPack scan(@PathVariable String tenant, @RequestAttribute(Caller.ATTRIBUTE) Caller caller) {
        admin(tenant, caller);
        return setup.scan(tenant, crm.forCaller(caller), caller.userId());
    }

    @GetMapping("/setup/pack")
    public DomainPack pack(@PathVariable String tenant, @RequestAttribute(Caller.ATTRIBUTE) Caller caller) {
        admin(tenant, caller);
        return setup.current(tenant);
    }

    @PostMapping("/setup/approve")
    public DomainPack approve(@PathVariable String tenant, @RequestBody(required = false) DomainPack edited,
                              @RequestAttribute(Caller.ATTRIBUTE) Caller caller) {
        admin(tenant, caller);
        return setup.approve(tenant, edited, caller.userId());
    }

    /** The request bodies of the setup editor. */
    public record OverridesRequest(Long revision, List<ConfigOp> ops) {}
    public record PublishRequest(Long revision, String note) {}

    @GetMapping("/setup/draft")
    public DraftView draft(@PathVariable String tenant, @RequestAttribute(Caller.ATTRIBUTE) Caller caller) {
        admin(tenant, caller);
        return setup.draftView(tenant);
    }

    @RequestMapping(value = "/setup/draft/overrides", method = {RequestMethod.PATCH, RequestMethod.POST})
    public DraftView overrides(@PathVariable String tenant, @RequestBody OverridesRequest body,
                               @RequestAttribute(Caller.ATTRIBUTE) Caller caller) {
        admin(tenant, caller);
        return setup.overrides(tenant, body.revision(), body.ops(), caller.userId());
    }

    /** The request body of the draft preview. */
    public record PreviewRequest(String customerId) {}

    /**
     * Renders the unpublished draft for one customer, read with the admin's own token, so the admin can check
     * the mapping against real data before publishing. Nothing is stored or published.
     */
    @PostMapping("/setup/draft/preview")
    public Customer360 preview(@PathVariable String tenant, @RequestBody(required = false) PreviewRequest body,
                               @RequestAttribute(Caller.ATTRIBUTE) Caller caller) {
        admin(tenant, caller);
        var id = body == null ? null : body.customerId();
        if (id == null || !id.matches("\\d{1,25}")) throw new IllegalArgumentException("Bad record id");
        return engine.build(setup.effectiveDraft(tenant), id, crm.forCaller(caller), caller.userId());
    }

    @PostMapping("/setup/draft/validate")
    public Validation validate(@PathVariable String tenant, @RequestAttribute(Caller.ATTRIBUTE) Caller caller) {
        admin(tenant, caller);
        return setup.validate(tenant);
    }

    @PostMapping("/setup/draft/publish")
    public DraftView.PublishResult publish(@PathVariable String tenant, @RequestBody PublishRequest body,
                                           @RequestAttribute(Caller.ATTRIBUTE) Caller caller) {
        admin(tenant, caller);
        return setup.publish(tenant, body.revision(), body.note(), caller.userId());
    }

    @RequestMapping(value = "/setup/draft/discard", method = {RequestMethod.DELETE, RequestMethod.POST})
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void discard(@PathVariable String tenant, @RequestAttribute(Caller.ATTRIBUTE) Caller caller) {
        admin(tenant, caller);
        setup.discard(tenant, caller.userId());
    }

    @GetMapping("/setup/versions")
    public List<DraftView.VersionView> versions(@PathVariable String tenant, @RequestAttribute(Caller.ATTRIBUTE) Caller caller) {
        admin(tenant, caller);
        return setup.versions(tenant);
    }

    @PostMapping("/setup/versions/{version}/activate")
    public Map<String, Object> activate(@PathVariable String tenant, @PathVariable long version,
                                        @RequestAttribute(Caller.ATTRIBUTE) Caller caller) {
        admin(tenant, caller);
        return Map.of("version", setup.activate(tenant, version, caller.userId()));
    }

    @GetMapping("/setup/audit")
    public List<DraftView.AuditView> audit(@PathVariable String tenant, @RequestParam(defaultValue = "50") int limit,
                                           @RequestAttribute(Caller.ATTRIBUTE) Caller caller) {
        admin(tenant, caller);
        return setup.audit(tenant, Math.max(1, Math.min(limit, 500)));
    }

    /**
     * Setup refusals keep their extra problem properties (a 422 carries the validation list). Handled here
     * because the shared handler in ApiErrors only copies the status and message.
     */
    @ExceptionHandler(ApiAccessException.class)
    ProblemDetail refused(ApiAccessException e) {
        var problem = ProblemDetail.forStatusAndDetail(e.status(), e.getMessage());
        e.properties().forEach(problem::setProperty);
        return problem;
    }

    private static void ownOrg(String tenant, Caller caller) {
        // Both ids in the message: org ids are not secrets, and they show which side differs when the widget's
        // org id and the one Zoho returns for the caller's token disagree.
        if (!tenant.equals(caller.orgId())) {
            // The URL text is echoed only when it looks like an org id; anything else could be markup or very long.
            var sent = tenant.matches("[A-Za-z0-9_-]{1,32}") ? "org " + tenant : "an id that is not a valid org id";
            throw ApiAccessException.forbidden("This org is not yours. The widget sent " + sent
                    + ", but your Zoho sign-in belongs to org " + caller.orgId() + ".");
        }
    }

    private static void admin(String tenant, Caller caller) {
        ownOrg(tenant, caller);
        if (!caller.admin()) throw ApiAccessException.forbidden("Only a CRM administrator can change Customer 360 setup.");
    }
}
