# Single sign-on (OpenID Connect)

Status: **approved by the owner in chat** (scope, account mapping, configuration, "SSO only" and
the no-new-dependency rule below). Code: `Oidc.kt` (protocol), `OidcRoutes.kt` (routes, service,
`sso-only` command), `OidcPages.kt` (pages). Tests: `OidcTest.kt` with an in-process fake provider
(`FakeIdp.kt`).

Vectura Garage Server can let people sign in to the **web pages** with an OpenID Connect provider
such as Authentik, Keycloak, Authelia or Pocket ID. It is off until the admin adds a provider.

## What it covers, and what it doesn't

- **Web sign-in only.** Phones keep using app passwords: after a single sign-on, Settings › Connect
  a phone makes the same QR code / app password as before. The sync API and WebDAV are unchanged.
- **Local passwords stay.** The sign-in page shows "Sign in with <name>" next to the password form.
  The admin can turn on **SSO only** (below).
- Signing in with single sign-on **skips this server's two-step sign-in**: the provider asks for its
  own MFA, so set it up there.

## Design

- **Flow:** Authorization Code with PKCE (S256), `state` and `nonce`. Starting a sign-in keeps the
  state, nonce and code verifier in memory for 10 minutes under a random key that goes into the
  `garage_oidc` cookie (HttpOnly, SameSite=Lax so it comes back on the provider's redirect, path
  `/login/oidc`). The callback uses it once: a missing cookie, another state or a second use is
  refused. Failed callbacks are rate-limited per IP.
- **Provider checks:** discovery from `<issuer>/.well-known/openid-configuration`; its `issuer` must
  equal the configured one exactly. Discovery and the JWKS are cached for an hour; an ID token with an
  unknown `kid` refetches the JWKS once (at most once a minute). Issuers and endpoints must be https;
  plain http only for `localhost`/`127.0.0.1`, or with `GARAGE_OIDC_ALLOW_INSECURE=true`.
- **ID token:** signature with a JWKS key; algorithms RS256, PS256 and ES256 only (never `none` or
  HS*), and the key type must fit the algorithm; `iss`, `aud` containing the client ID (and `azp`
  when there are several audiences), `exp`/`iat`/`nbf` with 60 s of skew, and `nonce`.
- **Token endpoint:** `client_secret_basic`, or `client_secret_post` when discovery lists only that.
  A provider with no secret is treated as a public client (PKCE only).
- **Outbound traffic:** only to the configured issuer: discovery, JWKS and the token endpoint, through
  an injectable fetcher (`OidcFetcher`; tests never reach the network). No userinfo call: claims come
  from the ID token.
- **Sessions:** a successful callback makes a new session and CSRF token with the same code as a
  password sign-in. The session cookie is SameSite=Strict, which browsers leave out on the redirect
  chain that started at the provider, so the callback answers with a small page that moves on with a
  same-site refresh (no script) and a Continue link.
- **Logs and pages** never contain the code, tokens or the client secret. The client secret is stored
  in `server.db` like the SMTP password, and is never put back into a form ("leave blank to keep").
- No new dependency: JDK `HttpClient` and crypto, plus kotlinx-serialization-json.

## Accounts

- An identity is the pair **(issuer, subject)**, stored in the `user_identities` table. One identity
  per account and issuer.
- **Never matched by email or username.** An existing account links its provider account itself:
  Settings › Sign-in & security › Single sign-on › **Link** (the flow is bound to the signed-in
  account). **Unlink** is refused when it would lock the person out (no other enabled provider and
  either SSO only is on or the account has no password).
- **Create accounts for new users** (per provider, off by default): the first sign-in of an unknown
  identity creates an active member account with its own private garage, like any new account. The
  username comes from `preferred_username`, else the email's local part, cut to the usual rules and
  made unique with a number; the display name from `name`. These accounts have no password; the admin
  can give them one with `garage-server reset-password <username>`.
