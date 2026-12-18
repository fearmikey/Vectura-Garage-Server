# AGENTS.md

Rules for AI agents and contributors working on Vectura Garage Server.

## Before changing code

- Read `.agent_manifest.json` first: it maps every feature to its files. Update it whenever files,
  features or data flows change.
- Read `docs/DESIGN.md` for scope and `docs/SYNC-DESIGN.md` for two-way sync. Never write to an
  ingested Vectura Garage snapshot (`garage.db` is opened `mode=ro&immutable=1`): synced data lives in
  `sync.db` (SyncStore), and the "Sync" snapshot is rebuilt from it by SyncMaterializer.

## Hard rules

- **No outbound network connections** except to notification and email targets the admin explicitly
  configured: push service endpoints registered by the admin's own browsers (Web Push), ntfy, Gotify
  and webhook URLs, and the SMTP server; NHTSA (api.nhtsa.gov, vpic.nhtsa.dot.gov) when the
  admin turns on Settings › Server › Online lookups, sending only a year/make/model or a VIN
  (`Nhtsa.kt`); and the OpenID Connect issuers the admin configures for single sign-on
  (Settings › Server › Single sign-on or `GARAGE_OIDC_*`), only their discovery document, JWKS and
  token endpoint (`Oidc.kt`). All of them are off by default. Still no telemetry, analytics, update checks, CDNs
  or web fonts. Tests never reach the network: outbound HTTP goes through injectable fetchers.
- **Secure by default:** every page except `/healthz`, `/login`, `/login/oidc/<id>` (starts a single sign-on), `/setup`, `/static` and the static
  `/sw.js` and `/manifest.webmanifest` needs a session; WebDAV needs an app password. Never add default credentials. The account recovery
  and sign-in pages are public too but need a secret: `/login/totp` (pending sign-in cookie),
  `/login/oidc/<id>/callback` (the pending single sign-on cookie, single use, with a matching state), `/recover`
  (a recovery code) and `/reset` (a one-time token from `garage-server reset-password`).
- **Garage isolation:** every route is declared in exactly one route class (`RouteClassTest` fails
  otherwise), and garage data is reached only through `call.garage(role)`, which checks membership
  and role. Never open a garage's files, `sync.db` or `state.db` from a route any other way.
- Every state-changing form carries the session's CSRF token.
- Keep the Content-Security-Policy strict: no inline scripts or styles, no `unsafe-*` on pages.
  The only script is `static/app.js` (progressive enhancement; every page must work without it).
- New dependencies need owner approval (state it in the PR).
- **No AI attribution** lines or `Co-Authored-By` trailers in commits, tags or PRs.
- US English in all text.

## Vectura Garage schema changes

Vectura Garage Server reads the app's Room database. When the Vectura Garage app bumps `GARAGE_DATABASE_VERSION`:

1. Copy the new `app/schemas/com.fearmikey.garage.data.local.GarageDatabase/<v>.json` into `schema/`.
2. Update reads in `GarageData.kt` (columns are looked up by name; missing ones are tolerated).
3. Raise `SchemaSupport.MAX_KNOWN` and add a fixture test for the new version.
4. Release a matching server version.

## Checks before a PR

`./gradlew test installDist` must pass, and `docker build .` must succeed for UI or packaging changes.
