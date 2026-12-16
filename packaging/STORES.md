# Getting Vectura Garage Server into NAS app stores

One section per store: what's in this repo, the exact steps I take to submit, and what the agent can
do. Store rules were re-read on December 12, 2026 (links in each section); check them again before
submitting, they change.

| Store | Files | Where it goes | Review | Status |
|---|---|---|---|---|
| TrueNAS Community catalog | [`truenas/`](truenas/) | PR to truenas/apps | TrueNAS staff | Drafted, see [`truenas/SUBMISSION.md`](truenas/SUBMISSION.md) and issue #13 |
| Unraid Community Applications | [`unraid/`](unraid/) | my own template repo, submitted at ca.unraid.net | CA moderators | Ready once the repo is public |
| ZimaOS / CasaOS App Store | [`casaos/`](casaos/) | PR to IceWhaleTech/CasaOS-AppStore | IceWhale | Ready once the image is public |
| Umbrel | [`umbrel/`](umbrel/) | my own community app store repo | none | Ready once the image is public (plus digest) |
| Umbrel App Store (official) | same, adapted | PR or app request to getumbrel/umbrel-apps | Umbrel | Not yet: new apps go to community stores first, and setup must work without the logs |
| Home Assistant add-on | [`homeassistant/`](homeassistant/) + `repository.yaml` at the repo root | this repo (users add its URL) | none | Live once merged; bump its version with each release, see [`homeassistant/README.md`](homeassistant/README.md) |

## Before any store

All of them pull the image anonymously and link to the repo, so first:

- [ ] Make `fearmikey/Vectura-Garage-Server` public.
- [ ] Make the GHCR package `garage-server` public (package settings › Change visibility).
- [ ] Tag `v1.0.0`; CI pushes `1.0.0`, `1.0` and `latest` for amd64 and arm64.
- [ ] Check it logged out: `docker logout ghcr.io; docker pull ghcr.io/fearmikey/garage-server:1.0.0`.
- [ ] Check the raw asset URLs answer 200, e.g.
      `curl -I https://raw.githubusercontent.com/fearmikey/Vectura-Garage-Server/main/packaging/truenas/assets/icon.svg`
      (Unraid, Umbrel and the TrueNAS claim issue link to them).
- [ ] `CHANGELOG.md` has a `## [1.0.0]` section.
- [ ] Get the index digest for the stores that pin it:
      `docker buildx imagetools inspect ghcr.io/fearmikey/garage-server:1.0.0` (top-level `Digest:`).

## TrueNAS Community catalog

Everything is in [`truenas/SUBMISSION.md`](truenas/SUBMISSION.md) (claim issue, PR body, test
commands) and tracked in issue #13.

## Unraid Community Applications

Rules: <https://ca.unraid.net/submit/help> (linked from <https://docs.unraid.net/community-applications/>),
starter repo <https://github.com/unraid/unraid-community-apps-starter>. Submissions now go through the
ca.unraid.net portal (validate, scan, moderator review), not a forum PM. The repository must be public,
have an OSI license and a non-empty `ca_profile.xml` at its root, and hold one XML file per app.

Template details, the any-uid check and the forum thread draft: [`unraid/README.md`](unraid/README.md).

**Template repo.** I'll use a separate repo, `fearmikey/unraid-templates`, made from the starter, rather
than this one: `ca_profile.xml` has to sit at the repository root, the scan reads the XML files in the
repo (this one also has `src/main/resources/logback.xml`), and it can hold templates for anything else
I publish later. Submitting Vectura-Garage-Server itself would also work if `ca_profile.xml` went to its root.

What I do:

1. On GitHub, **Use this template** on unraid/unraid-community-apps-starter → public repo
   `fearmikey/unraid-templates`.
2. In it: delete `plugins/` and `templates/example-app.xml`; copy `packaging/unraid/garage-server.xml`
   to `templates/garage-server.xml` and `packaging/unraid/ca_profile.xml` to the root; replace
   `icon.svg` with `packaging/truenas/assets/icon.svg`; put my name in `LICENSE`; rewrite `README.md`.
   In the template set `<TemplateURL>` to
   `https://raw.githubusercontent.com/fearmikey/unraid-templates/main/templates/garage-server.xml`.
3. Install it on my Unraid box from that file (see "Installing it before it's in CA" in
   `unraid/README.md`) and check: the container starts, `/mnt/user/appdata/garage-server` is created
   as `nobody:users` and filled with files owned by `99:100`, the log has the setup link with my Base
   URL, setup works, the WebUI button opens the right port, and the phone syncs over WebDAV.
