package com.c360.durable;

import com.c360.pack.AuditEntry;
import com.c360.pack.ConfigHead;
import com.c360.pack.ConfigOp;
import com.c360.pack.ConfigStore;
import com.c360.pack.ConfigVersion;
import com.c360.pack.DomainPack;
import com.c360.pack.DraftState;
import com.c360.pack.StaleRevisionException;
import com.c360.setup.OrgSchema;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.cfg.DateTimeFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@link ConfigStore} on a {@link DurableTable}, so what an admin set up survives a restart. One partition per org
 * (pk is the org id); sk says what the item is: draft, snapshot, head, ver:N, audit:time-uuid. Documents are JSON.
 *
 * A write that loses a race re-reads and decides again, so two writers never overwrite each other: versions are
 * create-only, HEAD moves on its revision, and a draft changes only from the revision its editor read. Unlike the
 * in-memory store this one has no cap on the number of orgs. It does no sign-in check itself: the caller must
 * already have been verified as the org's own (the web layer does that), and the store only refuses an org id that
 * is not a plain id.
 */
public class DurableConfigStore implements ConfigStore {
    private static final String DRAFT = "draft", HEAD = "head", VERSION = "ver:", AUDIT = "audit:";
    private static final int RETRIES = 8;

    private static final JsonMapper JSON = JsonMapper.builder()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)   // a rollback must still read newer documents
            .disable(DateTimeFeature.WRITE_DATES_AS_TIMESTAMPS)
            .build();

    /**
     * The draft item: the draft (null after a discard) and the highest revision it ever had, so one is never reused.
     * The latest scan's schema lives in the draft; after a discard it is kept in lastSchema. Both move in the same
     * compare-and-set as the draft, so the snapshot can never disagree with the draft.
     */
    record DraftDoc(long lastRevision, DraftState state, OrgSchema lastSchema) {}

    /** An org id is letters, digits, dash and underscore, 1 to 64 long: it is the partition key and must never carry key syntax. */
    private static final java.util.regex.Pattern TENANT = java.util.regex.Pattern.compile("[A-Za-z0-9_-]{1,64}");

    private final DurableTable table;

    /** Every call to the table goes through a check of the org id, so no method can be reached with an odd one. */
    public DurableConfigStore(DurableTable table) {
        this.table = new DurableTable() {
            @Override public Optional<Item> get(String pk, String sk) { return table.get(tenant(pk), sk); }
            @Override public boolean putIfRev(String pk, String sk, long expectedRev, String json) {
                return table.putIfRev(tenant(pk), sk, expectedRev, json);
            }
            @Override public List<Item> queryDesc(String pk, String skPrefix, int limit) {
                return table.queryDesc(tenant(pk), skPrefix, limit);
            }
        };
    }

    private static String tenant(String id) {
        if (id == null || !TENANT.matcher(id).matches()) throw new IllegalArgumentException("Not a valid org id.");
        return id;
    }

    // ---- draft
    @Override public Optional<DraftState> findDraft(String tenant) {
        return table.get(tenant, DRAFT).map(i -> read(i, DraftDoc.class).state());
    }

    @Override public DraftState saveGenerated(String tenant, DomainPack generated, OrgSchema schema) {
        for (int attempt = 0; attempt < RETRIES; attempt++) {
            var item = table.get(tenant, DRAFT);
            var doc = item.map(i -> read(i, DraftDoc.class)).orElse(new DraftDoc(0, null, null));
            var cur = doc.state();
            long rev = Math.max(doc.lastRevision(), cur == null ? 0 : cur.revision()) + 1;
            var next = new DraftState(rev, generated, cur == null ? List.of() : cur.ops(), schema);
            if (table.putIfRev(tenant, DRAFT, item.map(DurableTable.Item::rev).orElse(0L), write(new DraftDoc(rev, next, null)))) return next;
        }
        throw new StaleRevisionException("The draft is being changed by someone else. Try again.");
    }

    @Override public DraftState replaceOps(String tenant, long expectedRevision, List<ConfigOp> ops) {
        for (int attempt = 0; attempt < RETRIES; attempt++) {
            var item = table.get(tenant, DRAFT);
            var doc = item.map(i -> read(i, DraftDoc.class)).orElse(null);
            var cur = doc == null ? null : doc.state();
            if (cur == null || cur.revision() != expectedRevision) throw new StaleRevisionException("The draft changed since you read it.");
            long rev = cur.revision() + 1;
            var next = new DraftState(rev, cur.generated(), List.copyOf(ops), cur.schema());
            if (table.putIfRev(tenant, DRAFT, item.orElseThrow().rev(), write(new DraftDoc(rev, next, null)))) return next;
            // Someone wrote in between: read again and judge against what is there now.
        }
        throw new StaleRevisionException("The draft changed since you read it.");
    }

    @Override public void discardDraft(String tenant) {
        for (int attempt = 0; attempt < RETRIES; attempt++) {
            var item = table.get(tenant, DRAFT);
            if (item.isEmpty()) return;
            var doc = read(item.get(), DraftDoc.class);
            if (doc.state() == null) return;
            if (table.putIfRev(tenant, DRAFT, item.get().rev(), write(new DraftDoc(doc.lastRevision(), null, doc.state().schema())))) return;
        }
        throw new StaleRevisionException("The draft is being changed by someone else. Try again.");
    }

    @Override public Optional<OrgSchema> latestSnapshot(String tenant) {
        return table.get(tenant, DRAFT).map(i -> read(i, DraftDoc.class))
                .map(d -> d.state() != null ? d.state().schema() : d.lastSchema());
    }

    // ---- versions and HEAD
    @Override public Optional<ConfigHead> head(String tenant) { return table.get(tenant, HEAD).map(i -> read(i, ConfigHead.class)); }

    @Override public boolean createVersion(String tenant, ConfigVersion version) {
        return table.putIfRev(tenant, versionKey(version.version()), 0, write(version));
    }

    @Override public Optional<ConfigVersion> version(String tenant, long number) {
        return table.get(tenant, versionKey(number)).map(i -> read(i, ConfigVersion.class));
    }

    @Override public boolean casHead(String tenant, long expectedRevision, ConfigHead next) {
        var item = table.get(tenant, HEAD);
        long current = item.map(i -> read(i, ConfigHead.class).revision()).orElse(0L);
        if (current != expectedRevision) return false;
        return table.putIfRev(tenant, HEAD, item.map(DurableTable.Item::rev).orElse(0L), write(next));
    }

    // ---- audit
    @Override public String appendAudit(String tenant, AuditEntry entry) {
        // Time first so keys sort by time; the uuid keeps two entries of the same instant apart.
        for (int attempt = 0; attempt < RETRIES; attempt++) {
            var key = String.format("%015d%09d-%s", entry.at().getEpochSecond(), entry.at().getNano(), UUID.randomUUID());
            if (table.putIfRev(tenant, AUDIT + key, 0, write(entry))) return key;
        }
        throw new IllegalStateException("Could not write the audit entry.");
    }

    @Override public List<AuditEntry> audit(String tenant, int limit) {
        var out = new ArrayList<AuditEntry>();
        for (var item : table.queryDesc(tenant, AUDIT, Math.max(limit, 0))) out.add(read(item, AuditEntry.class));
        return out;
    }

    // ---- helpers
    private static String versionKey(long n) { return String.format("%s%019d", VERSION, n); }

    private static String write(Object value) { return JSON.writeValueAsString(value); }

    private static <T> T read(DurableTable.Item item, Class<T> type) { return JSON.readValue(item.json(), type); }
}
