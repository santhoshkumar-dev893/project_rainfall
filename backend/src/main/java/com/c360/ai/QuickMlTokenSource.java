package com.c360.ai;

import com.c360.ai.AdvisorException.Kind;
import java.net.SocketTimeoutException;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

/**
 * Exchanges a Self Client refresh token (for the QuickML scope) for short-lived access tokens at the Zoho
 * accounts server, like ZohoTokenService does for CRM, and caches the token until shortly before it expires.
 * Kept apart from the CRM token service so the AI scope and its secrets never mix with the CRM ones.
 * Nothing secret is logged and no exception carries the response body.
 */
public class QuickMlTokenSource implements Supplier<String> {
    private static final Logger log = LoggerFactory.getLogger(QuickMlTokenSource.class);
    /** A token this close to expiring is replaced, so a call never starts with a token about to lapse. */
    private static final long MARGIN_SECONDS = 60;

    private final RestClient http;
    private final String clientId;
    private final String clientSecret;
    private final String refreshToken;
    private final Clock clock;
    private String accessToken;
    private Instant expiresAt = Instant.EPOCH;

    public QuickMlTokenSource(RestClient http, String clientId, String clientSecret, String refreshToken, Clock clock) {
        this.http = http; this.clientId = clientId; this.clientSecret = clientSecret; this.refreshToken = refreshToken;
        this.clock = clock;
    }

    @Override
    public synchronized String get() {
        if (accessToken == null || clock.instant().isAfter(expiresAt.minusSeconds(MARGIN_SECONDS))) refresh();
        return accessToken;
    }

    @SuppressWarnings("unchecked")
    private void refresh() {
        var form = new LinkedMultiValueMap<String, String>();
        form.add("grant_type", "refresh_token");
        form.add("client_id", clientId);
        form.add("client_secret", clientSecret);
        form.add("refresh_token", refreshToken);
        Map<String, Object> body;
        try {
            body = http.post().uri("/oauth/v2/token").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .body(form).retrieve().body(Map.class);
        } catch (RestClientResponseException e) {
            // Only the status class: the body and the message can echo what was sent.
            var kind = e.getStatusCode().is4xxClientError() ? Kind.AUTH : Kind.HTTP;
            log.warn("ai.token failed kind={}", kind);
            throw new AdvisorException(kind, "The QuickML token exchange was refused.", null);
        } catch (RuntimeException e) {
            var kind = timedOut(e) ? Kind.TIMEOUT : Kind.HTTP;
            log.warn("ai.token failed kind={}", kind);
            throw new AdvisorException(kind, "The QuickML token exchange could not be reached.", null);
        }
        if (body == null || !(body.get("access_token") instanceof String token) || token.isBlank()) {
            log.warn("ai.token failed kind={}", Kind.AUTH);
            throw new AdvisorException(Kind.AUTH, "The QuickML token exchange returned no access token.", null);
        }
        long ttl = body.get("expires_in") instanceof Number n ? n.longValue() : 3600;
        accessToken = token;
        expiresAt = clock.instant().plusSeconds(ttl);
        log.info("ai.token refreshed ttlSeconds={}", ttl);
    }

    static boolean timedOut(Throwable t) {
        for (var c = t; c != null; c = c.getCause()) if (c instanceof SocketTimeoutException) return true;
        return false;
    }
}
