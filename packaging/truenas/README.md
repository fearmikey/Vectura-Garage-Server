# TrueNAS catalog app (draft)

`garage-server/` is a draft of the app for the TrueNAS apps catalog, community train
(<https://github.com/truenas/apps>). It mirrors `ix-dev/community/<app>/` in that repo and follows
its [CONTRIBUTIONS.md](https://github.com/truenas/apps/blob/master/CONTRIBUTIONS.md) (re-checked
December 25, 2026: library 2.3.24, port 30693 free). It was modeled on the newest single-container
community apps (`bookfetch`, `kept`: any non-root user, read-only root filesystem).

It is not used by anything in this repo. At release it is copied into a truenas/apps fork and
submitted there; the claim issue and PR text are drafted in [SUBMISSION.md](SUBMISSION.md).
Release tracker: issue #13.

## What it sets up

- One container, `ghcr.io/fearmikey/garage-server`, running as the chosen user (default `568:568`,
  the TrueNAS `apps` user), read-only root filesystem, `tmpfs` on `/tmp`, health check `curl` on
  `/healthz`.
- A permissions init container (library default) that gives `/data` to that user when it is empty.
- Questions: time zone, base URL, secure cookies, backups to keep, max upload size, additional env
  vars, user/group, web port (default `30693`), host network (declared as a risk, off by default),
  data storage (ixVolume or host path), an optional read-only import folder at `/import` (host path;
  its permissions are never changed), additional storage, labels, resources.
- `GARAGE_PORT` and `GARAGE_DATA_DIR` are set by the template, not left to the image defaults, as
  the catalog guidelines ask.

## Frozen at submission

Renaming any of these after the catalog app is merged needs a migration script in the catalog app,
so keep them stable:

| Name | Set by | Value in the catalog app |
|---|---|---|
| `GARAGE_PORT` | template | the Web Port question (default 30693) |
| `GARAGE_DATA_DIR` | template | `/data` |
| `GARAGE_SECURE_COOKIES` | template | Secure Cookies question (`true`/`false`) |
| `GARAGE_KEEP_SNAPSHOTS` | template | Backups to Keep question (default 7, 1-100) |
| `GARAGE_MAX_UPLOAD_MB` | template | Max Upload Size question (default 1024) |
| `GARAGE_BASE_URL` | template, only when set | Base URL question |
| `GARAGE_IMPORT_DIR` | template, only with the import folder | `/import` |
| `GARAGE_IMPORT_FILE` | not set (Additional Environment Variables) | image default `garage-backup.zip` |
| `TZ` | library | Timezone question |

Storage paths inside the container: `/data` (everything the app writes: `server.db`, `sync.db`,
`snapshots/`, `blobs/`, `latest-backup.zip`, `tmp/`), `/import` (optional, read-only) and `/tmp`
(tmpfs). The question variable names in `questions.yaml` (`garage.*`, `storage.data`,
`storage.enable_import`, `storage.import_folder`) are user-saved values too: renaming them also needs
a migration.

## Assets

`assets/` holds what the reviewer uploads to the TrueNAS CDN:

- `icon.svg` and `icon.png` (256 px): the Vectura Garage app's launcher icon (the gauge with a wrench
  for a needle, `ic_launcher_background.xml` + `ic_launcher_foreground.xml` in fearmikey/Vectura-Garage)
  as SVG, cropped to the middle 80 of its 108 units on a rounded square. It is the same artwork as the
  web icons in `src/main/resources/static/` (`logo.png`, `favicon.png`, `icon-512.png`,
  `icon-maskable-512.png`, `badge-96.png`).
- `screenshot1-dashboard.png`, `screenshot2-vehicle.png`, `screenshot3-schedule.png`: 1280×800, light
  theme, generated demo data (no real user data).

## Testing

`.github/workflows/truenas-catalog.yml` builds the image, runs it as `568:568` with a read-only
root filesystem, then copies `garage-server/` into a truenas/apps checkout and runs `ci.py` on each
test values file (render plus a real `docker compose up --wait`, with the locally built image).

Render only, by hand (`ci.py` runs the renderer in truenas' apps_validation container, so it needs
Docker):

```sh
git clone --depth 1 https://github.com/truenas/apps && cd apps
cp -r <Vectura-Garage-Server>/packaging/truenas/garage-server ix-dev/community/
./.github/scripts/ci.py --app garage-server --train community --test-file basic-values.yaml --render-only=true
./.github/scripts/ci.py --app garage-server --train community --test-file import-values.yaml --render-only=true
./.github/scripts/port_validation.py
```

`ci.py` fills in `lib_version_hash`, `item.yaml`, the README warning block and `risks`, and bumps
`version` when it changed metadata; a new app keeps `version: 1.0.0`, so set it back and copy the
other generated changes into this folder.

## Submitting it

See [SUBMISSION.md](SUBMISSION.md). After the merge their bot bumps `app_version` on each new SemVer
tag.
