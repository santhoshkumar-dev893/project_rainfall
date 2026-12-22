package com.c360;

import static org.assertj.core.api.Assertions.assertThat;

import com.c360.pack.DomainPack;
import com.c360.security.ApiAccessException;
import com.c360.security.Caller;
import com.c360.security.CallerVerifier;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

/** The widget's ui-config never carries the admin's chart hints, and AI is off in the default configuration. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AiUiConfigTest {
    @LocalServerPort int port;
    @Autowired com.c360.pack.PackStore packs;
    @Autowired com.c360.ai.LayoutAdvisor advisor;

    @TestConfiguration
    static class StubZoho {
        @Bean @Primary
        CallerVerifier stubVerifier() {
            return token -> {
                if ("user-hints".equals(token)) return new Caller("orghints", "u1", false, token);
                throw ApiAccessException.unauthorized("Your Zoho sign-in could not be verified.");
            };
        }
    }

    @Test
    void uiConfigOmitsChartHintsAndTheDefaultAdvisorIsOff() throws Exception {
        assertThat(advisor.status()).isEqualTo("off");
        packs.save(new DomainPack("orghints", "generic", 0.5, DomainPack.Status.APPROVED,
                new DomainPack.CustomerSource("Contacts", Map.of("displayName", "Full_Name")), List.of(), List.of(), Set.of(),
                Map.of("panels", List.of(), "chartHints", List.of(Map.of("id", "h1", "sourceId", "Loans|x", "kind", "bar", "fields", List.of("Status")))),
                List.of()));
        var req = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/tenants/orghints/ui-config"))
                .header("Authorization", "Zoho-oauthtoken user-hints").GET().build();
        var res = HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofString());
        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.body()).contains("panels").doesNotContain("chartHints").doesNotContain("Loans|x");
    }
}
