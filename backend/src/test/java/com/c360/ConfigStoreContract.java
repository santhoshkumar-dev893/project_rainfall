package com.c360;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.c360.pack.AuditEntry;
import com.c360.pack.ChartHint;
import com.c360.pack.ConfigHead;
import com.c360.pack.ConfigOp;
import com.c360.pack.ConfigStore;
import com.c360.pack.ConfigStore.Publication;
import com.c360.pack.ConfigVersion;
import com.c360.pack.DomainPack;
import com.c360.pack.StaleRevisionException;
import com.c360.setup.OrgSchema;
import com.c360.setup.SchemaScanner;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

/** What every {@link ConfigStore} must do, run against the in-memory store and the durable one. */
public abstract class ConfigStoreContract {
    protected abstract ConfigStore store();

    static DomainPack pack(String tenant, String domain) {
        return new DomainPack(tenant, domain, 0.5, DomainPack.Status.APPROVED, null, List.of(), List.of(), Set.of(), null, List.of());
    }

    static OrgSchema schema() { return new SchemaScanner().scan(SetupConfigTest.bank()); }

    private static Publication publication(String by, String domain) {
        return new Publication(Instant.parse("2026-12-01T10:00:00Z"), by, "note " + by, pack("t1", domain), null);
    }

    @Test
    void aGeneratedDraftHasAMovingRevisionAndKeepsItsOverridesOnRescan() {
        var s = store();
        assertThat(s.findDraft("t1")).isEmpty();
        var first = s.saveGenerated("t1", pack("t1", "banking"), schema());
        assertThat(first.revision()).isEqualTo(1);
        var edited = s.replaceOps("t1", 1, List.of(ConfigOp.addMask("Contacts.Email")));
        assertThat(edited.revision()).isEqualTo(2);
        var again = s.saveGenerated("t1", pack("t1", "insurance"), schema());
        assertThat(again.revision()).isEqualTo(3);
        assertThat(again.ops()).hasSize(1);
        assertThat(again.generated().domain()).isEqualTo("insurance");
        assertThat(s.findDraft("t1").orElseThrow()).isEqualTo(again);
    }

    @Test
    void anEditOnAStaleDraftRevisionIsRefused() {
        var s = store();
        assertThatThrownBy(() -> s.replaceOps("t1", 1, List.of())).isInstanceOf(StaleRevisionException.class);
        s.saveGenerated("t1", pack("t1", "banking"), schema());
        s.replaceOps("t1", 1, List.of());
        assertThatThrownBy(() -> s.replaceOps("t1", 1, List.of())).isInstanceOf(StaleRevisionException.class);
    }

    @Test
    void discardingKeepsTheSnapshotAndNeverReusesARevision() {
        var s = store();
        s.saveGenerated("t1", pack("t1", "banking"), schema());
        s.replaceOps("t1", 1, List.of());
        s.discardDraft("t1");
        assertThat(s.findDraft("t1")).isEmpty();
        assertThat(s.latestSnapshot("t1")).isPresent();
        assertThat(s.saveGenerated("t1", pack("t1", "banking"), schema()).revision()).isEqualTo(3);
        s.discardDraft("t1");
        s.discardDraft("t1");   // discarding nothing is fine
        assertThat(s.findDraft("t1")).isEmpty();
    }

    @Test
    void theDraftOfOneTenantIsNeverSeenByAnother() {
        var s = store();
        s.saveGenerated("t1", pack("t1", "banking"), schema());
        assertThat(s.findDraft("t2")).isEmpty();
        assertThat(s.latestSnapshot("t2")).isEmpty();
        assertThat(s.head("t2")).isEmpty();
    }

    @Test
    void richDataComesBackExactlyAsItWentIn() {
        var s = store();
        var hint = new ChartHint("0123456789ab", "Loans|lookup:Holder", "bar", List.of("Status"), null, "Few statuses.");
        var layout = new java.util.LinkedHashMap<String, Object>();
        layout.put("title", "Customer 360");
        layout.put(ChartHint.KEY, List.of(hint.toMap()));
        var rich = new DomainPack("t1", "banking", 0.69, DomainPack.Status.PROPOSED, null, List.of(), List.of(),
                Set.of("Contacts.Email"), layout, List.of("saw Loans"), List.of());
        var schema = schema();
        var saved = s.saveGenerated("t1", rich, schema);
        s.replaceOps("t1", saved.revision(), List.of(ConfigOp.acceptChartHint(hint.id(), hint), ConfigOp.addMask("Contacts.Phone")));
        var read = s.findDraft("t1").orElseThrow();
        assertThat(read.generated()).isEqualTo(rich);
        assertThat(read.ops()).hasSize(2);
        assertThat(read.ops().getFirst().hint()).isEqualTo(hint);
        assertThat(read.schema()).isEqualTo(schema);
        assertThat(s.latestSnapshot("t1").orElseThrow()).isEqualTo(schema);

        var v = s.publish("t1", 0, new Publication(Instant.parse("2026-12-02T08:30:00.123456Z"), "alice", "go", rich, schema, read.revision()));
        assertThat(s.version("t1", v.version()).orElseThrow()).isEqualTo(v);
    }