4. Post the support thread drafted in `unraid/README.md` in Application Support › Docker Containers
   and wait for moderator approval.
5. Put the thread URL in `<Support>` (template) and `<Forum>` (`ca_profile.xml`), push.
6. Sign in at <https://ca.unraid.net/submit/new>, enter the repo, run **Validate** and **Scan**, fix
   what they report, **Submit**. Approved apps show up after the next catalog build.
7. Answer questions in the thread. CA expects maintainers to keep templates working and to say when
   support ends.

What the agent can do: keep `packaging/unraid/` in sync with new `GARAGE_*` settings, prepare the
template repo contents as a branch or patch once the repo exists, and re-test the template. It does not
create the repo, post in the forum or submit. Releases need nothing: the template uses `:latest`, so
Unraid's update check offers each new version.

## ZimaOS / CasaOS App Store

Rules: <https://github.com/IceWhaleTech/CasaOS-AppStore/blob/main/CONTRIBUTING.md> and the docs it links
(`docs/specs/compose-and-x-casaos.md`, `docs/specs/assets-and-i18n.md`). Contribution is by pull request
from a fork; recent single-developer apps (Nametag, November 2026) were added that way. Details:
[`casaos/README.md`](casaos/README.md).

What I do:

1. Fork IceWhaleTech/CasaOS-AppStore and branch `add-garage-server`.
2. Copy the app and its assets:

   ```sh
   cp -r <Vectura-Garage-Server>/packaging/casaos/GarageServer Apps/
   a=<Vectura-Garage-Server>/packaging/truenas/assets
   cp $a/icon.svg Apps/GarageServer/icon.svg
   cp $a/screenshot1-dashboard.png Apps/GarageServer/screenshot-1.png
   cp $a/screenshot2-vehicle.png Apps/GarageServer/screenshot-2.png
   cp $a/screenshot3-schedule.png Apps/GarageServer/screenshot-3.png
   ```

   Drop the two comment lines at the top of `docker-compose.yml` that point to this repo, and set
   `update_at` to the submission date.
3. Run their checks (the build needs the public image):

   ```sh
   python3 .github/actions/validate-compose/scripts/validate_compose.py --app-path GarageServer --report-json /tmp/report.json
   ./scripts/build_dist.sh   # must end without errors and list io.github.fearmikey.garageserver
   ```

4. Install it on a ZimaOS (or CasaOS) box: from the built `dist/apps/io.github.fearmikey.garageserver/docker-compose.yml`
   with **App Store › Custom install › Import**, or by adding my fork's built store. Check that
   `garage-server-init` exits 0, `/DATA/AppData/garage-server/data` is owned by my ZimaOS user, the log
   shows `http://<this-server>:30659/setup?token=...`, setup works, and the app survives a restart.
5. Open the PR, title `feat(appstore): add Vectura Garage Server 1.0.0`. Body:

   ```markdown
   New app: [Vectura Garage Server](https://github.com/fearmikey/Vectura-Garage-Server), an open-source (MIT) web dashboard and sync server for Vectura Garage, my vehicle maintenance app for Android. It shows vehicles, service history, fuel economy, costs, documents and the maintenance schedule in a browser, takes the app's backups over its built-in WebDAV target, and can sync edits both ways. I am the developer.

   ## What the package installs

   - `garage-server`: the web app (`ghcr.io/fearmikey/garage-server:1.0.0`, amd64 and arm64) on port 30659. It runs as `$PUID:$PGID` with a read-only root filesystem, a tmpfs `/tmp` and `no-new-privileges`; everything it writes is in `/data` (`/DATA/AppData/$AppID/data`). `GARAGE_PORT` matches the published port so the setup link in the log shows the right port.
   - `garage-server-init`: the same image, run once as root to give `/data` to `$PUID:$PGID`, because Docker creates bind-mounted folders as root. It uses no shell, so ZimaOS's double interpolation doesn't matter.

   There are no default credentials: on first start the server logs a one-time setup link that creates the only account. The install tips say where to find it and to set `GARAGE_BASE_URL`. No outbound connections unless the user turns on notifications or NHTSA recall lookups.

   ## How this was verified

   - `validate_compose.py`: success, 0 errors, 0 warnings.
   - `./scripts/build_dist.sh`: <result>.
   - The image manifest resolves for `linux/amd64` and `linux/arm64`.
   - <What I tested on ZimaOS.>

   The image tag and `version` are pinned. I will open a small update PR for each release.
   ```

