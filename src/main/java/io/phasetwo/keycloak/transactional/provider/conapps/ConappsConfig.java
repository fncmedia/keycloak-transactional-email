package io.phasetwo.keycloak.transactional.provider.conapps;

import io.phasetwo.keycloak.transactional.template.TransactionalEmailTemplateProvider;
import org.keycloak.models.RealmModel;

/**
 * The five realm attributes the conapps connector needs, read once per send.
 *
 * <p>All of them are required. There is no sensible default for any: the gateway host differs per
 * installation, the workspace is the whole point of the routing, and the credentials belong to an
 * ApiIntegration a workspace admin created by hand.
 */
public record ConappsConfig(
    String baseUrl, String workspaceId, String tokenUrl, String clientId, String clientSecret) {

  public static final String CONFIG_BASE_URL =
      TransactionalEmailTemplateProvider.CONFIG_PREFIX + ".conapps.base-url";
  public static final String CONFIG_WORKSPACE_ID =
      TransactionalEmailTemplateProvider.CONFIG_PREFIX + ".conapps.workspace-id";
  public static final String CONFIG_TOKEN_URL =
      TransactionalEmailTemplateProvider.CONFIG_PREFIX + ".conapps.token-url";
  public static final String CONFIG_CLIENT_ID =
      TransactionalEmailTemplateProvider.CONFIG_PREFIX + ".conapps.client-id";

  /**
   * Ends in {@code secret} on purpose: {@code TransactionalEmailResource} masks any config key
   * whose name ends in {@code api-key}, {@code api-token} or {@code secret}, so this value is
   * never echoed back by {@code GET /config}.
   */
  public static final String CONFIG_CLIENT_SECRET =
      TransactionalEmailTemplateProvider.CONFIG_PREFIX + ".conapps.client-secret";

  /** Reads the configuration from the realm, failing loudly on the first missing attribute. */
  public static ConappsConfig from(RealmModel realm) {
    return new ConappsConfig(
        stripTrailingSlash(require(realm, CONFIG_BASE_URL)),
        require(realm, CONFIG_WORKSPACE_ID),
        require(realm, CONFIG_TOKEN_URL),
        require(realm, CONFIG_CLIENT_ID),
        require(realm, CONFIG_CLIENT_SECRET));
  }

  /** Send endpoint of the messaging service, reached through the platform's API gateway. */
  public String sendUrl() {
    return baseUrl + "/api/v1/workspaces/" + workspaceId + "/services/messaging/transactional/send";
  }

  private static String require(RealmModel realm, String key) {
    String value = realm.getAttribute(key);
    if (value == null || value.isBlank()) {
      throw new IllegalStateException("conapps connector not configured. Set realm attribute: " + key);
    }
    return value;
  }

  private static String stripTrailingSlash(String url) {
    return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
  }
}