    @Test
    void versionsAreCreateOnlyAndHeadMovesOnlyOnItsRevision() {
        var s = store();
        var first = new ConfigVersion(1, Instant.now(), "a", "first", pack("t1", "banking"), null);
        var second = new ConfigVersion(1, Instant.now(), "b", "second", pack("t1", "insurance"), null);
        assertThat(s.createVersion("t1", first)).isTrue();
        assertThat(s.createVersion("t1", second)).isFalse();
        assertThat(s.version("t1", 1).orElseThrow().pack().domain()).isEqualTo("banking");
        assertThat(s.version("t1", 2)).isEmpty();

        var next = new ConfigHead(1, 2, 1L, List.of(1L));
        assertThat(s.head("t1")).isEmpty();
        assertThat(s.casHead("t1", 5, next)).isFalse();
        assertThat(s.casHead("t1", 0, next)).isTrue();
        assertThat(s.casHead("t1", 0, next)).isFalse();
        assertThat(s.head("t1").orElseThrow()).isEqualTo(next);
    }

    @Test
    void publishingNumbersVersionsAndRefusesAStaleOrRepeatedPublish() {
        var s = store();
        assertThat(s.publish("t1", 0, publication("a", "banking")).version()).isEqualTo(1);
        assertThatThrownBy(() -> s.publish("t1", 0, publication("b", "insurance"))).isInstanceOf(StaleRevisionException.class);
        assertThat(s.publish("t1", 1, publication("b", "insurance")).version()).isEqualTo(2);
        assertThat(s.version("t1", 1).orElseThrow().pack().domain()).isEqualTo("banking");
        assertThat(s.head("t1").orElseThrow().published()).containsExactly(1L, 2L);

        var draftPublish = new Publication(Instant.now(), "a", "n", pack("t1", "banking"), null, 7L);
        s.publish("t1", 2, draftPublish);
        assertThatThrownBy(() -> s.publish("t1", 3, draftPublish)).isInstanceOf(StaleRevisionException.class);
    }

    @Test
    void twoPublishersOfTheSameRevisionExactlyOneWins() throws Exception {
        for (int round = 0; round < 25; round++) {
            var s = store();
            var barrier = new CyclicBarrier(2);
            var pool = Executors.newFixedThreadPool(2);
            try {
                var futures = new ArrayList<Future<ConfigVersion>>();
                for (var who : List.of("alice", "bob")) {
                    futures.add(pool.submit(() -> { barrier.await(); return s.publish("t1", 0, publication(who, "banking-" + who)); }));
                }
                int wins = 0, stale = 0;
                ConfigVersion winner = null;
                for (var f : futures) {
                    try { winner = f.get(); wins++; }
                    catch (ExecutionException e) { assertThat(e.getCause()).isInstanceOf(StaleRevisionException.class); stale++; }
                }
                assertThat(wins).as("round " + round).isEqualTo(1);
                assertThat(stale).isEqualTo(1);
                var head = s.head("t1").orElseThrow();
                assertThat(head.published()).containsExactly(winner.version());
                var stored = s.version("t1", winner.version()).orElseThrow();
                assertThat(stored.publishedBy()).isEqualTo(winner.publishedBy());
                assertThat(stored.pack().domain()).isEqualTo("banking-" + winner.publishedBy());
            } finally { pool.shutdownNow(); }
        }
    }

    @Test
    void twoEditsOfTheSameDraftRevisionExactlyOneWins() throws Exception {
        for (int round = 0; round < 25; round++) {
            var s = store();
            s.saveGenerated("t1", pack("t1", "banking"), schema());
            var results = race(List.of(
                    () -> s.replaceOps("t1", 1, List.of(ConfigOp.addMask("Contacts.Email"))),
                    () -> s.replaceOps("t1", 1, List.of(ConfigOp.addMask("Contacts.Phone")))));
            assertThat(results.stream().filter(r -> r == null).count()).as("round " + round).isEqualTo(1);
            assertThat(s.findDraft("t1").orElseThrow().revision()).isEqualTo(2);
            assertThat(s.findDraft("t1").orElseThrow().ops()).hasSize(1);
        }
    }

