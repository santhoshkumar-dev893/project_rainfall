package com.c360.setup;

import com.c360.ai.AiSuggestions;
import com.c360.pack.ConfigOp;
import com.c360.pack.DomainPack;
import java.util.List;

/** The setup editor's view of a draft: the effective pack, the overrides, the schema to pick from and the checks. */
public record DraftView(long revision, String domain, double confidence, DomainPack pack, List<ConfigOp> overrides,
                        SchemaView schema, Validation validation, List<SourceView> sources, List<String> maskFloor,
                        Long liveVersion, AiSuggestions aiSuggestions) {

    /** The view before AI suggestions existed; they read as off. */
    public DraftView(long revision, String domain, double confidence, DomainPack pack, List<ConfigOp> overrides,
                     SchemaView schema, Validation validation, List<SourceView> sources, List<String> maskFloor, Long liveVersion) {
        this(revision, domain, confidence, pack, overrides, schema, validation, sources, maskFloor, liveVersion, AiSuggestions.off());
    }

    public record SchemaView(List<ModuleView> modules, List<RelatedListView> customerRelatedLists,
                             List<Candidate> customerCandidates) {}
    public record ModuleView(String api, String label, List<FieldView> fields) {}
    public record FieldView(String api, String label, String type, String lookupTo) {}
    public record RelatedListView(String api, String module) {}
    public record Candidate(String api, String label) {}
    /** concept is the domain template's name for a holding (Loans, Policies, ...); null when it is generic. */
    public record SourceView(String id, String kind, String module, String label, boolean enabled, String concept) {}
    public record PublishResult(long version, String publishedAt, String publishedBy) {}
    public record VersionView(long version, String publishedAt, String publishedBy, String note, String domain, boolean active) {}
    public record AuditView(String at, String actor, String action, String detail) {}
}
