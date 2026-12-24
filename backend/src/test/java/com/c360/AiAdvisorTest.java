package com.c360;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxy;
import ch.qos.logback.core.read.ListAppender;
import com.c360.ai.AdvisorException;
import com.c360.ai.AdvisorException.Kind;
import com.c360.ai.LayoutAdvisor;
import com.c360.ai.LayoutAdvisors;
import com.c360.ai.NoAdvisor;
import com.c360.ai.QuickMlAdvisor;
import com.c360.ai.QuickMlTokenSource;
import com.c360.config.AiProperties;
import com.c360.zoho.ZohoHttp;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.web.client.RestClient;

/**
 * The QuickML client against a stub on localhost. No real endpoint, key, token or org id is used anywhere:
 * every secret below is an obvious sentinel.
 */
class AiAdvisorTest {
    static final String KEY = "SENTINEL-ENDPOINT-KEY-0001";
    static final String ORG = "SENTINEL-ORG-0002";
    static final String TOKEN = "SENTINEL-ACCESS-TOKEN-0003";
    static final String PROMPT = "SENTINEL-PROMPT-TEXT-0004";
    static final String BODY_TEXT = "SENTINEL-MODEL-REPLY-0005";
    static final String SECRET = "SENTINEL-CLIENT-SECRET-0006";
    static final String REFRESH = "SENTINEL-REFRESH-TOKEN-0007";

    private HttpServer server;
    private final List<Map<String, String>> headers = new CopyOnWriteArrayList<>();
    private final List<String> bodies = new CopyOnWriteArrayList<>();
    private final List<String> paths = new CopyOnWriteArrayList<>();

    interface Handler { void handle(HttpExchange ex) throws IOException; }

