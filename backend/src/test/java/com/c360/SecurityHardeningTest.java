package com.c360;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.c360.config.AiProperties;
import com.c360.durable.DurableConfigStore;
import com.c360.setup.SchemaScanner;
import com.c360.setup.SensitiveFields;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Strict-side checks: secrets stay out of text, identifier-like fields stay masked, odd input is refused. */
class SecurityHardeningTest {
    private static final String SECRET_A = "endpoint-key-aaaa1111", SECRET_B = "client-secret-bbbb2222", SECRET_C = "refresh-cccc3333";

    // ---- AiProperties
    @Test
    void theSettingsNeverPrintTheirSecrets() {
        var p = new AiProperties(true, "https://quickml.catalyst.zoho.com/generate", SECRET_A, "org-9", "Development", "client-id-1",
                SECRET_B, SECRET_C, 0, 0, 0, 0);
        assertThat(p.toString()).doesNotContain(SECRET_A).doesNotContain(SECRET_B).doesNotContain(SECRET_C);
        // Only the host of the URL is printed, so a token placed in its path or query could not leak either.
        var withQuery = props("https://quickml.catalyst.zoho.com/generate?token=" + SECRET_A);
        assertThat(withQuery.toString()).doesNotContain(SECRET_A).contains("quickml.catalyst.zoho.com");
    }

    @Test
    void theEndpointMustBeAZohoHost() {
        for (var host : List.of("quickml.catalyst.zoho.com", "x.catalyst.zoho.in", "x.catalyst.zoho.eu", "x.zoho.com.au")) {
            assertThat(props("https://" + host + "/generate").endpoint()).as(host).isNotNull();
        }
        for (var bad : List.of("https://evil.example/generate", "https://zoho.com.evil.example/x", "https://evilzoho.com/x",
                "https://x.zoho.com.evil.example/x", "https://zoho.com/x")) {
            assertThat(props(bad).endpoint()).as(bad).isNull();
            assertThat(props(bad).complete()).as(bad).isFalse();
        }
    }

    private static AiProperties props(String url) {
        return new AiProperties(true, url, SECRET_A, "org", "Development", "c", SECRET_B, SECRET_C, 0, 0, 0, 0);
    }

    // ---- identifier-like fields stay masked
    @Test
    void moreIdentifierNamesAreAlwaysMasked() {
        for (var name : List.of("IBAN", "Tax_ID", "Tax Number", "Salary", "CVV", "Credit Card", "Debit Card No", "Routing Number",
                "Sort Code", "National ID", "Social Security", "Driving Licence", "Voter ID", "Bank Account", "Swift Code",
                "Bank Accounts", "Credit Cards", "Debit Cards", "Tax IDs", "Salaries", "Licence Number", "License_No", "CVC", "IFSC", "National Insurance No")) {
            var f = SchemaScanner.fieldMeta(Map.of("api_name", name.replace(' ', '_'), "field_label", name, "data_type", "text"));
            assertThat(SensitiveFields.alwaysMasked(f)).as(name).isTrue();
        }
        // Names that only look similar stay visible.
        for (var name : List.of("Stage", "Lead_Source", "Description", "Annual_Revenue", "Card_Type", "Account_Name")) {
            var f = SchemaScanner.fieldMeta(Map.of("api_name", name, "field_label", name, "data_type", "text"));
            assertThat(SensitiveFields.alwaysMasked(f)).as(name).isFalse();
        }
    }

    // ---- Zoho's AI governance flag
    @Test
    void aFieldIsSentToTheAiOnlyWhenGovernanceClearlyAllowsIt() {
        assertThat(aiAllowed(null)).as("no governance setting at all: unchanged").isTrue();
        assertThat(aiAllowed(Map.of("accessible_to_models", List.of("external")))).isTrue();
        assertThat(aiAllowed(Map.of("accessible_to_models", List.of("internal")))).isFalse();
        assertThat(aiAllowed(Map.of("accessible_to_models", List.of()))).isFalse();
        // A governance object we cannot read is treated as "no".
        assertThat(aiAllowed(Map.of())).isFalse();
        assertThat(aiAllowed(Map.of("accessible_to_models", "external"))).isFalse();
    }

    private static boolean aiAllowed(Object governance) {
        var f = new java.util.HashMap<String, Object>(Map.of("api_name", "Stage", "field_label", "Stage", "data_type", "text"));
        if (governance != null) f.put("ai_governance", governance);
        return SchemaScanner.fieldMeta(f).aiAllowed();
    }

    // ---- the durable store refuses odd tenant ids
    @Test
    void theDurableStoreRefusesATenantIdThatIsNotPlain() {
        var store = new DurableConfigStore(new InMemoryDurableTable());
        for (var bad : new String[] {null, "", " ", "a b", "ver:1", "../x", "x".repeat(65), "org\n1", "a#b"}) {
            assertThatThrownBy(() -> store.findDraft(bad)).as("find " + bad).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> store.head(bad)).as("head " + bad).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> store.audit(bad, 5)).as("audit " + bad).isInstanceOf(IllegalArgumentException.class);
        }
        // The write paths are guarded too, not only the reads.
        var pack = ConfigStoreContract.pack("t1", "banking");
        assertThatThrownBy(() -> store.saveGenerated("a b", pack, ConfigStoreContract.schema())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.casHead("a b", 0, new com.c360.pack.ConfigHead(1, 2, 1L, List.of(1L), 1L)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.appendAudit("a b", new com.c360.pack.AuditEntry(java.time.Instant.now(), "x", "PUBLISH", "v")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.publish("a b", 0, new com.c360.pack.ConfigStore.Publication(java.time.Instant.now(), "x", "n", pack, null, 1L)))
                .isInstanceOf(IllegalArgumentException.class);
        // Edges of the allowed shape.
        for (var ok : new String[] {"952373238", "org-1_a", "-", "_", "x".repeat(64)}) assertThat(store.findDraft(ok)).as(ok).isEmpty();
    }
}
