package io.phasetwo.keycloak.transactional.provider.conapps;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import lombok.extern.jbosslog.JBossLog;
import org.keycloak.broker.provider.util.SimpleHttp;
import org.keycloak.models.KeycloakSession;

/**
 * Caches the {@code client_credentials} access tokens the conapps connector needs.
 *
 * <p>The platform mints short-lived tokens — five minutes at the time of writing — while the
 * client id and secret behind them are long-lived. Fetching a fresh token for every single mail
 * would put an extra round trip on the password-reset path, which is the one path where latency is
 * most visible to a user waiting on a link.
 *
 * <p>Lives on the <em>factory</em>, not the provider: Keycloak keeps one factory instance per
 * server and creates a provider per session, so a cache on the provider would never see a second
 * hit. Keyed by {@code tokenUrl|clientId} so several realms pointing at different workspaces —
 * or at different platform installations — never share a token.
 */
@JBossLog
public class ConappsTokenCache {

  /**
   * Safety margin subtracted from the token's lifetime. A token that expires while it is in
   * flight would surface as a 401 on a mail the user is waiting for; thirty seconds is the same
   * margin the platform's own SDK examples use.
   */
  static final long EXPIRY_MARGIN_MS = 30_000L;

  private final Map<String, CachedToken> tokens = new ConcurrentHashMap<>();

  /** Returns a usable access token, fetching one only when the cached one is gone or stale. */
  public String token(KeycloakSession session, ConappsConfig config) throws Exception {
    String key = cacheKey(config);
    CachedToken cached = tokens.get(key);
    if (cached != null && cached.isValid()) {
      return cached.accessToken();
    }

    CachedToken fresh = fetch(session, config);
    tokens.put(key, fresh);
    return fresh.accessToken();
  }

  /**
   * Drops the cached token for this configuration.
   *
   * <p>Called after a 401 from the gateway. Clocks drift and secrets get rotated; a single retry
   * with a freshly minted token turns both into a non-event, while retrying forever would turn a
   * revoked integration into a request loop.
   */
  public void invalidate(ConappsConfig config) {
    tokens.remove(cacheKey(config));
  }

  private static String cacheKey(ConappsConfig config) {
    return config.tokenUrl() + "|" + config.clientId();
  }

  private CachedToken fetch(KeycloakSession session, ConappsConfig config) throws Exception {
    SimpleHttp.Response response =
        SimpleHttp.doPost(config.tokenUrl(), session)
            .param("grant_type", "client_credentials")
            .param("client_id", config.clientId())
            .param("client_secret", config.clientSecret())
            .asResponse();

    int status = response.getStatus();
    if (status < 200 || status >= 300) {
      // The body is included deliberately: `invalid_client` and `unauthorized_client` are the two
      // things an operator gets wrong here, and they are indistinguishable from the status alone.
      throw new RuntimeException(
          "conapps token endpoint returned " + status + ": " + response.asString());
    }

    JsonNode body = response.asJson();
    JsonNode accessToken = body.get("access_token");
    if (accessToken == null || accessToken.asText().isBlank()) {
      throw new RuntimeException("conapps token endpoint returned no access_token");
    }

    long expiresInSeconds = body.hasNonNull("expires_in") ? body.get("expires_in").asLong() : 60L;
    long expiresAt =
        System.currentTimeMillis() + Math.max(0L, expiresInSeconds * 1000L - EXPIRY_MARGIN_MS);

    log.debugf("conapps: obtained access token, valid for %ds", expiresInSeconds);
    return new CachedToken(accessToken.asText(), expiresAt);
  }

  record CachedToken(String accessToken, long expiresAtMillis) {
    boolean isValid() {
      return System.currentTimeMillis() < expiresAtMillis;
    }
  }
}