What the agent can do: prepare the update for each release (new tag, `version`, `update_at`,
`release_notes`) as a diff for my fork, and re-run `validate_compose.py`. It does not fork, push to
IceWhale or open the PR. There is no update bot there, so every release needs that small PR.

## Umbrel

Rules: <https://github.com/getumbrel/umbrel-apps/blob/master/README.md> ("Getting an App on Umbrel"),
its `AGENTS.md` and `.agents/skills/umbrel-package-app/SKILL.md`, and
<https://github.com/getumbrel/umbrel-community-app-store>. Details: [`umbrel/README.md`](umbrel/README.md).

**Community store first.** The official App Store isn't taking new apps from their developers right now:
it focuses on established apps that people beyond the authors already self-host, and asks developers of
new apps to start with a community app store (anyone can add one by URL, no review, updates whenever I
push). Vectura Garage Server is new, so a community store is the first step; requesting the official listing
makes sense once Umbrel users actually run it.

What I do for the community store:

1. Create a public repo, e.g. `fearmikey/umbrel-apps` (or use **Use this template** on
   getumbrel/umbrel-community-app-store and delete the sample app).
2. Copy `packaging/umbrel/*` (including `fearmikey-garage-server/data/.gitkeep`) to its root.
3. Pin the image: `ghcr.io/fearmikey/garage-server:1.0.0@sha256:<index digest>`.
4. Optional: lint it with Umbrel's tool from a getumbrel/umbrel-apps checkout
   (`npm install && cp -r <store>/fearmikey-garage-server . && npm run lint:apps -- fearmikey-garage-server --check-images`).
   Expected: only the `security_opt` warning.
5. Push. On my Umbrel: App Store › ⋯ › Community App Stores › add `https://github.com/fearmikey/umbrel-apps`.
6. Install and check: opens at `http://umbrel.local:30659` behind the Umbrel login; the setup link from
   Settings › Troubleshoot › Vectura Garage Server (adjust the wording in `umbrel-app.yml` if umbrelOS calls it
   something else) starts with `http://umbrel.local:30659`; the phone's WebDAV upload and two-way sync
   work through the app port (that's the `PROXY_AUTH_WHITELIST`); data survives a restart.
7. Link the store URL from the README.

**Official App Store, later.** Before a PR or app request:

- Setup has to work from the browser alone (their App Store Standard rules out "log scraping"). That's
  a server change, listed below.
- In the package: id `garage-server` (folder too), no `icon`, `gallery: []`, `submission:` the PR URL,
  digest-pinned image, a port still free in their repo, screenshots and the logo in the PR body (they
  host the images), and the "Who Submits Apps" evidence in the body (my role, project age, releases,
  users beyond me).
- Or open an app request (<https://github.com/getumbrel/umbrel-apps/issues/new?template=app-request.yml>)
  saying I'm the developer, and let them package it.

What the agent can do: bump `version` and the digest for each release (umbrelOS only offers an update
when `version` changes), run Umbrel's linter, and prepare the official package and PR text when the time
comes. It does not create the store repo or open PRs or issues on getumbrel.

## Server changes worth making

1. ~~**Treat blank `GARAGE_*` variables as unset**~~ Done (`Config.fromEnv`, `ConfigTest`): an empty
   or whitespace-only value now falls back to the default. The Unraid template still makes Base URL
   required, because without it the logged setup link shows the container port.
2. **First-run setup without the logs**, needed for the official Umbrel store and friendlier on every
   NAS. One option: an optional `GARAGE_SETUP_TOKEN` env var; Umbrel would set it to `${APP_PASSWORD}`
   with `deterministicPassword: true` and the setup page would ask for it.
3. **CI runs as 99:100 and 1000:1000 too** (`.github/workflows/truenas-catalog.yml` covers 568:568).
   Pushing workflow changes needs the token's Workflows permission.

## Each release

| Store | What changes | Who |
|---|---|---|
| TrueNAS | Their bot bumps `app_version` from new `X.Y.Z` tags | nobody |
| Unraid | Nothing (`:latest`); edit the template only for new settings | agent drafts, I push |
| ZimaOS / CasaOS | PR with the new tag, `version`, `update_at`, `release_notes` | agent drafts, I open the PR |
| Umbrel community store | New tag and digest, `version`, `releaseNotes` | agent drafts, I push |

Never rename a `GARAGE_*` variable or move `/data` or `/import`: every store's saved installs depend on
them (list in [`truenas/README.md`](truenas/README.md#frozen-at-submission)).
