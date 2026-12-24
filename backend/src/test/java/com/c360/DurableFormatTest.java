package com.c360;

import static org.assertj.core.api.Assertions.assertThat;

import com.c360.durable.DurableConfigStore;
import com.c360.durable.DurableTable;
import com.c360.pack.AuditEntry;
import com.c360.pack.ConfigHead;
import com.c360.pack.ConfigStore.Publication;
import com.c360.pack.ConfigVersion;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** What is written to the table: nothing is lost in the JSON, and a newer document with extra fields still reads. */
class DurableFormatTest {
    private final JsonMapper json = JsonMapper.builder().build();

    /** Adds a property the code does not know to the stored document, as a newer version of the engine might. */
    private void addUnknownField(InMemoryDurableTable table, String pk, String sk) throws Exception {
        var item = table.get(pk, sk).orElseThrow();
        JsonNode node = json.readTree(item.json());
        ((ObjectNode) node).put("addedByANewerVersion", true);
        assertThat(table.putIfRev(pk, sk, item.rev(), json.writeValueAsString(node))).isTrue();
    }

    @Test
    void nanosecondsSurviveAndUnknownFieldsAreIgnoredOnEveryDocumentKind() throws Exception {
        var table = new InMemoryDurableTable();
        var store = new DurableConfigStore(table);
        var at = Instant.parse("2026-12-02T08:30:00.123456789Z");

        var draft = store.saveGenerated("t1", ConfigStoreContract.pack("t1", "banking"), ConfigStoreContract.schema());
        var version = store.publish("t1", 0, new Publication(at, "alice", "go", ConfigStoreContract.pack("t1", "banking"), null, draft.revision()));
        var auditKey = store.appendAudit("t1", new AuditEntry(at, "alice", "PUBLISH", "v1"));

        addUnknownField(table, "t1", "draft");
        addUnknownField(table, "t1", "head");
        addUnknownField(table, "t1", String.format("ver:%019d", version.version()));
        addUnknownField(table, "t1", "audit:" + auditKey);

        assertThat(store.findDraft("t1").orElseThrow()).isEqualTo(draft);
        assertThat(store.head("t1").orElseThrow()).isInstanceOf(ConfigHead.class).extracting(ConfigHead::activeVersion).isEqualTo(version.version());
        ConfigVersion read = store.version("t1", version.version()).orElseThrow();
        assertThat(read).isEqualTo(version);
        assertThat(read.publishedAt()).isEqualTo(at);
        assertThat(store.audit("t1", 5)).singleElement().satisfies(a -> assertThat(a.at()).isEqualTo(at));
        assertThat(store.latestSnapshot("t1")).isPresent();
        // Items are written and read through the table's own revision, never as raw SQL-like text.
        assertThat(table.queryDesc("t1", "audit:", 5)).extracting(DurableTable.Item::rev).containsExactly(2L);
        assertThat(List.of(store.audit("t1", 5).getFirst().action())).containsExactly("PUBLISH");
    }

    @Test
    void theSnapshotMovesWithTheDraftAndSurvivesADiscard() {
        var table = new InMemoryDurableTable();
        var store = new DurableConfigStore(table);
        var first = ConfigStoreContract.schema();
        store.saveGenerated("t1", ConfigStoreContract.pack("t1", "banking"), first);
        store.discardDraft("t1");
        assertThat(store.latestSnapshot("t1")).contains(first);
        // One item holds both, so the snapshot cannot disagree with the draft.
        assertThat(table.queryDesc("t1", "", 20)).extracting(DurableTable.Item::sk).containsExactly("draft");
    }
}
