package dev.sentry.auth.oauth;

import dev.sentry.api.domain.access.roleuser.api.RoleUserRepository;
import dev.sentry.api.domain.system.ExternalSystem;
import dev.sentry.api.domain.system.api.SystemRepository;
import dev.sentry.api.domain.user.User;
import dev.sentry.api.domain.user.api.UserRepository;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2ErrorCodes;
import org.springframework.security.oauth2.core.oidc.OidcScopes;
import org.springframework.security.oauth2.core.oidc.endpoint.OidcParameterNames;
import org.springframework.security.oauth2.server.authorization.OAuth2Authorization;
import org.springframework.security.oauth2.server.authorization.OAuth2AuthorizationCode;
import org.springframework.security.oauth2.server.authorization.OAuth2TokenType;
import org.springframework.security.oauth2.server.authorization.token.JwtEncodingContext;
import org.springframework.security.oauth2.server.authorization.token.OAuth2TokenCustomizer;
import org.springframework.stereotype.Component;

/** Claims do access token e do ID token (F1-05), lidos do banco no momento da emissão. */
@Component
public class TokenClaimsCustomizer implements OAuth2TokenCustomizer<JwtEncodingContext> {

    /**
     * Atributo da autorização com o instante do login em segundos, usado quando não há código de autorização. É texto
     * porque o Authorization Server grava os atributos em JSON e só aceita tipos conhecidos.
     */
    public static final String LOGIN_TIME_ATTRIBUTE = "sentry.login_time";

    /** Escopo que libera o claim {@code roles} (RN-F2-06.1). */
    public static final String ROLES_SCOPE = "roles";

    /** Máximo de papéis no access token; acima disso vai {@code roles_overflow} (RN-F2-06.5). */
    static final int MAX_ROLES_IN_TOKEN = 50;

    private static final Logger log = LoggerFactory.getLogger(TokenClaimsCustomizer.class);

    private final UserRepository userRepository;
    private final SystemRepository systemRepository;
    private final RoleUserRepository roleUserRepository;
    private final TokenProperties tokenProperties;

    public TokenClaimsCustomizer(UserRepository userRepository, SystemRepository systemRepository,
            RoleUserRepository roleUserRepository, TokenProperties tokenProperties) {
        this.userRepository = userRepository;
        this.systemRepository = systemRepository;
        this.roleUserRepository = roleUserRepository;
        this.tokenProperties = tokenProperties;
    }

    /**
     * Completa os claims. No access token: {@code typ=at+jwt}, {@code client_id} e {@code org} (RN-F1-05.1, .2). No ID
     * token: {@code name} e {@code preferred_username} com o escopo {@code profile}, {@code email} com o escopo
     * {@code email}, e a vida configurada (RN-F1-05.3, .7). O access token nunca leva e-mail nem ações (RN-F1-05.8,
     * RN-F2-06.6); com o escopo {@code roles}, leva o claim {@code roles} com o {@code system_role} dos papéis ativos
     * do usuário neste sistema, ou {@code roles_overflow: true} se passarem de {@value #MAX_ROLES_IN_TOKEN}
     * (RN-F2-06.2, .5). O ID token nunca leva papéis (RN-F2-06.4). Registra a emissão no log, sem o token
     * (RN-F1-10.7).
     *
     * @param context token em montagem; o {@code sub} já é o {@code uuid} do usuário (RN-F1-05.4)
     * @throws OAuth2AuthenticationException {@code invalid_grant} se o usuário estiver inativo ou excluído, o que
     *     também barra o refresh (RN-F1-06.6); se não tiver papel ativo no sistema, o que vale também para o login por
     *     sessão SSO iniciado por outro sistema (RN-F1-02.5); ou se o refresh passar da vida máxima contada do login
     *     (RN-F1-06.5)
     */
    @Override
    public void customize(JwtEncodingContext context) {
        User user = userRepository.findByUuid(UUID.fromString(context.getPrincipal().getName()));
        if (user == null || !user.getIsActive() || user.getIsDeleted()) {
            throw new OAuth2AuthenticationException(OAuth2ErrorCodes.INVALID_GRANT);
        }
        if (AuthorizationGrantType.REFRESH_TOKEN.equals(context.getAuthorizationGrantType())
                && loginTime(context.getAuthorization()).plus(tokenProperties.refreshTokenMaxTtl()).isBefore(Instant.now())) {
            throw new OAuth2AuthenticationException(OAuth2ErrorCodes.INVALID_GRANT);
        }
        String clientId = context.getRegisteredClient().getClientId();
        ExternalSystem system = systemRepository.findByExternalCode(clientId);
        List<String> roles = roleUserRepository.findActiveSystemRoles(user.getId(), system.getId());
        if (roles.isEmpty()) {
            throw new OAuth2AuthenticationException(OAuth2ErrorCodes.INVALID_GRANT);
        }
        if (OAuth2TokenType.ACCESS_TOKEN.equals(context.getTokenType())) {
            context.getJwsHeader().type("at+jwt");
            context.getClaims().claim("client_id", clientId)
                    .claim("org", system.getOrganization().getUuid().toString());
            if (context.getAuthorizedScopes().contains(ROLES_SCOPE)) {
                if (roles.size() > MAX_ROLES_IN_TOKEN) {
                    context.getClaims().claim("roles_overflow", true);
                } else {
                    context.getClaims().claim("roles", roles);
                }
            }
        } else if (OidcParameterNames.ID_TOKEN.equals(context.getTokenType().getValue())) {
            context.getClaims().claims(claims -> {
                if (context.getAuthorizedScopes().contains(OidcScopes.PROFILE)) {
                    claims.put("name", user.getName());
                    claims.put("preferred_username", user.getUsername());
                }
                if (context.getAuthorizedScopes().contains(OidcScopes.EMAIL)) {
                    claims.put("email", user.getEmail());
                }
                claims.put("exp", ((Instant) claims.get("iat")).plus(tokenProperties.idTokenTtl()));
            });
        }
        log.atInfo()
                .addKeyValue("client_id", clientId)
                .addKeyValue("sub", context.getPrincipal().getName())
                .addKeyValue("grant_type", context.getAuthorizationGrantType().getValue())
                .addKeyValue("token_type", context.getTokenType().getValue())
                .log("Token emitido");
    }

    /**
     * Instante do login que originou a autorização: a emissão do código no fluxo PKCE, ou o atributo
     * {@value #LOGIN_TIME_ATTRIBUTE} gravado pelo login direto (F1-11).
     */
    static Instant loginTime(OAuth2Authorization authorization) {
        String loginTime = authorization.getAttribute(LOGIN_TIME_ATTRIBUTE);
        if (loginTime != null) {
            return Instant.ofEpochSecond(Long.parseLong(loginTime));
        }
        return authorization.getToken(OAuth2AuthorizationCode.class).getToken().getIssuedAt();
    }
}
