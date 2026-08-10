package io.phasetwo.keycloak.transactional;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.phasetwo.keycloak.transactional.provider.conapps.ConappsConfig;
import io.phasetwo.keycloak.transactional.provider.conapps.ConappsEmailProvider;
import io.phasetwo.keycloak.transactional.provider.conapps.ConappsTokenCache;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The conapps connector against an in-process mock of both endpoints it talks to — the platform
 * token endpoint and the messaging send endpoint. No container needed.
 */
class ConappsEmailProviderTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  private HttpServer mockServer;
  private int mockPort;

  private final AtomicInteger tokenRequests = new AtomicInteger(0);
  private final AtomicInteger sendRequests = new AtomicInteger(0);
  private final AtomicReference<String> lastSendBody = new AtomicReference<>();
  private final AtomicReference<String> lastSendAuth = new AtomicReference<>();
  private final AtomicReference<String> lastSendPath = new AtomicReference<>();
  private final AtomicReference<String> lastTokenBody = new AtomicReference<>();

  private int tokenStatus = 200;
  private long tokenExpiresIn = 300;
  private int sendStatus = 200;
  private String sendBody = "{\"sent\":true,\"result\":\"delivered\",\"deliveryId\":\"d1\"}";
  /** When > 0, that many send calls answer 401 before the configured status applies. */
  private int failWith401Times = 0;

  @BeforeEach
  void startMockServer() throws IOException {
    mockServer = HttpServer.create(new InetSocketAddress(0), 0);
    mockPort = mockServer.getAddress().getPort();

    mockServer.createContext(
        "/token",
        exchange -> {
          lastTokenBody.set(
              new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
          tokenRequests.incrementAndGet();
          byte[] body =
              ("{\"access_token\":\"tok-"
                      + tokenRequests.get()
                      + "\",\"expires_in\":"
                      + tokenExpiresIn
                      + "}")
                  .getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().add("Content-Type", "application/json");
          exchange.sendResponseHeaders(tokenStatus, body.length);
          exchange.getResponseBody().write(body);
          exchange.getResponseBody().close();
        });

    mockServer.createContext(
        "/api",
        exchange -> {
          lastSendPath.set(exchange.getRequestURI().getPath());
          lastSendAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
          lastSendBody.set(
              new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
          sendRequests.incrementAndGet();

          int status = sendStatus;
          String payload = sendBody;
          if (failWith401Times > 0) {
            failWith401Times--;
            status = 401;
            payload = "{\"message\":\"Unauthorized\"}";
          }

          byte[] body = payload.getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().add("Content-Type", "application/json");
          exchange.sendResponseHeaders(status, body.length);
          exchange.getResponseBody().write(body);
          exchange.getResponseBody().close();
        });

    mockServer.start();
  }

  @AfterEach
  void stopMockServer() {
    mockServer.stop(0);
    tokenRequests.set(0);
    sendRequests.set(0);
    lastSendBody.set(null);
    lastSendAuth.set(null);
    lastSendPath.set(null);
    lastTokenBody.set(null);
    tokenStatus = 200;
    tokenExpiresIn = 300;
    sendStatus = 200;
    sendBody = "{\"sent\":true,\"result\":\"delivered\",\"deliveryId\":\"d1\"}";
    failWith401Times = 0;
  }

  private MockKeycloakSession configuredSession() {
    MockKeycloakSession mock = new MockKeycloakSession();
    mock.setAttribute(ConappsConfig.CONFIG_BASE_URL, "http://localhost:" + mockPort);
    mock.setAttribute(ConappsConfig.CONFIG_WORKSPACE_ID, "ws-1");
    mock.setAttribute(ConappsConfig.CONFIG_TOKEN_URL, "http://localhost:" + mockPort + "/token");
    mock.setAttribute(ConappsConfig.CONFIG_CLIENT_ID, "kc-mailer");
    mock.setAttribute(ConappsConfig.CONFIG_CLIENT_SECRET, "s3cret");
    return mock;
  }

  private ConappsEmailProvider provider(ConappsTokenCache cache) {
    return new ConappsEmailProvider(configuredSession().asSession(), cache);
  }

  private void sendPasswordReset(ConappsEmailProvider provider) throws Exception {
    provider.send(
        "keycloak-password-reset",
        Map.of(
            "link", "https://id.example.test/reset?token=abc",
            "linkExpirationFormatted", "30 minutes",
            "realmName", "conapps",
            "locale", "de"),
        "user@example.test",
        "Test User",
        "noreply@realm.test",
        "Realm");
  }

  @Test
  void send_getsATokenAndPostsToTheWorkspaceEndpoint() throws Exception {
    sendPasswordReset(provider(new ConappsTokenCache()));

    assertThat(tokenRequests.get(), is(1));
    assertThat(sendRequests.get(), is(1));
    assertThat(lastTokenBody.get(), containsString("grant_type=client_credentials"));
    assertThat(lastTokenBody.get(), containsString("client_id=kc-mailer"));
    assertThat(lastSendAuth.get(), is("Bearer tok-1"));
    assertThat(
        lastSendPath.get(),
        is("/api/v1/workspaces/ws-1/services/messaging/transactional/send"));

    JsonNode payload = MAPPER.readTree(lastSendBody.get());
    // The name, not an id: it is what survives a DEV→PROD promotion of the template.
    assertThat(payload.get("templateName").asText(), is("keycloak-password-reset"));
    assertThat(payload.get("to").asText(), is("user@example.test"));
    assertThat(payload.get("locale").asText(), is("de"));
    assertThat(
        payload.get("variables").get("link").asText(),
        is("https://id.example.test/reset?token=abc"));
    assertThat(payload.get("variables").get("linkExpirationFormatted").asText(), is("30 minutes"));
    // The locale stays available to the template as well.
    assertThat(payload.get("variables").get("locale").asText(), is("de"));
  }

  @Test
  void send_neverAssertsASenderTheWorkspaceDidNotConfigure() throws Exception {
    sendPasswordReset(provider(new ConappsTokenCache()));

    JsonNode payload = MAPPER.readTree(lastSendBody.get());
    assertThat(payload.has("from"), is(false));
    assertThat(payload.has("fromAddress"), is(false));
    assertThat(lastSendBody.get(), not(containsString("noreply@realm.test")));
  }

  @Test
  void send_treatsTwoResetsAsTwoIntents() throws Exception {
    // No idempotency key: a user clicking "forgot password" twice wants two links, and the
    // second answer must not be a replay of the first one's — that link may already be spent.
    sendPasswordReset(provider(new ConappsTokenCache()));

    JsonNode payload = MAPPER.readTree(lastSendBody.get());
    assertThat(payload.has("idempotencyKey"), is(false));
  }

  @Test
  void send_reusesTheTokenForTheSecondMail() throws Exception {
    ConappsTokenCache cache = new ConappsTokenCache();
    sendPasswordReset(provider(cache));
    sendPasswordReset(provider(cache));

    // Two mails, two sends, but only one trip to the token endpoint — the point of caching it on
    // the factory rather than the per-session provider.
    assertThat(sendRequests.get(), is(2));
    assertThat(tokenRequests.get(), is(1));
  }

  @Test
  void send_fetchesAFreshTokenOnceTheCachedOneExpired() throws Exception {
    // Shorter than the safety margin, so the first token is stale the moment it is stored.
    tokenExpiresIn = 1;
    ConappsTokenCache cache = new ConappsTokenCache();
    sendPasswordReset(provider(cache));
    sendPasswordReset(provider(cache));

    assertThat(tokenRequests.get(), is(2));
    assertThat(lastSendAuth.get(), is("Bearer tok-2"));
  }

  @Test
  void send_retriesOnceWithAFreshTokenAfterA401() throws Exception {
    failWith401Times = 1;

    sendPasswordReset(provider(new ConappsTokenCache()));

    assertThat(sendRequests.get(), is(2));
    assertThat(tokenRequests.get(), is(2));
    assertThat(lastSendAuth.get(), is("Bearer tok-2"));
  }

  @Test
  void send_givesUpAfterASecond401() {
    failWith401Times = 2;

    RuntimeException err =
        assertThrows(RuntimeException.class, () -> sendPasswordReset(provider(new ConappsTokenCache())));

    assertThat(err.getMessage(), containsString("401"));
    // Two attempts, not a loop: a revoked integration must not turn into a request storm.
    assertThat(sendRequests.get(), is(2));
  }

  @Test
  void send_failsWhenThePlatformAcceptedTheRequestButSentNothing() {
    // A suppressed address is a correct request whose mail did not arrive. For a Keycloak mail
    // that is still a failure — the user will never get their link.
    sendBody = "{\"sent\":false,\"result\":\"suppressed\",\"reason\":\"suppressed\"}";

    RuntimeException err =
        assertThrows(RuntimeException.class, () -> sendPasswordReset(provider(new ConappsTokenCache())));

    assertThat(err.getMessage(), containsString("suppressed"));
  }

  @Test
  void send_surfacesTheServersMessageOnAnError() {
    sendStatus = 422;
    sendBody = "{\"message\":\"Pflicht-Platzhalter fehlt im Template: {{impressum}} (§ 5 TMG).\"}";

    RuntimeException err =
        assertThrows(RuntimeException.class, () -> sendPasswordReset(provider(new ConappsTokenCache())));

    // The operator reads this in the Keycloak log and has to be able to act on it.
    assertThat(err.getMessage(), containsString("422"));
    assertThat(err.getMessage(), containsString("impressum"));
    assertThat(err.getMessage(), containsString("keycloak-password-reset"));
  }

  @Test
  void send_reportsAQuotaRefusalRatherThanSwallowingIt() {
    sendStatus = 403;
    sendBody = "{\"message\":\"Monatliches Versandkontingent erreicht (5000/5000).\"}";

    RuntimeException err =
        assertThrows(RuntimeException.class, () -> sendPasswordReset(provider(new ConappsTokenCache())));

    assertThat(err.getMessage(), containsString("403"));
    assertThat(err.getMessage(), containsString("Versandkontingent"));
  }

  @Test
  void send_namesTheMissingAttributeWhenTheRealmIsNotConfigured() {
    MockKeycloakSession mock = new MockKeycloakSession();
    mock.setAttribute(ConappsConfig.CONFIG_BASE_URL, "http://localhost:" + mockPort);
    ConappsEmailProvider provider =
        new ConappsEmailProvider(mock.asSession(), new ConappsTokenCache());

    IllegalStateException err =
        assertThrows(IllegalStateException.class, () -> sendPasswordReset(provider));

    assertThat(err.getMessage(), containsString(ConappsConfig.CONFIG_WORKSPACE_ID));
    assertThat(sendRequests.get(), is(0));
  }

  @Test
  void send_reportsATokenEndpointFailureAsSuch() {
    tokenStatus = 401;

    RuntimeException err =
        assertThrows(RuntimeException.class, () -> sendPasswordReset(provider(new ConappsTokenCache())));

    assertThat(err.getMessage(), containsString("token endpoint"));
    assertThat(sendRequests.get(), is(0));
  }

  @Test
  void clientSecretKeyIsMaskedByTheConfigResource() {
    // TransactionalEmailResource masks any config key ending in api-key, api-token or secret.
    // Naming the attribute `client-secret` is what puts it behind that mask.
    assertThat(ConappsConfig.CONFIG_CLIENT_SECRET, endsWith("secret"));
  }

  @Test
  void baseUrlToleratesATrailingSlash() throws Exception {
    // Operators paste the gateway URL from a browser bar as often as not; a double slash in the
    // path is a 404 that reads like a missing endpoint.
    MockKeycloakSession mock = configuredSession();
    mock.setAttribute(ConappsConfig.CONFIG_BASE_URL, "http://localhost:" + mockPort + "/");

    sendPasswordReset(new ConappsEmailProvider(mock.asSession(), new ConappsTokenCache()));

    assertThat(
        lastSendPath.get(),
        is("/api/v1/workspaces/ws-1/services/messaging/transactional/send"));
  }
}
