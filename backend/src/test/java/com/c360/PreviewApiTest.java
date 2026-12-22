package com.c360;

import static org.assertj.core.api.Assertions.assertThat;

import com.c360.config.ZohoProperties;
import com.c360.pack.ConfigOp;
import com.c360.pack.InMemoryPackStore;
import com.c360.security.ApiAccessException;
import com.c360.security.Caller;
import com.c360.security.CallerVerifier;
import com.c360.setup.AutoMapper;
import com.c360.setup.SchemaScanner;
import com.c360.setup.SetupService;
import com.c360.zoho.CrmClient;
import com.c360.zoho.CrmClients;
import com.c360.zoho.ZohoTokenService;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

/** POST /setup/draft/preview: an admin sees the draft rendered for one real customer before publishing it. */
// A short scan cooldown, so one test can discard a draft and scan the same org again.
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "c360.scan-cooldown-seconds=1")
class PreviewApiTest {
    @LocalServerPort int port;
    @Autowired SetupService setup;
    private final JsonMapper json = JsonMapper.builder().build();

    @TestConfiguration
    static class Stubs {
        @Bean @Primary
        CallerVerifier previewVerifier() {
            return token -> switch (token) {
                case "admin-prev" -> new Caller("orgprev", "u1", true, token);
                case "user-prev" -> new Caller("orgprev", "u2", false, token);
                case "admin-prevmask" -> new Caller("orgprevmask", "u4", true, token);
                case "admin-prevempty" -> new Caller("orgprevempty", "u3", true, token);
                default -> throw ApiAccessException.unauthorized("Your Zoho sign-in could not be verified.");
            };
        }

        /** Reads come from an in-memory CRM instead of Zoho. */
        @Bean @Primary
        CrmClients fakeCrmClients(ZohoProperties props, RestClient.Builder builder, ZohoTokenService tokens) {
            var crm = SetupConfigTest.bank();
            crm.records.put("Contacts/101", Map.of("Full_Name", "Asha Rao", "Email", "asha@example.com", "Phone", "9876543210"));
            return new CrmClients(props, builder, tokens) {
                @Override public CrmClient forCaller(Caller caller) { return crm; }
            };
        }
    }

    private static boolean scanned;

    /** One scan per org per cooldown, and the Spring context is shared by the tests, so scan only once. */
    private synchronized void draft() {
        if (!scanned) { setup.scan("orgprev", SetupConfigTest.bank()); scanned = true; }
    }

