# Escopos (`scope`)

O `scope` é a lista do que o sistema está pedindo **neste login**. Cada escopo libera uma coisa específica no token ou
na resposta: o que o sistema não pede, não recebe.

## O que cada escopo libera

| Escopo | O que libera | Sem ele |
| --- | --- | --- |
| `openid` | O login vira OIDC: emite o `id_token` e libera o `/userinfo` | Sem `id_token`; o `/userinfo` responde `403 insufficient_scope` |
| `profile` | `name` e `preferred_username` no `id_token` e no `/userinfo` | Só se sabe o `sub` (uuid), não o nome |
| `email` | `email` no `id_token` e no `/userinfo` | Sem e-mail |
| `offline_access` | Emite o `refresh_token` (RN-F1-06.1) | Depois de 15 minutos o usuário precisa logar de novo |
| `roles` | Claim `roles` no access token e no `/userinfo` (F2-06) | O token não diz os papéis do usuário |

Se o login direto não mandar `scope`, o Sentry usa `openid profile`.

## Por que existe

1. **Cada sistema recebe só o que precisa.** É o princípio do menor privilégio e conversa com a LGPD (minimização de
   dados): o mesmo usuário entra em vários sistemas, e nem todos precisam do e-mail dele ou de um refresh token.
2. **Refresh token é risco.** Ele vale até 90 dias; se vazar, alguém mantém a sessão por muito tempo. Por isso só sai
   quando o sistema pede `offline_access` explicitamente.
3. **Existem dois limites:**
   - **o teto, no cadastro** (`systems.scopes`): o que aquele sistema **pode** pedir, controlado pelo administrador
     do Sentry;
   - **o pedido, em cada login** (`scope`): o que o sistema **quer agora**, que precisa caber no teto. Se passar,
     a resposta é `400 invalid_scope`.
4. **Fica registrado.** O que foi concedido vai no claim `scope` do access token e no campo `scope` da resposta. Uma
   API que recebe o token consegue conferir, por exemplo, se ele foi emitido com `roles` antes de confiar na ausência
   desse claim.

