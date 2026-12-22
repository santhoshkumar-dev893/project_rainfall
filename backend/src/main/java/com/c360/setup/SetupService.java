package com.c360.setup;

import com.c360.ai.AiLayoutService;
import com.c360.ai.AiSuggestions;
import com.c360.config.C360Properties;
import com.c360.engine.ChartSpecValidator;
import com.c360.engine.SetupRequiredException;
import com.c360.pack.ChartHint;
import com.c360.pack.AuditEntry;
import com.c360.pack.ConfigHead;
import com.c360.pack.ConfigOp;
import com.c360.pack.ConfigStore;
import com.c360.pack.ConfigVersion;
import com.c360.pack.DomainPack;
import com.c360.pack.DraftState;
import com.c360.pack.PackStore;
import com.c360.pack.StaleRevisionException;
import com.c360.security.ApiAccessException;
import com.c360.setup.DraftView.AuditView;
import com.c360.setup.DraftView.Candidate;
import com.c360.setup.DraftView.FieldView;
import com.c360.setup.DraftView.ModuleView;
import com.c360.setup.DraftView.PublishResult;
import com.c360.setup.DraftView.RelatedListView;
import com.c360.setup.DraftView.SchemaView;
import com.c360.setup.DraftView.SourceView;
import com.c360.setup.DraftView.VersionView;
import com.c360.zoho.CrmClient;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

@Service
public class SetupService {
    private static final Logger log = LoggerFactory.getLogger(SetupService.class);
    private static final String SYSTEM = "system";

    private final SchemaScanner scanner;
    private final AutoMapper mapper;
    private final PackStore packs;
    private final ConfigStore config;
    private final ConfigValidator validator = new ConfigValidator();
    private final int cooldownSeconds;
    private final Map<String, Instant> lastScan = new ConcurrentHashMap<>();
    private final AiLayoutService ai;
    /** The latest AI suggestions per org, from its last scan (in memory, like the packs; storage is a later step). */
    private final Map<String, AiSuggestions> suggestions = new ConcurrentHashMap<>();

    /** Without AI: every draft says its suggestions are off and the rules decide. */
    public SetupService(SchemaScanner scanner, AutoMapper mapper, PackStore packs, C360Properties props) {
        this(scanner, mapper, packs, props, AiLayoutService.off());
    }

    @Autowired
    public SetupService(SchemaScanner scanner, AutoMapper mapper, PackStore packs, C360Properties props, AiLayoutService ai) {
        this.scanner = scanner; this.mapper = mapper; this.packs = packs; this.config = packs.config();
        this.cooldownSeconds = props.scanCooldownSeconds();
        this.ai = ai;
    }

    public DomainPack scan(String tenant, CrmClient crm) { return scan(tenant, crm, SYSTEM); }

    /**
     * Scan the org with the admin's own token and store the result as the draft, with a snapshot of the schema.
     * One scan per org per cooldown, because each scan makes many Zoho metadata calls. The live version stays
     * live until a draft is published. Overrides made on an earlier draft are kept.
     */
    public DomainPack scan(String tenant, CrmClient crm, String actor) {
        var now = Instant.now();
        var prev = lastScan.get(tenant);
        if (prev != null && prev.plusSeconds(cooldownSeconds).isAfter(now)) {
            throw ApiAccessException.tooMany("A scan just ran for this org. Try again in a minute.");
        }
        lastScan.put(tenant, now);
        var schema = scanner.scan(crm);
        var proposal = mapper.propose(tenant, schema);
        var draft = config.saveGenerated(tenant, proposal, schema);
        audit(tenant, actor, "SCAN", "modules=" + schema.modules().size() + " draftRevision=" + draft.revision());
        log.info("setup.scan tenant={} actor={} draftRevision={}", tenant, actor, draft.revision());
        // Advisory only and last: the draft is already stored, and a failure here changes nothing that was stored.
        suggestions.put(tenant, suggest(tenant, schema, draft));
        return proposal;
    }

