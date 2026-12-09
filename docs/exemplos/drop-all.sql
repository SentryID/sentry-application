-- Apaga todas as tabelas do Sentry. APAGA TODOS OS DADOS: só para ambiente local.
-- Para recriar, rode em seguida sentry-api/src/main/resources/db/schema.sql.

DROP TABLE IF EXISTS
    spring_session_attributes,
    spring_session,
    oauth2_rotated_refresh_tokens,
    oauth2_authorization_consent,
    oauth2_authorization,
    system_redirect_uris,
    role_users,
    role_actions,
    roles,
    actions,
    access_logs,
    systems,
    password_tokens,
    users,
    organizations,
    mfa_tokens,
    flyway_schema_history;
