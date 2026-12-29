# Umbrel community app store

This folder is a ready-to-copy [Umbrel community app store](https://github.com/getumbrel/umbrel-community-app-store)
with one app:

```text
umbrel-app-store.yml                 # store id "fearmikey"
fearmikey-garage-server/
  umbrel-app.yml                     # manifest
  docker-compose.yml                 # app_proxy + server
  data/.gitkeep                      # bind-mount source for /data
```

umbrelOS reads a store from the root of a git repository, so this has to live in its own public
repository (for example `fearmikey/umbrel-apps`) for people to add it. How to publish it, and why a
community store comes before the official Umbrel App Store, is in
[../STORES.md](../STORES.md#umbrel).

Rules checked on December 12, 2026: getumbrel/umbrel-apps `README.md` ("Getting an App on Umbrel"),
`AGENTS.md` and `.agents/skills/umbrel-package-app/SKILL.md`, and the community store template.

## What it sets up

- `app_proxy`: Umbrel's proxy in front of the server on the app port `30659` (free in the
  official store as of December 25, 2026). `APP_HOST` is `fearmikey-garage-server_server_1`,
  `APP_PORT` is `8080`. The Umbrel login stays on, except for `/dav`, `/dav/*` and `/api/sync/*`: the
  Vectura Garage app talks to those with HTTP Basic and an app password and can't send an Umbrel cookie. The
  server checks the app password itself.
- `server`: `ghcr.io/fearmikey/garage-server`, pinned by version and digest, as `1000:1000` (the owner umbrelOS gives app data),
  read-only root filesystem, `tmpfs` on `/tmp`, `no-new-privileges` (the linter warns about
  `security_opt` so it can be justified: it only stops privilege escalation, which the app never needs).
  `GARAGE_BASE_URL` is `http://${DEVICE_DOMAIN_NAME}:30659`, so the WebDAV URL in the
  UI point at the Umbrel. Data: `${APP_DATA_DIR}/data` → `/data`; `storage.dataRoot: data` lets
  umbrelOS 2.0 move it to another drive.
- Manifest: icon and gallery are full URLs to the files in `packaging/truenas/assets/` on GitHub
  (community stores host their own images), `submission` is the Vectura Garage Server repo.

## First-run setup on Umbrel

Umbrel has no install form. Instead `deterministicPassword: true` makes umbrelOS show a password that is unique
to each install, next to the username `umbrel`, and the compose file passes the same `${APP_PASSWORD}` as
`GARAGE_ADMIN_PASSWORD`. The server creates its first account from them, so nobody has to open the logs, which
the official App Store Standard asks for too. Installs that already have an account ignore both values, and
Umbrel keeps showing the first password after it is changed in the app.

## Validated so far

`npm run lint:apps` from a getumbrel/umbrel-apps checkout with the app folder copied in
(`--check-images`, December 25, 2026), 0 errors:

- `WARNING access.security_opt`: intended, see above.
- No other findings (manifest, port, app_proxy, persistence, user).

`docker compose config --no-consistency` with `APP_DATA_DIR` and `DEVICE_DOMAIN_NAME` set renders as
expected. Not done yet: an install through umbrelOS (the `umbrel-test-app` skill in umbrel-apps).