    /** One AI pass over the new draft. Never throws, and never waits longer than the advisor's timeout. */
    private AiSuggestions suggest(String tenant, OrgSchema schema, DraftState draft) {
        try {
            return ai.suggest(tenant, schema, compose(draft).pack());
        } catch (RuntimeException e) {
            log.warn("setup.ai tenant={} failed kind={}", tenant, e.getClass().getSimpleName());
            return AiSuggestions.failed(Instant.now().toString(), "The suggestion step failed.");
        }
    }

    private AiSuggestions suggestionsOf(String tenant) {
        var s = suggestions.get(tenant);
        if (s != null) return s;
        return "off".equals(ai.status()) ? AiSuggestions.off()
                : AiSuggestions.skipped(null, "No suggestions for this draft yet. Scan again to get some.");
    }

    /**
     * ACCEPT_CHART_HINT arrives with a suggestion id only. The hint stored is the server's own accepted suggestion,
     * checked again against today's draft, so a client can never supply the field names of a hint.
     */
    private ConfigOp resolve(String tenant, DraftState d, ConfigOp op) {
        if (!"ACCEPT_CHART_HINT".equals(op.op())) return op;
        var id = op.suggestionId();
        if (id == null || id.isBlank()) throw new IllegalArgumentException("suggestionId is required");
        var found = suggestionsOf(tenant).accepted().stream().filter(a -> a.id().equals(id)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown suggestion. Scan again to get fresh ones."));
        var p = found.proposal();
        var problem = ChartSpecValidator.checkAgainstPack(p.toSpec(), ChartSpecValidator.Allowed.fromPack(compose(d).pack()));
        if (problem != null) throw new IllegalArgumentException("That suggestion no longer fits the draft: " + problem + ".");
        return ConfigOp.acceptChartHint(id, new ChartHint(id, p.sourceId(), p.kind(), p.fields(), p.measure(), p.reason()));
    }

    /** The draft as it would go live (generated + overrides) if there is one, otherwise the live pack. */
    public DomainPack current(String tenant) {
        return config.findDraft(tenant).map(d -> compose(d).pack())
                .or(() -> packs.findProposal(tenant)).or(() -> packs.find(tenant))
                .orElseThrow(() -> new SetupRequiredException(tenant));
    }

    /** The effective draft: what the scan generated plus the admin's overrides, never masking less than the live version. */
    public DomainPack effectiveDraft(String tenant) { return compose(draft(tenant)).pack(); }

    public Long liveVersion(String tenant) { return config.head(tenant).map(ConfigHead::activeVersion).orElse(null); }

    public DraftView draftView(String tenant) { return view(draft(tenant)); }

    public Validation validate(String tenant) {
        var d = draft(tenant);
        return validation(d, compose(d));
    }

    /** Appends overrides to the draft. A stale revision is a 409; an op that cannot apply is a 400. */
    public DraftView overrides(String tenant, Long revision, List<ConfigOp> ops, String actor) {
        if (revision == null) throw new IllegalArgumentException("revision is required");
        if (ops == null || ops.isEmpty()) throw new IllegalArgumentException("ops is required");
        var d = draft(tenant);
        if (d.revision() != revision) throw stale();
        var all = new ArrayList<>(d.ops());
        ops.forEach(op -> all.add(resolve(tenant, d, op)));
        DraftComposer.compose(d.generated(), d.schema(), all, d.ops().size());   // 400 before anything is stored
        DraftState saved;
        try {
            saved = config.replaceOps(tenant, revision, all);
        } catch (StaleRevisionException e) {
            throw stale();
        }
        audit(tenant, actor, "OVERRIDE", "ops=" + ops.size() + " draftRevision=" + saved.revision());
        log.info("setup.overrides tenant={} actor={} ops={} draftRevision={}", tenant, actor, ops.size(), saved.revision());
        return view(saved);
    }

    /** Validates then publishes the draft at the given revision as a new active version. */
    public PublishResult publish(String tenant, Long revision, String note, String actor) {
        if (revision == null) throw new IllegalArgumentException("revision is required");
        var d = draft(tenant);
        if (d.revision() != revision) throw stale();
        var headRevision = headRevision(tenant);   // before any live mask is read, so a publish in between is a 409
        var eff = compose(d);
        var result = validation(d, eff);
        if (!result.ok()) throw invalid(result, "The draft is not valid, so it was not published.");
        var version = publishPack(tenant, headRevision, eff.pack(), d.schema(), note, actor, d.revision());
        try {
            config.replaceOps(tenant, d.revision(), d.ops());   // moves the revision; HEAD already refuses this one a second time
        } catch (StaleRevisionException e) {
            log.info("setup.publish tenant={} draft changed while publishing", tenant);
        }
        return new PublishResult(version.version(), version.publishedAt().toString(), version.publishedBy());
    }

    /** Throws the pending draft away. The live version is untouched. */
    public void discard(String tenant, String actor) {
        config.discardDraft(tenant);
        audit(tenant, actor, "DISCARD", "draft discarded");
        log.info("setup.discard tenant={} actor={}", tenant, actor);
    }

    public List<VersionView> versions(String tenant) {
        var head = config.head(tenant).orElse(ConfigHead.empty());
        var out = new ArrayList<VersionView>();
        for (var n : head.published()) {
            config.version(tenant, n).ifPresent(v -> out.add(new VersionView(v.version(), v.publishedAt().toString(),
                    v.publishedBy(), v.note(), v.pack().domain(), head.activeVersion() != null && head.activeVersion() == v.version())));
        }
        out.sort(Comparator.comparingLong(VersionView::version).reversed());
        return out;
    }

    /**
     * Makes a published version the live one (rollback). It must still pass validation against the latest scan
     * and must not loosen the masks of the version that is live now.
     */
    public long activate(String tenant, long number, String actor) {
        var head = config.head(tenant).orElse(ConfigHead.empty());
        var target = head.published().contains(number) ? config.version(tenant, number).orElse(null) : null;
        if (target == null) throw ApiAccessException.notFound("No such version: " + number);
        if (head.activeVersion() != null && head.activeVersion() == number) return number;
        var schema = config.latestSnapshot(tenant).orElse(target.schema());
        var floor = new TreeSet<String>(DraftComposer.typedFloor(schema, modulesOf(target.pack())));
        var live = new TreeSet<String>();
        if (head.activeVersion() != null) {
            config.version(tenant, head.activeVersion()).ifPresent(a -> live.addAll(a.pack().maskedFields()));
        }
        floor.addAll(live);
        var checked = validator.validate(target.pack(), schema, floor);
        // The validator skips floor fields the latest scan no longer has, but a live mask must survive regardless.
        var errors = new ArrayList<>(checked.errors());
        live.stream().filter(f -> !target.pack().maskedFields().contains(f))
                .map(f -> new Validation.Issue("maskedFields[" + f + "]", f + " must stay masked."))
                .filter(i -> !errors.contains(i)).forEach(errors::add);
        var result = new Validation(errors.isEmpty(), List.copyOf(errors), checked.warnings());
        if (!result.ok()) throw invalid(result, "Version " + number + " cannot go live: it fails today's checks or would loosen the masks.");
        var next = new ConfigHead(head.revision() + 1, head.nextVersion(), number, head.published(), head.sourceDraftRevision());
        if (!config.casHead(tenant, head.revision(), next)) throw stale();
        audit(tenant, actor, "ACTIVATE", "version=" + number);
        log.info("setup.activate tenant={} actor={} version={}", tenant, actor, number);
        return number;
    }

    public List<AuditView> audit(String tenant, int limit) {
        return config.audit(tenant, limit).stream()
                .map(a -> new AuditView(a.at().toString(), a.actor(), a.action(), a.detail())).toList();
    }

    public DomainPack approve(String tenant, DomainPack edited) { return approve(tenant, edited, SYSTEM); }

    /**
     * Legacy approve: validate, then publish the draft (optionally with the admin's edits) as a new version.
     * An edit can add masking but never remove what the scan decided to mask, and it must be for this org.
     */
    public DomainPack approve(String tenant, DomainPack edited, String actor) {
        var headRevision = headRevision(tenant);   // before any live mask is read, as in publish
        var draft = config.findDraft(tenant);
        DomainPack proposal;
        OrgSchema schema;
        java.util.Set<String> floor;
        if (draft.isPresent()) {
            var eff = compose(draft.get());
            proposal = eff.pack(); schema = draft.get().schema(); floor = eff.floor();
        } else {
            proposal = packs.findProposal(tenant).or(() -> packs.find(tenant)).orElseThrow(() -> new SetupRequiredException(tenant));
            schema = config.latestSnapshot(tenant).orElse(null);
            floor = proposal.maskedFields();
        }
        var base = edited != null ? edited : proposal;
        if (!tenant.equals(base.tenantId())) throw new IllegalArgumentException("Pack belongs to another tenant.");
        floor = withLiveMasks(tenant, floor);   // published masks can only tighten, as in publish and activate
        var masked = new TreeSet<String>(floor);
        masked.addAll(proposal.maskedFields());
        if (base.maskedFields() != null) masked.addAll(base.maskedFields());
        // A client body may leave lists, layout, domain or evidence out; the engine and ui-config need them present.
        var holdings = base.holdings() == null ? List.<DomainPack.HoldingSource>of() : base.holdings();
        // The currency field follows from the module, so an edited body cannot leave it out and get currencies added up.
        if (schema != null) {
            var known = schema;
            holdings = holdings.stream().map(h -> h.withCurrencyField(AutoMapper.currencyField(known.module(h.module())))).toList();
        }
        var timeline = base.timeline() == null ? List.<DomainPack.TimelineSource>of() : base.timeline();
        var domain = base.domain() != null ? base.domain() : proposal.domain();
        var contacts = base.contacts();
        var layout = carryHints(base.layout() != null ? base.layout() : Layouts.forDomain(domain, holdings,
                base.customer() == null ? null : base.customer().module(), contacts), proposal.layout());
        // An edit can change the customer module or add contacts, so floor the modules it ends up reading.
        floor.addAll(DraftComposer.typedFloor(schema, modulesOf(base)));
        masked.addAll(floor);
        var evidence = base.evidence() == null ? List.<String>of() : base.evidence();
        var approved = new DomainPack(base.tenantId(), domain, base.confidence(), DomainPack.Status.APPROVED,
                base.customer(), holdings, timeline, masked, layout, evidence, contacts);
        var result = validator.validate(approved, schema, floor);
        if (!result.ok()) throw invalid(result, "The pack is not valid, so it was not approved.");
        publishPack(tenant, headRevision, approved, schema, "approved", actor, null);
        return approved;
    }

    // ---- internals

    /**
     * Chart hints reach a published pack only through ACCEPT_CHART_HINT, which the server resolves itself. A layout
     * sent by a client therefore loses its chartHints, and the hints of the composed draft (proposal) are put back.
     */
    private static Map<String, Object> carryHints(Map<String, Object> layout, Map<String, Object> composed) {
        var out = new java.util.LinkedHashMap<String, Object>(layout);
        out.remove(ChartHint.KEY);
        var hints = ChartHint.from(composed);
        if (!hints.isEmpty()) out.put(ChartHint.KEY, hints.stream().map(ChartHint::toMap).toList());
        return out;
    }

    private long headRevision(String tenant) { return config.head(tenant).map(ConfigHead::revision).orElse(0L); }

    /**
     * expectedRevision is the HEAD revision the pack was checked against.
     * sourceDraftRevision is the draft this publishes (null for a legacy approve without one); HEAD refuses it twice.
     */
    private ConfigVersion publishPack(String tenant, long expectedRevision, DomainPack pack, OrgSchema schema, String note, String actor, Long sourceDraftRevision) {
        var live = new DomainPack(pack.tenantId(), pack.domain(), pack.confidence(), DomainPack.Status.APPROVED, pack.customer(),
                pack.holdings(), pack.timeline(), pack.maskedFields(), pack.layout(), pack.evidence(), pack.contacts());
        ConfigVersion version;
        try {
            version = config.publish(tenant, expectedRevision, new ConfigStore.Publication(Instant.now(), actor, note, live, schema, sourceDraftRevision));
        } catch (StaleRevisionException e) {
            throw stale();
        }
        audit(tenant, actor, "PUBLISH", "version=" + version.version() + (note == null || note.isBlank() ? "" : " note=" + cut(note)));
        log.info("setup.publish tenant={} actor={} version={}", tenant, actor, version.version());
        return version;
    }

    private DraftState draft(String tenant) {
        return config.findDraft(tenant).orElseThrow(() -> new SetupRequiredException(tenant));
    }

    private DraftComposer.Effective compose(DraftState d) {
        return DraftComposer.compose(d.generated(), d.schema(), d.ops(), d.ops().size(),
                withLiveMasks(d.generated().tenantId(), java.util.Set.of()));
    }

    private Validation validation(DraftState d, DraftComposer.Effective eff) {
        // eff.floor() already holds the live masks, read once by compose(), so one check sees one snapshot.
        var v = validator.validate(eff.pack(), d.schema(), eff.floor());
        var warnings = new ArrayList<>(eff.warnings());
        warnings.addAll(v.warnings());
        var errors = new ArrayList<>(eff.errors());
        v.errors().stream().filter(e -> !errors.contains(e)).forEach(errors::add);
        return new Validation(errors.isEmpty(), List.copyOf(errors), List.copyOf(warnings));
    }

    /** The floor plus the masks of the live version: published masks can only tighten, as in activate. */
    private java.util.Set<String> withLiveMasks(String tenant, java.util.Set<String> floor) {
        var out = new TreeSet<>(floor);
        config.head(tenant).map(ConfigHead::activeVersion).flatMap(v -> config.version(tenant, v))
                .ifPresent(a -> out.addAll(a.pack().maskedFields()));
        return out;
    }

    private DraftView view(DraftState d) {
        var eff = compose(d);
        var pack = eff.pack();
        return new DraftView(d.revision(), pack.domain(), pack.confidence(), pack, d.ops(), schemaView(d.schema(), pack),
                validation(d, eff),
                eff.sources().stream().map(s -> new SourceView(s.id(), s.kind(), s.module(), s.label(), s.enabled(),
                        DomainTemplates.label(s.concept()))).toList(),
                List.copyOf(eff.floor()), liveVersion(pack.tenantId()), suggestionsOf(pack.tenantId()));
    }

    private static SchemaView schemaView(OrgSchema schema, DomainPack pack) {
        if (schema == null) return new SchemaView(List.of(), List.of(), List.of());
        var modules = schema.modules().stream().sorted(Comparator.comparing(OrgSchema.ModuleMeta::apiName))
                .map(m -> new ModuleView(m.apiName(), m.label(), m.fields().stream()
                        .map(f -> new FieldView(f.apiName(), f.label(), f.dataType() == null ? "text" : f.dataType().toLowerCase(), f.lookupModule()))
                        .toList())).toList();
        var customer = pack.customer() == null ? null : schema.module(pack.customer().module());
        var lists = customer == null ? List.<RelatedListView>of() : customer.relatedLists().entrySet().stream()
                .map(e -> new RelatedListView(e.getValue(), e.getKey())).sorted(Comparator.comparing(RelatedListView::api)).toList();
        var candidates = schema.modules().stream()
                .filter(m -> m.fields().stream().anyMatch(f -> "text".equalsIgnoreCase(f.dataType()) && f.words().matches(".*\\bname\\b.*")))
                .sorted(Comparator.comparing(OrgSchema.ModuleMeta::apiName))
                .map(m -> new Candidate(m.apiName(), m.label())).toList();
        return new SchemaView(modules, lists, candidates);
    }

    private static List<String> modulesOf(DomainPack pack) {
        var out = new ArrayList<String>();
        if (pack.customer() != null && pack.customer().module() != null) out.add(pack.customer().module());
        if (pack.holdings() != null) pack.holdings().forEach(h -> out.add(h.module()));
        pack.contacts().forEach(c -> out.add(c.module()));
        return out;
    }

    private void audit(String tenant, String actor, String action, String detail) {
        config.appendAudit(tenant, new AuditEntry(Instant.now(), actor, action, detail));
    }

    private static ApiAccessException stale() {
        return ApiAccessException.conflict("The configuration changed since you loaded it. Reload and try again.");
    }

    private static ApiAccessException invalid(Validation v, String message) {
        return ApiAccessException.unprocessable(message).withProperty("validation", v);
    }

    private static String cut(String s) { return s.length() > 120 ? s.substring(0, 120) : s; }
}