Em provedores públicos ("Entrar com Google"), o escopo também aparece numa tela de consentimento ("este app quer ver
seu e-mail"). No Sentry essa tela está desligada (`requireAuthorizationConsent(false)`), porque os sistemas são da
própria organização: o escopo funciona só como controle técnico.

```mermaid
flowchart LR
    C["Cadastro<br/>systems.scopes<br/>(teto)"] --> V{"Pedido cabe<br/>no teto?"}
    P["Login<br/>scope<br/>(pedido)"] --> V
    V -- não --> E["400 invalid_scope"]
    V -- sim --> A["Escopos concedidos<br/>gravados na autorização"]
    A --> T["Tokens e /userinfo<br/>liberam claims por escopo"]
```

## Onde está no código

O escopo passa por quatro etapas, na ordem de um login.

### 1. O teto: cadastro do sistema

- [`SystemService.ALLOWED_SCOPES`](../sentry-api/src/main/java/dev/sentry/api/domain/system/api/SystemService.java):
  os escopos que o Sentry conhece.
- `SystemService.validateScopes`: recusa no cadastro ou na edição um escopo fora dessa lista ("Escopo não permitido:
  ..."). O que passa fica gravado em `systems.scopes`.
- [`SystemRegisteredClientRepository`](../sentry-auth/src/main/java/dev/sentry/auth/oauth/SystemRegisteredClientRepository.java):
  transforma a coluna `systems.scopes` nos escopos do cliente OAuth (`client.getScopes()`).

### 2. O pedido: a chamada do `/api/v1/auth/login`

- [`LoginRest.LoginRequest`](../sentry-auth/src/main/java/dev/sentry/auth/login/LoginRest.java): o campo `scope`.
- [`LoginService.requestedScopes`](../sentry-auth/src/main/java/dev/sentry/auth/login/LoginService.java): quebra a
  string por espaço; vazia, usa `DEFAULT_SCOPE = "openid profile"`.
- `LoginService.authenticateAndIssue`: `client.getScopes().containsAll(scopes)` compara o pedido com o teto e, se
  não couber, lança `400 invalid_scope`.
- `LoginService.issueTokens`: grava os escopos aprovados na autorização e os passa ao gerador de tokens
  (`authorizedScopes(scopes)`). Daqui em diante, todo o resto lê os escopos dali.

### 3. O efeito: o que cada escopo libera

| Escopo | Onde é decidido |
| --- | --- |
| `openid` | `LoginService.issueTokens`: só gera o `id_token` com `scopes.contains("openid")` |
| `offline_access` | [`AuthorizationServerConfiguration`](../sentry-auth/src/main/java/dev/sentry/auth/oauth/AuthorizationServerConfiguration.java): o gerador de refresh token devolve `null` sem ele |
| `roles` | [`TokenClaimsCustomizer`](../sentry-auth/src/main/java/dev/sentry/auth/oauth/TokenClaimsCustomizer.java): claim `roles` (ou `roles_overflow`) no access token |
| `profile` | `TokenClaimsCustomizer`: `name` e `preferred_username` no `id_token` |
| `email` | `TokenClaimsCustomizer`: `email` no `id_token` |

O `/userinfo` repete as mesmas decisões em
[`UserInfoMapper`](../sentry-auth/src/main/java/dev/sentry/auth/oauth/UserInfoMapper.java), lendo os escopos do access
token recebido (`context.getAccessToken().getScopes()`).

Recusar o `/userinfo` com `403 insufficient_scope` quando o token não tem `openid` não está no código do Sentry: é o
próprio Spring Authorization Server (teste `UserInfoTest.tokenWithoutOpenidIsInsufficientScope`).

### 4. A resposta e a descoberta

- `LoginService.issueTokens`: devolve os escopos concedidos no campo `scope` da resposta; o gerador de tokens os
  coloca também no claim `scope` do access token.
- `AuthorizationServerConfiguration.supportedScopes`: publica o `ALLOWED_SCOPES` em `scopes_supported` no
  `/.well-known/openid-configuration`, que é como um sistema descobre o que pode pedir (RN-F2-06.1).

### E no fluxo PKCE?

Pela tela de login, o pedido vem no parâmetro `scope` da URL `/oauth2/authorize`, e as etapas 2 e 4 são feitas pelo
Spring Authorization Server (inclusive o `invalid_scope`). A etapa 3 é exatamente o mesmo código.

## Testes que cobrem

| Comportamento | Teste |
| --- | --- |
| Escopo fora da lista recusado no cadastro | `SystemServiceTest.saveRejectsScopeOutsidePhaseOne` |
| `roles` aceito no cadastro | `SystemServiceTest.saveAcceptsRolesScope` |
| `scopes_supported` na descoberta | `AuthorizationServerMetadataTest.discoveryPublishesIssuerEndpointsAndPkceOnly` |
| Sem `email`, sem e-mail no `id_token` | `TokenClaimsTest.idTokenWithoutEmailScopeHasNoEmail` |
| `roles` no token só com o escopo | `TokenClaimsTest.rolesScopeAddsActiveRolesOfThisSystemOnly`, `withoutRolesScopeThereIsNoRolesClaim` |
| Sem `offline_access`, sem refresh token | `RefreshTokenTest.noRefreshTokenWithoutOfflineAccess` |
| `/userinfo` por escopo | `UserInfoTest` |
| `roles` no login direto | `LoginTest.rolesScopeAddsRolesToAccessToken` |

## O que pedir na prática

Peça só o que o sistema usa. Para um portal como o KYROSPORTAL:

- `openid profile`: saber quem é e mostrar o nome;
- `roles`: decidir o que o usuário pode fazer;
- `offline_access`: manter a sessão viva além de 15 minutos sem pedir a senha de novo (típico de portal web);
- `email`: só se o portal realmente usa o e-mail.

Lembre que o escopo precisa estar **também** no cadastro do sistema (`systems.scopes`); senão o login responde
`400 invalid_scope`. O roteiro completo de teste está em [simulacao-login-kyrosportal.md](simulacao-login-kyrosportal.md).
