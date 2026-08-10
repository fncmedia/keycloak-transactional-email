package io.phasetwo.keycloak.transactional.provider.conapps;

import com.fasterxml.jackson.databind.JsonNode;
import io.phasetwo.keycloak.transactional.spi.TransactionalEmailProvider;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import lombok.extern.jbosslog.JBossLog;
import org.keycloak.broker.provider.util.SimpleHttp;
import org.keycloak.models.KeycloakSession;

/**
 * Sends Keycloak emails through the conapps platform's messaging service.
 *
 * <p>Required realm attributes:
 *
 * <ul>
 *   <li>{@code _providerConfig.ext-email-template.conapps.base-url} — the platform API gateway,
 *       e.g. {@code https://api.conapps.net}
 *   <li>{@code _providerConfig.ext-email-template.conapps.workspace-id} — the target workspace
 *   <li>{@code _providerConfig.ext-email-template.conapps.token-url} — the token endpoint of the
 *       platform realm
 *   <li>{@code _providerConfig.ext-email-template.conapps.client-id} — ApiIntegration client
 *   <li>{@code _providerConfig.ext-email-template.conapps.client-secret} — its secret (masked in
 *       {@code GET /config})
 * </ul>
 *
 * <p><b>Template identity.</b> Unlike every other provider here, the value stored in {@code
 * _providerConfig.ext-email-template.template.<name>} is not a provider-generated id but the
 * <em>name</em> of a messaging template — for instance {@code keycloak-password-reset}. That is
 * deliberate: the platform's tier promotion copies templates between workspaces by name, so a
 * realm configured against a name keeps working after a DEV→PROD promotion, while a configuration
 * pointing at a database id would silently point at nothing.
 *
 * <p><b>The sender is not sent along.</b> {@code fromEmail} and {@code fromName} from the realm's
 * SMTP settings are ignored; the platform uses the sending identity configured for the workspace.
 * This is the most visible difference from the other providers, and it is the point: a realm must
 * not be able to assert a sender address the platform never verified.
 *
 * <p><b>Failures are loud.</b> Anything other than an accepted mail throws, and the caller wraps
 * it in an {@code EmailException}. A silently swallowed password-reset mail is worse than a
 * visible error — the user would sit and wait for a link that is never coming.
 */
@JBossLog
public class ConappsEmailProvider implements TransactionalEmailProvider {

  /** Reserved key: pulled out of the template data and sent as the recipient's language. */
  static final String LOCALE_KEY = "locale";

  private final KeycloakSession session;
  private final ConappsTokenCache tokens;

  public ConappsEmailProvider(KeycloakSession session, ConappsTokenCache tokens) {
    this.session = session;
    this.tokens = tokens;
  }

  @Override
  public void send(
      String templateName,
      Map<String, Object> templateData,
      String toEmail,
      String toName,
      String fromEmail,
      String fromName)
      throws Exception {

    ConappsConfig config = ConappsConfig.from(session.getContext().getRealm());
    Map<String, Object> payload = buildPayload(templateName, templateData, toEmail);

    SimpleHttp.Response response = post(config, payload);
    int status = response.getStatus();

    // One retry, and only on 401: the token may have expired between minting and use, or the
    // secret may have been rotated. Anything else is a real answer and is reported as one.
    if (status == 401) {
      log.debugf("conapps rejected the access token; retrying once with a fresh one");
      tokens.invalidate(config);
      response = post(config, payload);
      status = response.getStatus();
    }

    String body = response.asString();
    if (status < 200 || status >= 300) {
      throw new RuntimeException(
          "conapps messaging returned " + status + " for template '" + templateName + "': " + body);
    }

    // A 200 does not automatically mean the mail went out: a suppressed address is a correct
    // request whose message did not arrive. For a Keycloak email that is still a failure — the
    // user will never get their link — so it is surfaced rather than logged away.
    JsonNode json = parse(body);
    if (json != null && json.hasNonNull("sent") && !json.get("sent").asBoolean()) {
      String reason = json.hasNonNull("reason") ? json.get("reason").asText() : "unknown";
      throw new RuntimeException(
          "conapps messaging did not send the mail to " + toEmail + " (reason: " + reason + ")");
    }

    log.infof("conapps accepted email to %s via template '%s'", toEmail, templateName);
  }

  private SimpleHttp.Response post(ConappsConfig config, Map<String, Object> payload)
      throws Exception {
    return SimpleHttp.doPost(config.sendUrl(), session)
        .header("Authorization", "Bearer " + tokens.token(session, config))
        .json(payload)
        .asResponse();
  }

  private Map<String, Object> buildPayload(
      String templateName, Map<String, Object> templateData, String toEmail) {

    Map<String, Object> payload = new HashMap<>();
    payload.put("templateName", templateName);
    payload.put("to", toEmail);

    // Every value as a string: the messaging service substitutes `{{token}}` textually, and a
    // number left as a number would arrive as one anyway — being explicit keeps the wire shape
    // stable when Keycloak adds a variable of a type nobody anticipated.
    Map<String, String> variables = new LinkedHashMap<>();
    templateData.forEach(
        (key, value) -> {
          if (value != null) variables.put(key, String.valueOf(value));
        });

    // The recipient's language selects the template's locale on the platform side. It stays in
    // `variables` as well, so a template may still print it.
    String locale = variables.get(LOCALE_KEY);
    if (locale != null && !locale.isBlank()) {
      payload.put(LOCALE_KEY, locale);
    }

    if (!variables.isEmpty()) {
      payload.put("variables", variables);
    }

    // No `idempotencyKey` on purpose. Two password-reset requests a minute apart are two genuine
    // intents, and a key derived from the recipient would collapse them into one — the second
    // user click would answer "already sent" and hand back a link that is no longer valid.
    return payload;
  }

  private JsonNode parse(String body) {
    try {
      return JsonMapperHolder.MAPPER.readTree(body);
    } catch (Exception e) {
      // A non-JSON 2xx is odd but not a reason to fail a mail the platform accepted.
      log.warnf("conapps returned a non-JSON success body: %s", body);
      return null;
    }
  }

  /** Lazily initialised, because a mapper per send would be wasteful and per class is enough. */
  private static final class JsonMapperHolder {
    static final com.fasterxml.jackson.databind.ObjectMapper MAPPER =
        new com.fasterxml.jackson.databind.ObjectMapper();
  }

  @Override
  public void close() {}
}