    @Test
    void aRescanRacingAnEditNeverLosesOrReusesARevision() throws Exception {
        for (int round = 0; round < 25; round++) {
            var s = store();
            s.saveGenerated("t1", pack("t1", "banking"), schema());
            var results = race(List.of(
                    () -> s.replaceOps("t1", 1, List.of(ConfigOp.addMask("Contacts.Email"))),
                    () -> s.saveGenerated("t1", pack("t1", "insurance"), schema())));
            var draft = s.findDraft("t1").orElseThrow();
            boolean editLanded = results.get(0) == null;
            // Edit first: it lands (rev 2) and the rescan keeps it (rev 3). Rescan first: the edit is stale (rev 2).
            assertThat(draft.revision()).as("round " + round).isEqualTo(editLanded ? 3 : 2);
            assertThat(draft.ops()).hasSize(editLanded ? 1 : 0);
            assertThat(draft.generated().domain()).isEqualTo("insurance");
        }
    }

    @Test
    void aDiscardRacingAnEditLeavesNoDraftAndNeverReusesARevision() throws Exception {
        for (int round = 0; round < 25; round++) {
            var s = store();
            s.saveGenerated("t1", pack("t1", "banking"), schema());
            race(List.of(
                    () -> s.replaceOps("t1", 1, List.of(ConfigOp.addMask("Contacts.Email"))),
                    () -> { s.discardDraft("t1"); return null; }));
            // The edit may land before the discard (then it is thrown away) or find the draft gone (stale).
            assertThat(s.findDraft("t1")).as("round " + round).isEmpty();
            assertThat(s.saveGenerated("t1", pack("t1", "banking"), schema()).revision()).isGreaterThanOrEqualTo(2);
        }
    }

    @Test
    void headMovesForExactlyOneOfManyCallersOnTheSameRevision() throws Exception {
        for (int round = 0; round < 25; round++) {
            var s = store();
            var calls = new ArrayList<java.util.concurrent.Callable<Object>>();
            for (int i = 0; i < 6; i++) {
                long active = i + 1;
                calls.add(() -> s.casHead("t1", 0, new ConfigHead(1, 2, active, List.of(active))) ? null : "lost");
            }
            var results = race(calls);
            assertThat(results.stream().filter(r -> r == null).count()).as("round " + round).isEqualTo(1);
        }
    }

    /** Starts all calls together; null in the result means the call returned normally (or true), otherwise the failure or "lost". */
    private static List<Object> race(List<? extends java.util.concurrent.Callable<?>> calls) throws Exception {
        var barrier = new CyclicBarrier(calls.size());
        var pool = Executors.newFixedThreadPool(calls.size());
        try {
            var futures = new ArrayList<Future<Object>>();
            for (var c : calls) futures.add(pool.submit(() -> { barrier.await(); return c.call(); }));
            var out = new ArrayList<Object>();
            for (var f : futures) {
                try {
                    var r = f.get();
                    out.add(r instanceof Boolean b ? (b ? null : "lost") : (r instanceof String ? r : null));
                } catch (ExecutionException e) {
                    assertThat(e.getCause()).isInstanceOf(StaleRevisionException.class);
                    out.add(e.getCause());
                }
            }
            return out;
        } finally { pool.shutdownNow(); }
    }

    @Test
    void auditIsAppendOnlyUniqueAndNewestFirst() {
        var s = store();
        var same = Instant.parse("2026-12-01T10:00:00Z");
        var k1 = s.appendAudit("t1", new AuditEntry(same, "u1", "SCAN", "one"));
        var k2 = s.appendAudit("t1", new AuditEntry(same, "u1", "SCAN", "two"));
        assertThat(k1).isNotEqualTo(k2);
        s.appendAudit("t1", new AuditEntry(same.plusSeconds(60), "u2", "PUBLISH", "later"));
        s.appendAudit("t2", new AuditEntry(same.plusSeconds(90), "u3", "SCAN", "other tenant"));
        var all = s.audit("t1", 50);
        assertThat(all).extracting(AuditEntry::detail).hasSize(3).containsExactlyInAnyOrder("one", "two", "later");
        assertThat(all.getFirst().detail()).isEqualTo("later");
        assertThat(all.getFirst().at()).isEqualTo(same.plusSeconds(60));
        assertThat(s.audit("t1", 1)).hasSize(1);
        assertThat(s.audit("nobody", 5)).isEmpty();
    }

    @Test
    void auditKeepsEveryEntryWhenManyAreWrittenAtOnce() throws Exception {
        var s = store();
        var pool = Executors.newFixedThreadPool(6);
        var futures = new ArrayList<Future<?>>();
        for (int w = 0; w < 6; w++) {
            int me = w;
            futures.add(pool.submit(() -> { for (int i = 0; i < 10; i++) s.appendAudit("t1", new AuditEntry(Instant.now(), "u" + me, "X", "n" + i)); return null; }));
        }
        for (var f : futures) f.get();
        pool.shutdown();
        assertThat(s.audit("t1", 500)).hasSize(60);
    }
}