- **Admin group** (per provider, optional): the claim (default `groups`; a dot reaches inside objects,
  e.g. Keycloak's `realm_access.roles`) and the group value. Members become admins at each sign-in.
  **Leaving the group removes admin at the next sign-in, except for the last admin** (kept, with a
  warning in the log). Changes are in the audit log. With no admin group set, admins are managed on the
  server only. Note that this also applies to the setup account once it links a provider with an admin
  group: put yourself in the group, or leave the admin group empty.
- **Also add new accounts to** (per provider, optional, Settings only): a household garage the admin
  who sets it owns, with the role viewer (default) or editor, never owner. Accounts the provider creates
  join it at once (audit `member_added`); they still get their own private garage. The setting is
  ignored, with a note on the provider card, once that household is gone or that admin no longer owns it.
- **Invite links** (Settings › People): `/invite` shows **Continue with <provider>** for every enabled
  provider (only those buttons when SSO only is on). The invite is checked again and used only in the
  callback, after the ID token is verified, and works even when the provider doesn't create accounts:
  the invite is the admin's permission for that one person. A new identity gets the invite's reserved
  username (else one from `preferred_username`, never a name another open invite reserves), no
  password, and the invite's household and role. An identity that already has an account gets no second
  one: the page names the account and the invite stays unused.
- **Deleted accounts**: deleting an account in Settings › People can block its identities from making
  a new account (`blocked_identities`); the callback refuses them, including on invites.
- Disabled or pending accounts are refused with the same message as any other failure.

## Configuration

Settings › Server › **Single sign-on (OIDC)** (admin): add several providers (name on the button,
issuer URL, client ID, client secret, scopes (default `openid profile email`), "create accounts",
groups claim, admin group, enabled). **Check** fetches discovery and the keys now and reports what
the provider says (e.g. an issuer that differs by a trailing slash).

The page shows the exact **redirect URI** to register: `<base>/login/oidc/<id>/callback`, where
`<id>` comes from the name when the provider is added and never changes. `<base>` is
`GARAGE_BASE_URL`; set it (behind a reverse proxy the forwarded headers are already honored, but the
setting keeps the URI stable).

One provider can also come from environment variables (Docker, TrueNAS, Unraid); it is shown
read-only in Settings:

| Variable | Default | Meaning |
|---|---|---|
| `GARAGE_OIDC_ISSUER` | (none) | Issuer URL. With `GARAGE_OIDC_CLIENT_ID` it turns the provider on. |
| `GARAGE_OIDC_CLIENT_ID` | (none) | Client ID. |
| `GARAGE_OIDC_CLIENT_SECRET` | (none) | Client secret (empty: public client). |
| `GARAGE_OIDC_NAME` | `SSO` | Button label: "Sign in with <name>". |
| `GARAGE_OIDC_ID` | `sso` | Id in the redirect URI: `<base>/login/oidc/<id>/callback`. |
| `GARAGE_OIDC_SCOPES` | `openid profile email` | Scopes to request. |
| `GARAGE_OIDC_AUTO_CREATE` | `false` | Create accounts for new users. |
| `GARAGE_OIDC_ADMIN_GROUP` | (none) | Group whose members are admins. |
| `GARAGE_OIDC_GROUPS_CLAIM` | `groups` | Claim holding the groups. |
| `GARAGE_OIDC_ALLOW_INSECURE` | `false` | Allow plain-http issuers on any host (testing only). |

### SSO only

Settings › Server › Single sign-on › **SSO only** hides the password form and makes password
sign-in (and "Forgot password?" with a recovery code) refuse. It can only be turned on by an admin
whose own account is linked to an enabled provider, and provider changes that would leave that admin
without a way in are refused while it's on. If no provider is enabled, password sign-in comes back on
its own. Break-glass, from the server's shell:

```sh
garage-server sso-only off              # password sign-in works again
garage-server reset-password <username> # a one-time link; with SSO only on it signs in directly
```

## Provider setup

### Authentik

1. **Applications › Providers › Create › OAuth2/OpenID Provider.**
   - Authorization flow: the default explicit or implicit consent flow.
   - **Client type: Confidential.** Copy the client ID and secret.
   - **Redirect URIs:** strict, the URI shown in Settings, e.g.
     `https://garage.example.com/login/oidc/authentik/callback`.
   - **Signing key:** pick a certificate (e.g. *authentik Self-signed Certificate*). Without one,
     Authentik signs with HS256, which this server refuses.
   - Scopes: the default `openid`, `email` and `profile` mappings. Authentik's default `profile`
     mapping already includes a `groups` claim with the user's group names; keep *Include claims in
     id_token* on. For something else, add a property mapping that returns e.g.
     `{"groups": [g.name for g in request.user.ak_groups.all()]}`.
2. **Applications › Create**, slug e.g. `garage`, with that provider. Bind users or groups if only
   some people may use it.
3. In Vectura Garage Server: Settings › Server › Single sign-on › **Add provider**, name `Authentik`,
   issuer `https://auth.example.com/application/o/garage/` (with the trailing slash, as Authentik
   shows it under *OpenID Configuration Issuer*), client ID and secret. Optional: admin group, e.g.
   `garage-admins`. Save, then **Check**.
4. Sign in with your password, open Settings › Sign-in & security and **Link** your Authentik account.

### Keycloak

- Clients › Create client: OpenID Connect, **Client authentication on**, Standard flow only. Valid
  redirect URIs: the URI from Settings. Advanced › *Proof Key for Code Exchange Code Challenge Method*:
  S256.
- Issuer: `https://kc.example.com/realms/<realm>`.
- Groups: Client scopes › `<client>-dedicated` › Add mapper › *Group Membership*, token claim name
  `groups`, *Full group path* off, *Add to ID token* on. Or use realm roles with groups claim
  `realm_access.roles` (make sure the roles mapper adds them to the ID token).

### Authelia

Authelia puts most claims only in userinfo by default; give this client a claims policy that adds them
to the ID token:

```yaml
identity_providers:
  oidc:
    claims_policies:
      garage:
        id_token: ['email', 'preferred_username', 'name', 'groups']
    clients:
      - client_id: 'garage'
        client_name: 'Vectura Garage Server'
        client_secret: '$pbkdf2-sha512$...'  # the hashed secret
        public: false
        authorization_policy: 'two_factor'
        claims_policy: 'garage'
        require_pkce: true
        pkce_challenge_method: 'S256'
        redirect_uris: ['https://garage.example.com/login/oidc/authelia/callback']
        scopes: ['openid', 'profile', 'email', 'groups']
        response_types: ['code']
        grant_types: ['authorization_code']
        token_endpoint_auth_method: 'client_secret_basic'
        id_token_signed_response_alg: 'RS256'
```

Issuer: Authelia's own address, e.g. `https://auth.example.com`. Scopes in Vectura Garage Server:
`openid profile email groups`.

### Pocket ID

- OIDC Clients › Add: callback URL from Settings. Pocket ID can make a public client (PKCE only):
  then leave the client secret empty here.
- Issuer: Pocket ID's address, e.g. `https://id.example.com`. Scopes: `openid profile email groups`
  for the `groups` claim (user groups in Pocket ID).

## Testing

`OidcTest.kt` covers ID token validation (good token; bad signature; wrong iss/aud/azp/nonce;
expired; `none`; HS256 keyed with the public key; key type mismatch; unknown kid then refetch with
the rate limit), PKCE (RFC 7636 example), discovery checks, the token request, linking and unlinking,
account creation on and off, the admin group (with the last-admin rule), SSO only with both
break-glass paths, disabled accounts, state replay and rate limiting, against an in-process fake
provider. For a manual run there is a stdlib-ish Python fake provider (`fakeidp.py`, not in the
repo) that auto-approves a configurable user and checks the client secret, single-use codes and PKCE.
