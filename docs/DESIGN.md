# Vectura Garage Server: design (phase 1, read-only dashboard)

Status: **approved by the owner; proof of concept built** (see README).

## 1. Goal

A small Docker container that people run **for themselves** (homelab, NAS, Raspberry Pi) to see
their Garage data in a browser: vehicles, service history, fuel economy, costs, reminders and
attachments. The Android app stays the only place where data is entered and edited, and it stays
fully usable offline with no server (README promise: "offline-first, your data stays yours").

Requested in fearmikey/Vectura-Garage#53 ("This could really replace LubeLogger").

**Not in phase 1:** editing in the browser, two-way sync, multiple users with separate data,
hosting by the Garage author. These are phase 2+ (section 10).

## 2. Key idea: reuse the backup Garage already makes

Garage already writes a complete, consistent backup and can upload it on a schedule:

- `BackupRepository.writeBackupZip()` creates a ZIP with:
  - `garage.db`: a `VACUUM INTO` snapshot of the Room/SQLite database (one self-contained file,
    `user_version` = Room schema version, currently **39**);
  - `images/…`: every photo, receipt and attachment the database points to.
- `WebDavBackupRepository` uploads that ZIP as `garage-backup.zip` with a WebDAV `PUT` to a
  folder the user configures (scheduled by `CloudBackupScheduler`), and tests the connection with
  `PROPFIND`.

So phase 1 needs **no change to the Android app**: the server reads the same ZIP.

## 3. How data gets to the server

The server accepts the backup three ways (all optional; any one is enough):

1. **Built-in WebDAV target (main path).** The server exposes a minimal WebDAV endpoint at
   `/dav/` that answers `PROPFIND` and accepts `PUT garage-backup.zip`. In Garage the user just
   enters `https://garage.example.lan/dav/` with the server's username and an app password in
   **Settings › Data, Backup & Sync › WebDAV Cloud Sync**. No separate Nextcloud/WebDAV server is
   needed. Only the one file name is writable; everything else returns 403.
2. **Watched folder.** Point the container at a folder that already receives the backups (an
   existing Nextcloud or WebDAV share, or Garage's local-folder auto-backup synced by Syncthing).
   Mounted read-only at `/import`; the server picks up `garage-backup.zip` when it changes.
3. **Manual upload** in the web UI (drag and drop a backup ZIP).

On each new ZIP the server:

1. checks it's a valid ZIP with `garage.db` at the root and only safe paths (no `..`, no
   absolute paths, size limits: zip-bomb guard);
2. reads `PRAGMA user_version` and `PRAGMA integrity_check` on the extracted database;
3. if valid, atomically swaps it in as the current snapshot (keeping the previous N snapshots,
   default 7, so a bad backup can be rolled back in the UI);
4. never writes to `garage.db` (opened `mode=ro&immutable=1`).

## 4. Schema versions (the main long-term cost)

The server reads Garage's database directly, so it has to understand its schema.

- Garage exports every Room schema (`app/schemas/…/<version>.json`). The server repo vendors a
  copy and CI fails if Garage has a newer schema than the server knows (scheduled check against
  the Garage repo).
- The server supports a **range** of schema versions (30 and up in the proof of concept). All reads go through
  one small data-access layer (`schema/`) with per-version adapters, so a renamed column is a
  one-place change.
- A backup from a **newer** app than the server understands is not rejected: the server shows a
  clear banner ("This backup comes from a newer Garage (schema 41). Update the server image to
  see everything.") and still shows the tables/columns it recognizes.
- A backup **older** than the minimum gets a clear message to update the app.

Release rule for both repos: any Garage release that bumps the schema gets a matching server
release (same day when possible). This is the ongoing maintenance cost of the project.

## 5. Features (phase 1)

Read-only, mirrors what the app shows, phone-friendly layout:

- **Vehicles**: list with photo, odometer, fuel economy, overdue count; vehicle detail page.
- **Service history**: timeline with search and category/date filters; attachments (images,
  PDFs) viewable and downloadable.
- **Fuel & charging**: fill-up list, economy and price charts, cost per distance.
- **Costs**: totals by category and period, cost of ownership.
- **Reminders/schedule**: upcoming and overdue items, registration/insurance dates.
- **Garage driver's license** (issue #54): one license per garage saved on the dashboard (server
  only, not synced), with its expiration in Coming up and reminders; the Add vehicle form can copy
  it into the new vehicle's Driver's license fields, and a vehicle's copy can be cleared.
