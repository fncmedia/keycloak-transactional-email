package io.phasetwo.keycloak.transactional.provider.conapps;

import com.google.auto.service.AutoService;
import io.phasetwo.keycloak.transactional.spi.TransactionalEmailProvider;
import io.phasetwo.keycloak.transactional.spi.TransactionalEmailProviderFactory;
import org.keycloak.Config;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;

@AutoService(TransactionalEmailProviderFactory.class)
public class ConappsEmailProviderFactory implements TransactionalEmailProviderFactory {

  public static final String PROVIDER_ID = "conapps";

  /**
   * Held here rather than on the provider: Keycloak keeps one factory per server and builds a
   * provider per session, so a cache on the provider would be thrown away before its second use.
   */
  private final ConappsTokenCache tokens = new ConappsTokenCache();

  @Override
  public TransactionalEmailProvider create(KeycloakSession session) {
    return new ConappsEmailProvider(session, tokens);
  }

  @Override
  public void init(Config.Scope config) {}

  @Override
  public void postInit(KeycloakSessionFactory factory) {}

  @Override
  public void close() {}

  @Override
  public String getId() {
    return PROVIDER_ID;
  }
}