    private HttpResponse<String> post(String path, String token, String body) throws Exception {
        var b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/tenants" + path))
                .POST(HttpRequest.BodyPublishers.ofString(body)).header("Content-Type", "application/json");
        if (token != null) b.header("Authorization", "Zoho-oauthtoken " + token);
        return HttpClient.newHttpClient().send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void previewIsAdminOnlyAndOrgChecked() throws Exception {
        var body = "{\"customerId\":\"101\"}";
        assertThat(post("/orgprev/setup/draft/preview", null, body).statusCode()).isEqualTo(401);
        assertThat(post("/orgprev/setup/draft/preview", "user-prev", body).statusCode()).isEqualTo(403);
        assertThat(post("/someoneelse/setup/draft/preview", "admin-prev", body).statusCode()).isEqualTo(403);
    }

    @Test
    void previewWithoutADraftIsAConflict() throws Exception {
        assertThat(post("/orgprevempty/setup/draft/preview", "admin-prevempty", "{\"customerId\":\"101\"}").statusCode()).isEqualTo(409);
    }

    @Test
    void previewRejectsABadCustomerId() throws Exception {
        draft();
        for (var bad : new String[] {"{}", "{\"customerId\":\"abc\"}", "{\"customerId\":\"1 or 1=1\"}"}) {
            assertThat(post("/orgprev/setup/draft/preview", "admin-prev", bad).statusCode()).as(bad).isEqualTo(400);
        }
    }

    @Test
    void previewRendersTheUnpublishedDraftForOneCustomer() throws Exception {
        draft();
        var r = post("/orgprev/setup/draft/preview", "admin-prev", "{\"customerId\":\"101\"}");
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        var tree = json.readTree(r.body());
        assertThat(tree.get("domain").asText()).isEqualTo("banking");
        assertThat(tree.get("profile").get("displayName").asText()).isEqualTo("Asha Rao");
        assertThat(tree.has("sources")).isTrue();
        // Nothing was published by previewing.
        assertThat(post("/orgprev/setup/draft/validate", "admin-prev", "{}").statusCode()).isEqualTo(200);
        assertThat(setup.liveVersion("orgprev")).isNull();
    }

    /** The draft preview builds profile.fields under the same masking rules as the live 360. */
    @Test
    void previewCarriesProfileFieldsMaskedUnderTheSameRules() throws Exception {
        draft();
        var r = post("/orgprev/setup/draft/preview", "admin-prev", "{\"customerId\":\"101\"}");
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        var fields = json.readTree(r.body()).get("profile").get("fields");
        assertThat(fields.isArray()).isTrue();
        var byKey = new java.util.HashMap<String, tools.jackson.databind.JsonNode>();
        fields.forEach(f -> byKey.put(f.get("key").asText(), f));
        assertThat(byKey.get("Email").get("value").asText()).isEqualTo("a***@example.com");
        assertThat(byKey.get("Email").get("masked").asBoolean()).isTrue();
        assertThat(byKey.get("Phone").get("value").asText()).isEqualTo("****3210");
        assertThat(r.body()).doesNotContain("asha@example.com").doesNotContain("9876543210");
    }

    @Test
    void removingAFloorMaskDoesNotUnmaskThePreview() throws Exception {
        draft();
        var rev = setup.draftView("orgprev").revision();
        var patched = post("/orgprev/setup/draft/overrides", "admin-prev",
                "{\"revision\":" + rev + ",\"ops\":[{\"op\":\"REMOVE_MASK\",\"field\":\"Contacts.Email\"}]}");
        assertThat(patched.statusCode()).as(patched.body()).isEqualTo(200);
        var r = post("/orgprev/setup/draft/preview", "admin-prev", "{\"customerId\":\"101\"}");
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(json.readTree(r.body()).get("profile").get("email").asText()).isEqualTo("a***@example.com");
    }

    /** A published mask must hold in the preview and the draft view, even after a discard and a new scan. */
    @Test
    void previewKeepsPublishedMasksAfterDiscardAndRescan() throws Exception {
        var path = "/orgprevmask/setup/";
        var customer = "{\"customerId\":\"101\"}";
        setup.scan("orgprevmask", SetupConfigTest.bank());
        var masked = setup.overrides("orgprevmask", setup.draftView("orgprevmask").revision(),
                List.of(ConfigOp.addMask("Contacts.Full_Name")), "u4");
        setup.publish("orgprevmask", masked.revision(), "v1", "u4");
        setup.discard("orgprevmask", "u4");
        Thread.sleep(1_100);   // past the scan cooldown
        assertThat(post(path + "scan", "admin-prevmask", "").statusCode()).isEqualTo(200);

        var preview = post(path + "draft/preview", "admin-prevmask", customer);
        assertThat(preview.statusCode()).as(preview.body()).isEqualTo(200);
        assertThat(json.readTree(preview.body()).get("profile").get("displayName").asText()).isEqualTo("****aRao");
        var view = setup.draftView("orgprevmask");
        assertThat(view.pack().maskedFields()).contains("Contacts.Full_Name");
        assertThat(view.maskFloor()).contains("Contacts.Full_Name");

        // Removing it on the new draft neither unmasks the preview nor publishes.
        var removed = setup.overrides("orgprevmask", view.revision(), List.of(ConfigOp.removeMask("Contacts.Full_Name")), "u4");
        assertThat(removed.pack().maskedFields()).contains("Contacts.Full_Name");
        var again = post(path + "draft/preview", "admin-prevmask", customer);
        assertThat(json.readTree(again.body()).get("profile").get("displayName").asText()).isEqualTo("****aRao");
        assertThat(post(path + "draft/publish", "admin-prevmask", "{\"revision\":" + removed.revision() + "}").statusCode()).isEqualTo(422);
        assertThat(setup.liveVersion("orgprevmask")).isEqualTo(1L);
    }

    /** A new draft that never mentions a published mask still publishes, and the new version keeps the mask. */
    @Test
    void publishingARescannedDraftKeepsThePublishedMasks() {
        var store = new InMemoryPackStore();
        var svc = new SetupService(new SchemaScanner(), new AutoMapper(), store, EngineTest.PROPS);
        svc.scan("bank1", SetupConfigTest.bank());
        var masked = svc.overrides("bank1", svc.draftView("bank1").revision(), List.of(ConfigOp.addMask("Loans.EMI")), "u1");
        svc.publish("bank1", masked.revision(), "v1", "u1");
        svc.discard("bank1", "u1");
        var schema = new SchemaScanner().scan(SetupConfigTest.bank());
        store.config().saveGenerated("bank1", new AutoMapper().propose("bank1", schema), schema);   // a re-scan, without the cooldown

        svc.publish("bank1", svc.draftView("bank1").revision(), "v2", "u1");
        assertThat(svc.liveVersion("bank1")).isEqualTo(2L);
        assertThat(store.find("bank1").orElseThrow().maskedFields()).contains("Loans.EMI");
    }
}