- **Export**: CSV per table (all vehicles or one), the original backup ZIP, and a per-vehicle PDF
  service report (the app's "Vehicle Service & History Book", written by a small built-in PDF
  writer) with the app's export options page: included sections and per-campaign recall status.
- **Fleet costs** (`/g/<gid>/costs`, `.pdf`, `.csv`): every vehicle for one calendar year or all time,
  split into fuel & charging, service & repairs, mods, documents/insurance/registration (by type), other
  recurring costs and tolls & parking, with total, logged miles and cost per mile. Each row is that
  vehicle's Expenses numbers for the same window (`ExpenseReport.summary`), so no second set of totals
  exists; undated costs count only in all time, as on the Expenses tab.
- **Status page**: last backup received, its app schema version, snapshot history, rollback, and
  (owners) **Download backup**: the shown snapshot as `garage-backup-<date>.zip` (`garage.db` copied with
  `VACUUM INTO` from the read-only snapshot, without the server's `sync_ids` table, plus
  `appearance.json` and `images/`), which the app restores and the ingest accepts (issue #57).
- **Danger zone › Erase all data in this garage** (owners, issue #57, owner decision C): `POST
  /g/<gid>/erase` with the CSRF token and the garage name typed exactly (checked on the server;
  spaces and curly apostrophes don't count). `GarageRegistry.erase` revokes every app password bound
  to the garage (all members), clears the sync-auth cache, waits for an ingest in progress and holds
  the materializer's lock, clears the snapshot index, shown snapshot, sync-live flag and activity
  list in `state.db`, closes the open context, and deletes `sync.db` (records, tombstones, id maps,
  devices), `snapshots/`, `blobs/`, `latest-backup.zip`, `tmp/` and `cache/thumbs`. The garage, its
  members and roles, garage settings, shared settings and theme stay; the next request opens it
  again, empty. Audited as `garage_data_erased`.
- Units, currency and date format follow the user's Garage settings stored in the backup
  (where the backup has them), with an override in server settings.

## 6. Security (secure by default, because people will expose it)

- **Login required out of the box.** First start prints a one-time setup URL to the container
  log; the user sets the admin password there. No default credentials, ever.
- Passwords hashed with Argon2id; sessions in HTTP-only, `Secure`, `SameSite=Strict` cookies;
  CSRF tokens on every form; login rate limiting.
- Account recovery without email: one-time recovery codes (shown at setup, regenerable) and a
  `garage-server reset-password` command that prints a one-time 30-minute reset link; optional
  TOTP two-step sign-in for the web UI (owner decision, Dec 8 2026).
- **WebDAV uses separate app passwords** (generated in the UI, revocable), never the admin
  password, because the phone stores it.
- Plain HTTP only inside the container; the docs require TLS via the user's reverse proxy
  (Nginx Proxy Manager, Caddy, Traefik) or a private network such as Tailscale. A warning banner
  shows when the UI is reached over plain HTTP from a non-private address.
- Strict Content-Security-Policy, no third-party CDNs or fonts, **no telemetry or analytics, no
  outbound connections** except to the notification and email targets the admin turns on
  (section 13), NHTSA when online lookups are on (section 14) and a single sign-on provider the admin
  configures (section 15); all off by default. Fits Garage's F-Droid "no tracking" stance.
- Container runs as a non-root user, read-only root filesystem, one writable volume `/data`.
- Uploaded files are served with `Content-Disposition` and correct MIME types; PDFs and images
  only, never rendered as HTML.
- Dependency updates via Renovate; image rebuilt on base-image security updates.

## 7. Technology

- **Kotlin + Ktor** (same language as Garage, so models and formatting code can be shared and
  the same people can maintain both). JVM 21, built with Gradle like the app.
- **SQLite** via `sqlite-jdbc` for reading snapshots; the server's own small state (users, app
  passwords, server and personal settings) in a separate `server.db`, and each garage's settings and
  snapshot index in `garages/<id>/state.db` (docs/MULTI-USER-DESIGN.md section 6).
- **Server-rendered HTML** (kotlinx.html templates + a little htmx for filters), plain CSS styled
  after Garage's Material look, charts with a small vendored library (no CDN). No SPA, no Node
  build step: fewer moving parts for a self-hosted app.
- Shared code with the app: the unit converter and fuel-economy math are copied into a
  `garage-core` module at first; extracting a real shared Kotlin Multiplatform module is a later
  refactor, not a phase 1 requirement.

## 8. Packaging

- Image `ghcr.io/fearmikey/garage-server`, multi-arch **amd64 + arm64**, built and published by
  GitHub Actions from version tags (`vX.Y.Z`, plus `latest`). Signed with cosign; SBOM attached.
- One volume (`/data`), configuration by environment variables (`GARAGE_BASE_URL`, `TZ`,
  `GARAGE_KEEP_SNAPSHOTS`, …), health check endpoint `/healthz`.
- Sample `docker-compose.yml` in the README:

  ```yaml
  services:
    garage-server:
      image: ghcr.io/fearmikey/garage-server:latest
      restart: unless-stopped
      ports:
        - "8080:8080"
      volumes:
        - ./data:/data
        # optional: an existing folder that receives garage-backup.zip
        # - /path/to/backups:/import:ro
      environment:
        TZ: America/Chicago
  ```
- Later (once stable): TrueNAS community catalog and Unraid Community Apps templates.
- License: MIT, same as Garage.

## 9. Repo layout and quality bar

```
garage-server/
  server/            Ktor app (routes, templates, auth, WebDAV)
  schema/            Room schema JSONs + per-version read adapters
  core/              unit conversion, economy math (copied from Garage, tested)
  docs/              DESIGN.md, SETUP.md (reverse proxy, Tailscale, TrueNAS, Unraid)
  .github/workflows/ CI (tests, image build), release (multi-arch push), schema-drift check
```

- Unit tests for every schema adapter against real fixture backups generated by the app.
- An end-to-end test: build a backup on the R340 Android emulator with the real app, upload it
  through the built-in WebDAV endpoint, check the pages render the expected values.
- `AGENTS.md` and `.agent_manifest.json` like the other fearmikey repos.

## 10. Later phases (not part of this proposal)

- **Phase 2: two-way sync.** Needs a stable UUID, `updatedAt` and tombstones on every Garage
  record (today records only carry LubeLogger ids and hashes), a versioned sync API that keeps
  working across a few app and server versions in both directions, conflict rules, and app-side
  UI. Rough size: 3 to 6 weeks plus ongoing upkeep. Only worth it if phase 1 gets real use.
  Detailed design: [SYNC-DESIGN.md](SYNC-DESIGN.md).
- **Phase 3: editing in the browser**, building on phase 2.
- **Multiple users/households** on one server: approved design in
  [MULTI-USER-DESIGN.md](MULTI-USER-DESIGN.md) (private garage per account plus household garages).
  The page that manages them, Settings › People, follows [PEOPLE-DESIGN.md](PEOPLE-DESIGN.md)
  (approved); its accounts half (invites, disable, reset links, admins, audit log) is built.

## 11. Estimate and milestones (phase 1)

About one week of agent work plus owner review, as small PRs:

1. Skeleton: Ktor app, auth/setup flow, Dockerfile, CI, multi-arch image. (1 day)
2. Snapshot ingest: manual upload + watched folder, validation, snapshot history. (1 day)
3. Schema layer for v39 + vehicles and service history pages. (1–2 days)
4. Fuel, costs, reminders, attachments, CSV export. (1–2 days)
5. Built-in WebDAV target + app passwords; end-to-end test with the app on the emulator. (1 day)
6. Docs (SETUP.md, reverse proxy and Tailscale guides), first release `v0.1.0`.

## 12. Owner decisions (Dec 6, 2026)

1. Name: **Garage-Server** (repo `fearmikey/Garage-Server`, since renamed to `fearmikey/Vectura-Garage-Server`; image `ghcr.io/fearmikey/garage-server`).
2. All three ways in: **built-in WebDAV target, watched folder and manual upload**.
3. Repo **private until the first release**, then public.
4. The Vectura Garage app README mentions Vectura Garage Server once it's released.

Proof-of-concept differences from the plan above: no htmx and no chart library yet (the economy
chart is a small server-side SVG); `core/` is not split out yet (single Gradle module); schema
support starts at Garage database version 30 because reads tolerate missing columns.

## 13. Notifications (owner decision, Dec 8, 2026)

Reminders for service that is due or overdue and documents that expire, sent by the server.
Every channel is **opt-in and off by default**; with all of them off the server still makes no
outbound connection.

- **What:** service from the maintenance schedule (the app's built-in rules plus custom intervals,
  minus ignored tasks; overdue / due soon by distance or days) and document dates (expired /
  expiring), computed by the same helpers as the pages (`Reminders.kt` with `VehicleSchedule` from
  `ScheduleData.kt`, `dateClass`) with the Settings › Reminders windows, so a message never
  disagrees with the dashboard.
- **When:** at startup, after the shown snapshot changes (backup upload, folder import, sync), and
  every 1/3/6/12/24 hours (default 6). One message per check, listing only what is new.
- **Dedupe:** `notified_alerts(user_id, garage_id, item_key, status)` in `server.db`. An item (vehicle + kind + name)
  notifies once per status (due soon, then overdue); once it is fine again its row is removed, so
  a later due date notifies again. If every channel fails, the new items stay unmarked and the next
  check retries.
- **Channels:** browser Web Push (RFC 8030/8291/8292 on JDK crypto: VAPID P-256 key pair created on
  first enable and stored in `server.db` as the server setting `webpush_vapid` (the SMTP server is the
  server setting `smtp`; targets are per user in `notify_targets`); subscriptions per browser and user; 404/410 drops a subscription),
  ntfy (JSON publish, token or basic auth, priority), Gotify (`/message`, `X-Gotify-Key`), generic
  webhook (versioned JSON, optional `X-Garage-Signature: sha256=` HMAC), and SMTP email through a
  reusable `Mailer` (none/STARTTLS/TLS, AUTH PLAIN/LOGIN) that password reset can use later.
- **Outbound HTTP:** `java.net.http.HttpClient`, 10 s connect and 20 s request timeouts, redirects
  never followed (reported instead), error texts without URLs, tokens or headers; secrets are never
  logged and never written back into forms.
- **Web Push needs HTTPS** (a secure context; `http://localhost` also counts). iOS/iPadOS 16.4+
  delivers Web Push only to sites added to the Home Screen, hence the web app manifest.
- Push messages travel through the browser vendor's push service (Google, Mozilla, Apple),
  end-to-end encrypted; the push service sees only timing and size.

## 14. Online NHTSA lookups (owner decision, Dec 2026)

The Vectura Garage app looks recalls up and decodes VINs with NHTSA's free APIs. The server can do the same,
but only when the admin turns on **Settings › Server › Online lookups (NHTSA)** (server-only
setting `nhtsa_lookups` in `server.db`, off by default). With it off, the server sends nothing.

- **Recalls tab:** `GET https://api.nhtsa.gov/recalls/recallsByVehicle?make=&model=&modelYear=` with
  the vehicle's year, make and model only, when the Recalls tab is opened. Mapped like the app's
  `RecallRepository` (HTTP 400 = no campaigns; entries without a campaign number dropped), merged
  with the saved `recall_campaign_states` (no saved state = Open; open first, like
  `RecallsViewModel`). The state is changed with a small form per campaign that posts the normal
  `recall_campaign_states` edit form, so it syncs to phones. The app's "Check VIN on NHTSA.gov"
  link is shown when a VIN is saved. The service report's options page and PDF use the same cached
  lookup (the app's export checks NHTSA too); with the setting off they use only the saved states
  and never print the app's "verified via NHTSA" banner.
- **Decode VIN:** a second submit button on the vehicle form (no JavaScript) sends only the VIN to
  `GET https://vpic.nhtsa.dot.gov/api/vehicles/decodevinvalues/<VIN>?format=json`, after the app's
  normalization and 17-character check (`VinValidator`). Fields are filled like
  `AddEditVehicleViewModel.decodeVin` (blanks keep the form's values, motorcycles get an unknown
  drivetrain), errors and warnings use the app's texts (NHTSA's code 1, a wrong check digit, gives
  the "partially decoded" warning, as in the app). Nothing is saved until Save; the decoded specs
  are then stored in `vehicle_specs` (all of them for a vehicle without specs, else only the fuel
  type, as the app does).
- **HTTP:** `java.net.http.HttpClient`, 5 s connect and 10 s request timeouts, a
  `GarageServer/<version>` User-Agent, responses capped at 2 MB. Results are cached in memory for
  24 hours; failures for 2 minutes, so an offline server doesn't wait on every page view. Pages
  still render with the app's error text when NHTSA can't be reached.
- **Tests** inject an `NhtsaFetcher` that answers from canned NHTSA responses in
  `src/test/resources/nhtsa/`; they never reach the network.

## 15. Single sign-on (owner decision, Dec 2026)

Optional OpenID Connect sign-in for the web pages (Authentik, Keycloak, Authelia, Pocket ID), off
until the admin adds a provider in Settings › Server or sets `GARAGE_OIDC_*`. Phones keep app
passwords; sync and WebDAV are unchanged. Identities are (issuer, subject) pairs linked from
Settings, never matched by email; optional account creation, admin group and "SSO only". The only
outbound traffic is to the configured issuer (discovery, JWKS, token endpoint). Design, security
checks and provider setup: [docs/OIDC.md](OIDC.md).
