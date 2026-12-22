package com.c360.ai;

import com.c360.ai.AdvisorException.Kind;
import java.net.URI;
import java.util.Map;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Calls one Catalyst QuickML LLM Serving endpoint (GLM-4.7-Flash) over REST. One POST with the prompt, nothing
 * else: the system instructions, temperature and token limit are fixed in the endpoint's saved configuration.
 * The URL comes from configuration (https only, checked by {@link com.c360.config.AiProperties}), is never built
 * from a request, and redirects are never followed (a POST is not redirected by the JDK client).
 *
 * <p>Logging is limited to tenant, sizes, latency and error kind. The prompt, the key, the token and the reply
 * body are never logged, and no exception message carries them.
 */
public final class QuickMlAdvisor implements LayoutAdvisor {
    private static final Logger log = LoggerFactory.getLogger(QuickMlAdvisor.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** More than this is not a layout suggestion; it is not read any further. */
    static final int MAX_REPLY_BYTES = 256_000;

    private final RestClient http;
    private final URI url;
    private final String endpointKey;
    private final String catalystOrg;
    private final String environment;
    private final Supplier<String> accessToken;

    public QuickMlAdvisor(RestClient http, URI url, String endpointKey, String catalystOrg, String environment,
                          Supplier<String> accessToken) {
        this.http = http; this.url = url; this.endpointKey = endpointKey; this.catalystOrg = catalystOrg;
        this.environment = environment; this.accessToken = accessToken;
    }

    @Override public String status() { return "on"; }

    private record Raw(int status, byte[] body, boolean tooLarge) {}

    @Override
    public Reply advise(String tenant, String prompt) {
        long start = System.nanoTime();
        try {
            var token = accessToken.get();
            Raw raw = http.post().uri(url)
                    .contentType(MediaType.APPLICATION_JSON).accept(MediaType.APPLICATION_JSON)
                    .header("Authorization", "Zoho-oauthtoken " + token)
                    .header("Environment", environment)
                    .header("x-quickml-endpoint-key", endpointKey)
                    .header("CATALYST-ORG", catalystOrg)
                    .body(Map.of("prompt", prompt))
                    .exchange((req, res) -> {
                        var in = res.getBody();
                        var bytes = in.readNBytes(MAX_REPLY_BYTES + 1);
                        return new Raw(res.getStatusCode().value(), bytes, bytes.length > MAX_REPLY_BYTES);
                    });
            var reply = parse(raw);
            log.info("ai.call tenant={} promptChars={} replyChars={} latencyMs={}", tenant, prompt.length(),
                    reply.text().length(), millis(start));
            return reply;
        } catch (AdvisorException e) {
            log.warn("ai.call failed tenant={} kind={} latencyMs={}", tenant, e.kind(), millis(start));
            throw e;
        } catch (RuntimeException e) {
            var kind = QuickMlTokenSource.timedOut(e) ? Kind.TIMEOUT : Kind.HTTP;
            log.warn("ai.call failed tenant={} kind={} latencyMs={}", tenant, kind, millis(start));
            // No cause attached: a client exception message can repeat the URL or the response body.
            throw new AdvisorException(kind, "The QuickML call failed.", null);
        }
    }

    /** data[0].data is the model's text; usage holds the token counts. Anything else is a bad reply. */
    private static Reply parse(Raw raw) {
        if (raw.status() == 401 || raw.status() == 403) throw new AdvisorException(Kind.AUTH, "QuickML refused the credentials.", null);
        if (raw.status() < 200 || raw.status() > 299) throw new AdvisorException(Kind.HTTP, "QuickML answered with status " + raw.status() + ".", null);
        if (raw.tooLarge()) throw new AdvisorException(Kind.BAD_REPLY, "The QuickML reply was too large.", null);
        JsonNode tree;
        try {
            tree = JSON.readTree(raw.body());
        } catch (RuntimeException e) {
            throw new AdvisorException(Kind.BAD_REPLY, "The QuickML reply was not JSON.", null);
        }
        var text = tree.path("data").path(0).path("data");
        if (!text.isString() || text.asString().isBlank()) {
            throw new AdvisorException(Kind.BAD_REPLY, "The QuickML reply had no text at data[0].data.", null);
        }
        Map<String, Object> usage = tree.path("usage").isObject()
                ? JSON.convertValue(tree.path("usage"), new tools.jackson.core.type.TypeReference<Map<String, Object>>() {})
                : Map.of();
        return new Reply(text.asString(), usage);
    }

    private static long millis(long startNanos) { return (System.nanoTime() - startNanos) / 1_000_000; }
}
