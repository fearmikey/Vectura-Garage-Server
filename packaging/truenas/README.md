# TrueNAS catalog app

Vectura Garage Server is in the TrueNAS apps catalog, community train, since December 28, 2026
(<https://github.com/truenas/apps/pull/7116>,
[catalog page](https://apps.truenas.com/catalog/vectura-garage-server_community/)).

The live app is `ix-dev/community/vectura-garage-server/` in <https://github.com/truenas/apps>;
`vectura-garage-server/` here is a copy of it as of that day. TrueNAS updates the live one (library, image
version), so start any change from theirs and refresh this copy. The Initial Admin Username and Password
questions are here first: their PR waits until the catalog runs a server release that knows
`GARAGE_ADMIN_USER` (older ones ignore it, and the form would promise an account that never appears). How it was submitted:
[SUBMISSION.md](SUBMISSION.md).

## What it sets up

- One container, `ghcr.io/fearmikey/garage-server`, running as the chosen user (default `568:568`,
  the TrueNAS `apps` user), read-only root filesystem, `tmpfs` on `/tmp`, health check `curl` on
  `/healthz`.
- A permissions init container (library default, mode `check`) for `/data` and, when it is enabled, the
  import folder.
- Questions: time zone, initial admin username and password (optional), base URL, secure cookies, additional env vars, user/group, web port (default
  `30705`), host network (declared as a risk, off by default), data storage (ixVolume or host path), an
  optional import folder mounted read-only at `/import` (ixVolume or host path), additional storage,
  labels, resources.
- `GARAGE_PORT` and `GARAGE_DATA_DIR` are set by the template, not left to the image defaults, as
  the catalog guidelines ask.

## Frozen at submission

The app is live, so renaming any of these needs a migration script in the catalog app,
so keep them stable:

| Name | Set by | Value in the catalog app |
|---|---|---|
| `GARAGE_PORT` | template | the Web Port question (default 30705) |
| `GARAGE_DATA_DIR` | template | `/data` |
| `GARAGE_SECURE_COOKIES` | template | Secure Cookies question (`true`/`false`) |
| `GARAGE_BASE_URL` | template | Base URL question (blank counts as unset) |
| `GARAGE_ADMIN_USER`, `GARAGE_ADMIN_PASSWORD` | template, only when both are filled in | Initial Admin Username and Password questions |
| `GARAGE_KEEP_SNAPSHOTS` | not set (Additional Environment Variables) | image default `7` |
| `GARAGE_MAX_UPLOAD_MB` | not set (Additional Environment Variables) | image default `1024` |
| `GARAGE_IMPORT_DIR` | template, only with the import folder | `/import` |
| `GARAGE_IMPORT_FILE` | not set (Additional Environment Variables) | image default `garage-backup.zip` |
| `TZ` | library | Timezone question |

Storage paths inside the container: `/data` (everything the app writes: `server.db`, `sync.db`,
`snapshots/`, `blobs/`, `latest-backup.zip`, `tmp/`), `/import` (optional, read-only) and `/tmp`
(tmpfs). The question variable names in `questions.yaml` (`vectura.*`, `storage.data`,
`storage.enable_import`, `storage.import`) are user-saved values too: renaming them also needs
a migration.

## Assets

`assets/` holds what was uploaded to the TrueNAS CDN. The Unraid and Umbrel packages link to these files:

- `icon.svg` and `icon.png` (256 px): the Vectura Garage app's launcher icon (the gauge with a wrench
  for a needle, `ic_launcher_background.xml` + `ic_launcher_foreground.xml` in fearmikey/Vectura-Garage)
  as SVG, cropped to the middle 80 of its 108 units on a rounded square. It is the same artwork as the
  web icons in `src/main/resources/static/` (`logo.png`, `favicon.png`, `icon-512.png`,
  `icon-maskable-512.png`, `badge-96.png`).
- `screenshot1-dashboard.png`, `screenshot2-vehicle.png`, `screenshot3-schedule.png`: 1280×800, light
  theme, generated demo data (no real user data).

## Testing

`.github/workflows/truenas-catalog.yml` builds the image, runs it as `568:568` with a read-only root
filesystem, then checks out truenas/apps and runs their `ci.py` on the live app with that image, once per
test values file (render plus a real deploy). It doesn't use the copy here, so a library update on
their side can't break it by itself.

## Changing the app

After each `X.Y.Z` tag their bot bumps the image version; don't open PRs for that. For a new
question or setting, change `ix-dev/community/vectura-garage-server/` in a truenas/apps fork, run

```sh
./.github/scripts/ci.py --app vectura-garage-server --train community --test-file basic-values.yaml
./.github/scripts/ci.py --app vectura-garage-server --train community --test-file import-values.yaml
```

open the PR there, and copy the merged folder back here.
