package com.c360;

import com.c360.durable.DurableConfigStore;
import com.c360.durable.DurablePackStore;
import static org.assertj.core.api.Assertions.assertThat;

import com.c360.pack.ConfigOp;
import com.c360.setup.AutoMapper;
import com.c360.setup.SchemaScanner;
import com.c360.setup.SetupService;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The point of phase 6: what an admin did survives an engine restart. */
class DurableRestartTest {
    private static SetupService engineOver(InMemoryDurableTable table) {
        return new SetupService(new SchemaScanner(), new AutoMapper(), new DurablePackStore(new DurableConfigStore(table)), EngineTest.PROPS);
    }

    @Test
    void draftVersionsAuditAndLivePackAllSurviveARestart() {
        var table = new InMemoryDurableTable();
        var before = engineOver(table);
        before.scan("org1", SetupConfigTest.bank(), "admin");
        var revision = before.draftView("org1").revision();
        before.overrides("org1", revision, List.of(ConfigOp.addMask("Contacts.Email")), "admin");
        var published = before.publish("org1", before.draftView("org1").revision(), "first", "admin");
        var draftBefore = before.draftView("org1");
        var versionsBefore = before.versions("org1");
        var auditBefore = before.audit("org1", 50);
        assertThat(auditBefore).isNotEmpty();

        // A new engine over the same table: nothing from the first one is in memory.
        var after = engineOver(table);
        assertThat(after.draftView("org1")).isEqualTo(draftBefore);
        assertThat(after.versions("org1")).isEqualTo(versionsBefore);
        assertThat(after.audit("org1", 50)).isEqualTo(auditBefore);
        assertThat(after.current("org1").maskedFields()).contains("Contacts.Email");
        assertThat(published.version()).isEqualTo(1);

        // And it carries on from where the first one stopped.
        var next = after.publish("org1", after.draftView("org1").revision(), "second", "admin");
        assertThat(next.version()).isGreaterThan(published.version());
    }

    @Test
    void anotherOrgSeesNothingOfIt() {
        var table = new InMemoryDurableTable();
        var e = engineOver(table);
        e.scan("org1", SetupConfigTest.bank(), "admin");
        var other = engineOver(table);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> other.current("org2")).isInstanceOf(RuntimeException.class);
        assertThat(other.audit("org2", 10)).isEmpty();
    }
}
