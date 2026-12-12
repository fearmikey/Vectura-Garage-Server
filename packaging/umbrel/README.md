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

- `app_proxy`: Umbrel's proxy in front of the server on the app port `30659` (the TrueNAS default too;
  free in the official store as of today). `APP_HOST` is `fearmikey-garage-server_server_1`,
  `APP_PORT` is `8080`. The Umbrel login stays on, except for `/dav`, `/dav/*` and `/api/sync/*`: the
  Vectura Garage app talks to those with HTTP Basic and an app password and can't send an Umbrel cookie. The
  server checks the app password itself.
- `server`: `ghcr.io/fearmikey/garage-server:1.0.0` as `1000:1000` (the owner umbrelOS gives app data),
  read-only root filesystem, `tmpfs` on `/tmp`, `no-new-privileges` (the linter warns about
  `security_opt` so it can be justified: it only stops privilege escalation, which the app never needs).
  `GARAGE_BASE_URL` is `http://${DEVICE_DOMAIN_NAME}:30659`, so the setup link and the WebDAV URL in the
  UI point at the Umbrel. Data: `${APP_DATA_DIR}/data` → `/data`; `storage.dataRoot: data` lets
  umbrelOS 2.0 move it to another drive.
- Manifest: icon and gallery are full URLs to the files in `packaging/truenas/assets/` on GitHub
  (community stores host their own images), `submission` is the Vectura Garage Server repo.

## First-run setup on Umbrel

The setup link is only in the logs. On Umbrel that means Settings › Troubleshoot › Vectura Garage Server, which
the description says up front. Umbrel's login also protects `/setup`, so nobody else on the network can
use the link first. That works for a community store, but the official App Store Standard asks for
setup "without SSH, CLI access, log scraping", so this has to change in the server before an official
submission (see STORES.md).

## Validated so far

`npm run lint:apps` from a getumbrel/umbrel-apps checkout with the app folder copied in:

- `ERROR image.pinned`: the image needs `@sha256:<digest>` after the tag. Add it once `1.0.0` is
  published: `docker buildx imagetools inspect ghcr.io/fearmikey/garage-server:1.0.0` (use the index
  digest, which covers amd64 and arm64).
- `WARNING access.security_opt`: intended, see above.
- No other findings (manifest, port, app_proxy, persistence, user).

`docker compose config --no-consistency` with `APP_DATA_DIR` and `DEVICE_DOMAIN_NAME` set renders as
expected. Not done yet: an install through umbrelOS (the `umbrel-test-app` skill in umbrel-apps).