    private String start(Handler h) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            var seen = new TreeMap<String, String>();
            ex.getRequestHeaders().forEach((k, v) -> seen.put(k.toLowerCase(Locale.ROOT), String.join(",", v)));
            headers.add(seen);
            paths.add(ex.getRequestMethod() + " " + ex.getRequestURI().getPath());
            bodies.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            h.handle(ex);
            ex.close();
        });
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private static void reply(HttpExchange ex, int status, String body) throws IOException {
        var bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) ex.getResponseBody().write(bytes);
    }

    private static String ok(String text) {
        return "{\"data\":[{\"data\":\"" + text + "\"}],\"usage\":{\"prompt_tokens\":11,\"completion_tokens\":7}}";
    }

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    private QuickMlAdvisor advisor(String base, int readMs) {
        var url = URI.create(base + "/generate");
        return new QuickMlAdvisor(ZohoHttp.client(RestClient.builder(), url.toString(), 1000, readMs), url, KEY, ORG, "Development", () -> TOKEN);
    }

    // ---- the request
    @Test
    void sendsExactlyTheFiveHeadersAndAJsonPromptBody() throws IOException {
        var base = start(ex -> reply(ex, 200, ok("hello")));
        var out = advisor(base, 2000).advise("t1", PROMPT);

        assertThat(out.text()).isEqualTo("hello");
        assertThat(out.usage()).containsEntry("prompt_tokens", 11);
        assertThat(paths).containsExactly("POST /generate");
        assertThat(bodies.getFirst()).isEqualTo("{\"prompt\":\"" + PROMPT + "\"}");
        var h = headers.getFirst();
        assertThat(h).containsEntry("authorization", "Zoho-oauthtoken " + TOKEN)
                .containsEntry("environment", "Development")
                .containsEntry("x-quickml-endpoint-key", KEY)
                .containsEntry("catalyst-org", ORG);
        assertThat(h.get("content-type")).startsWith("application/json");
        // Everything else on the wire is transport plumbing the JDK adds itself; no other custom or credential header.
        var plumbing = Set.of("host", "accept", "user-agent", "connection", "content-length", "accept-encoding", "transfer-encoding");
        var custom = new java.util.TreeSet<>(h.keySet());
        custom.removeAll(plumbing);
        assertThat(custom).containsExactly("authorization", "catalyst-org", "content-type", "environment", "x-quickml-endpoint-key");
    }

    @Test
    void aRedirectIsNeverFollowed() throws IOException {
        var other = start(ex -> reply(ex, 200, ok("elsewhere")));
        server.stop(0);
        var base = start(ex -> {
            ex.getResponseHeaders().add("Location", other + "/stolen");
            ex.sendResponseHeaders(307, -1);
        });
        assertThatThrownBy(() -> advisor(base, 2000).advise("t1", PROMPT)).isInstanceOf(AdvisorException.class);
        assertThat(paths).as("only the configured URL was ever called").containsExactly("POST /generate");
    }

    @Test
    void failuresAreTypedAndNeverCarryTheBodyOrTheSecrets() throws IOException {
        var base = start(ex -> {
            var path = headers.size();
            if (path == 1) reply(ex, 401, "{\"message\":\"" + BODY_TEXT + "\"}");
            else if (path == 2) reply(ex, 500, "{\"message\":\"" + BODY_TEXT + "\"}");
            else if (path == 3) reply(ex, 200, "<html>" + BODY_TEXT + "</html>");
            else if (path == 4) reply(ex, 200, "{\"data\":[]}");
            else reply(ex, 200, "{\"data\":[{\"data\":\"" + "x".repeat(300_000) + "\"}]}");
        });
        var a = advisor(base, 2000);
        var kinds = new ArrayList<Kind>();
        for (int i = 0; i < 5; i++) {
            try {
                a.advise("t1", PROMPT);
            } catch (AdvisorException e) {
                kinds.add(e.kind());
                for (var s : List.of(KEY, ORG, TOKEN, PROMPT, BODY_TEXT)) assertThat(String.valueOf(e.getMessage())).doesNotContain(s);
            }
        }
        assertThat(kinds).containsExactly(Kind.AUTH, Kind.HTTP, Kind.BAD_REPLY, Kind.BAD_REPLY, Kind.BAD_REPLY);
    }

    @Test
    void aSlowEndpointTimesOut() throws IOException {
        var base = start(ex -> {
            try { Thread.sleep(2000); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            reply(ex, 200, ok("late"));
        });
        long start = System.nanoTime();
        assertThatThrownBy(() -> advisor(base, 300).advise("t1", PROMPT))
                .isInstanceOfSatisfying(AdvisorException.class, e -> assertThat(e.kind()).isEqualTo(Kind.TIMEOUT));
        assertThat((System.nanoTime() - start) / 1_000_000).isLessThan(1800);
    }

    // ---- the token source
    private static final class TestClock extends Clock {
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId z) { return this; }
        @Override public Instant instant() { return now; }
        void advance(Duration d) { now = now.plus(d); }
    }

    @Test
    void theTokenIsExchangedOnceCachedAndRefreshedAfterItExpires() throws IOException {
        var calls = new AtomicInteger();
        var base = start(ex -> reply(ex, 200, "{\"access_token\":\"tok-" + calls.incrementAndGet() + "\",\"expires_in\":3600}"));
        var clock = new TestClock();
        var source = new QuickMlTokenSource(ZohoHttp.client(RestClient.builder(), base, 1000, 2000), "cid", SECRET, REFRESH, clock);

        assertThat(source.get()).isEqualTo("tok-1");
        assertThat(source.get()).isEqualTo("tok-1");
        assertThat(calls).hasValue(1);
        assertThat(paths).containsExactly("POST /oauth/v2/token");
        assertThat(bodies.getFirst()).contains("grant_type=refresh_token").contains("client_id=cid")
                .contains("client_secret=" + SECRET).contains("refresh_token=" + REFRESH);
        clock.advance(Duration.ofSeconds(3600 - 30));   // inside the 60 second safety margin
        assertThat(source.get()).isEqualTo("tok-2");
        assertThat(calls).hasValue(2);
    }

    @Test
    void aFailedExchangeIsATypedErrorWithoutTheSecrets() throws IOException {
        var base = start(ex -> reply(ex, 200, "{\"error\":\"invalid_code\"}"));
        var source = new QuickMlTokenSource(ZohoHttp.client(RestClient.builder(), base, 1000, 2000), "cid", SECRET, REFRESH, Clock.systemUTC());
        assertThatThrownBy(source::get).isInstanceOfSatisfying(AdvisorException.class, e -> {
            assertThat(e.kind()).isEqualTo(Kind.AUTH);
            assertThat(e.getMessage()).doesNotContain(SECRET).doesNotContain(REFRESH);
        });
    }

    // ---- which advisor is built
    private static AiProperties props(boolean enabled, String url, String key, String org, String env, String cid, String secret, String refresh) {
        return new AiProperties(enabled, url, key, org, env, cid, secret, refresh, 0, 0, 0, 0);
    }

    private static final String HTTPS = "https://quickml.catalyst.zoho.com/generate";

    private static LayoutAdvisor build(AiProperties p) {
        return LayoutAdvisors.create(p, "https://accounts.invalid", RestClient.builder());
    }

    @Test
    void disabledOrIncompleteSettingsGiveNoAdvisor() {
        assertThat(build(props(false, HTTPS, KEY, ORG, "Development", "c", SECRET, REFRESH))).isInstanceOf(NoAdvisor.class);
        assertThat(build(AiProperties.off())).isInstanceOf(NoAdvisor.class);
        // Each needed setting missing in turn.
        assertThat(build(props(true, "", KEY, ORG, "Development", "c", SECRET, REFRESH))).isInstanceOf(NoAdvisor.class);
        assertThat(build(props(true, HTTPS, " ", ORG, "Development", "c", SECRET, REFRESH))).isInstanceOf(NoAdvisor.class);
        assertThat(build(props(true, HTTPS, KEY, null, "Development", "c", SECRET, REFRESH))).isInstanceOf(NoAdvisor.class);
        assertThat(build(props(true, HTTPS, KEY, ORG, "Development", "", SECRET, REFRESH))).isInstanceOf(NoAdvisor.class);
        assertThat(build(props(true, HTTPS, KEY, ORG, "Development", "c", "", REFRESH))).isInstanceOf(NoAdvisor.class);
        assertThat(build(props(true, HTTPS, KEY, ORG, "Development", "c", SECRET, null))).isInstanceOf(NoAdvisor.class);
        assertThat(new NoAdvisor().status()).isEqualTo("off");
        assertThatThrownBy(() -> new NoAdvisor().advise("t", "p")).isInstanceOf(AdvisorException.class);
    }

    @Test
    void onlyAnHttpsUrlWithoutCredentialsIsAcceptedAndTheEnvironmentIsOneOfTwo() {
        assertThat(build(props(true, HTTPS, KEY, ORG, "Development", "c", SECRET, REFRESH))).isInstanceOf(QuickMlAdvisor.class);
        assertThat(build(props(true, HTTPS, KEY, ORG, "Production", "c", SECRET, REFRESH)).status()).isEqualTo("on");
        assertThat(build(props(true, HTTPS, KEY, ORG, null, "c", SECRET, REFRESH))).as("environment defaults to Development")
                .isInstanceOf(QuickMlAdvisor.class);
        // Each odd URL below is on a Zoho host, so only its own flaw can reject it; evil.example tests the host rule.
        for (var bad : List.of("http://quickml.catalyst.zoho.com/generate", "ftp://x/y", "file:///etc/passwd",
                "https://user:pw@quickml.catalyst.zoho.com/x", "https:///nohost", "not a url",
                "https://quickml.catalyst.zoho.com/x#frag", "https://quickml.evil.example/generate")) {
            assertThat(build(props(true, bad, KEY, ORG, "Development", "c", SECRET, REFRESH))).as(bad).isInstanceOf(NoAdvisor.class);
        }
        assertThat(build(props(true, HTTPS, KEY, ORG, "Staging", "c", SECRET, REFRESH))).isInstanceOf(NoAdvisor.class);
    }

    @Test
    void theTimeoutIsNeverMoreThanTenSeconds() {
        assertThat(new AiProperties(true, HTTPS, KEY, ORG, null, "c", SECRET, REFRESH, 60_000, 0, 0, 0).timeoutMs()).isEqualTo(10_000);
        assertThat(AiProperties.off().timeoutMs()).isBetween(1, 10_000);
        assertThat(AiProperties.off().dailyCap()).isPositive();
        assertThat(AiProperties.off().breakerFailures()).isPositive();
        assertThat(AiProperties.off().environment()).isEqualTo("Development");
    }

    // ---- nothing secret in the logs
    @Test
    void theKeyTheTokenThePromptAndTheReplyNeverAppearInLogOutput() throws Exception {
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        var root = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger("com.c360");
        var before = root.getLevel();
        root.setLevel(Level.TRACE);
        root.addAppender(appender);
        try {
            var calls = new AtomicInteger();
            var base = start(ex -> {
                switch (calls.incrementAndGet()) {
                    case 1 -> reply(ex, 200, ok(BODY_TEXT));
                    case 2 -> reply(ex, 401, "{\"message\":\"" + BODY_TEXT + "\"}");
                    default -> reply(ex, 200, "{\"error\":\"" + BODY_TEXT + "\",\"access_token\":null}");
                }
            });
            var a = advisor(base, 2000);
            a.advise("t1", PROMPT);
            assertThatThrownBy(() -> a.advise("t1", PROMPT)).isInstanceOf(AdvisorException.class);
            var source = new QuickMlTokenSource(ZohoHttp.client(RestClient.builder(), base, 1000, 2000), "cid", SECRET, REFRESH, Clock.systemUTC());
            assertThatThrownBy(source::get).isInstanceOf(AdvisorException.class);
        } finally {
            root.detachAppender(appender);
            root.setLevel(before);
        }
        assertThat(appender.list).as("the calls do log something").isNotEmpty();
        for (var event : appender.list) {
            var text = new StringBuilder(event.getFormattedMessage());
            if (event.getThrowableProxy() instanceof ThrowableProxy tp) {
                text.append(tp.getThrowable().getMessage());
                for (var c = tp.getThrowable().getCause(); c != null; c = c.getCause()) text.append(c.getMessage());
            }
            for (var s : List.of(KEY, ORG, TOKEN, PROMPT, BODY_TEXT, SECRET, REFRESH)) {
                assertThat(text.toString()).as(event.getLoggerName()).doesNotContain(s);
            }
        }
        assertThat(appender.list).anySatisfy(e -> assertThat(e.getFormattedMessage()).contains("tenant=t1").containsPattern("latencyMs=\\d+"));
    }
}
