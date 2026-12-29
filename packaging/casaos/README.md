# ZimaOS / CasaOS App Store app

`GarageServer/` mirrors `Apps/GarageServer/` in <https://github.com/IceWhaleTech/CasaOS-AppStore>, the
official store ZimaOS and CasaOS ship with. How to submit it is in
[../STORES.md](../STORES.md#zimaos--casaos-app-store).

Rules checked on December 12, 2026: the repo's `CONTRIBUTING.md` points to its v2 docs
(`docs/quick-start/`, `docs/specs/compose-and-x-casaos.md`, `docs/specs/assets-and-i18n.md`); CI runs
`.github/actions/validate-compose/scripts/validate_compose.py` (top-level `name` matching
`^[a-z0-9_-]+$`, a reverse-domain `x-casaos.id`, `docker compose config -q`) and the build
(`./scripts/build_dist.sh`), which fails on missing referenced assets or on an architecture the image
doesn't have. The layout follows the newest single-developer additions (Nametag, November 2026).

## What it sets up

- `garage-server`: `ghcr.io/fearmikey/garage-server:X.Y.Z` (amd64, arm64), as `$PUID:$PGID` (the
  ZimaOS user, injected by ZimaOS like `$TZ` and `$AppID`), read-only root filesystem, `tmpfs` on
  `/tmp`, `no-new-privileges`. Published on port `30659`, and `GARAGE_PORT`
  is set to the same number so the setup link in the log shows the right port.
- `garage-server-init`: the same image, run once as root before the server starts. Docker creates a
  missing bind-mount folder as root, so it gives `/data` (and anything in it not owned by `$PUID`) to
  `$PUID:$PGID`, then exits. No extra image to pull. ZimaOS interpolates the compose file twice, so the
  command uses no shell variables (only `$PUID`/`$PGID`, which ZimaOS fills in).
- `GARAGE_ADMIN_USER` and `GARAGE_ADMIN_PASSWORD` are there but blank, so they show up in the app's settings;
  saving them restarts the app, which then creates the first account. ZimaOS interpolates the file, so a `$` in
  the password would be changed: the tips say to leave it out.
- Data in `/DATA/AppData/$AppID/data` → `/data`.
- `x-casaos`: id `io.github.fearmikey.garageserver` (reverse of fearmikey.github.io; never change it),
  category Productivity, title, tagline, description, install tips (first account,
  `GARAGE_BASE_URL`), links, `version`.

`GARAGE_BASE_URL` is not set in the file: ZimaOS can't know the address, and an empty value would be
read as set (see [../unraid/README.md](../unraid/README.md#why-base-url-is-required)). The install tip
asks users to add it.

## Assets

The store wants the files next to the compose file. They are not duplicated here; copy them from
`../truenas/assets/` when submitting:

| In `Apps/GarageServer/` | From |
|---|---|
| `icon.svg` | `packaging/truenas/assets/icon.svg` |
| `screenshot-1.png` | `packaging/truenas/assets/screenshot1-dashboard.png` |
| `screenshot-2.png` | `packaging/truenas/assets/screenshot2-vehicle.png` |
| `screenshot-3.png` | `packaging/truenas/assets/screenshot3-schedule.png` |

The `icon` and `screenshot_link` URLs use the `cdn.jsdelivr.net/gh/IceWhaleTech/CasaOS-AppStore@main/Apps/GarageServer/`
pattern every app there uses; the build rewrites them to its own asset paths. A `thumbnail` is optional
and left out.

## Validated so far

In a checkout of CasaOS-AppStore with the folder and assets copied in:

- `validate_compose.py --app-path GarageServer`: success, 0 errors, 0 warnings.
- `docker compose config` with `PUID=1000 PGID=1000 AppID=garage-server`: the init entrypoint renders as
  `find /data ! -uid 1000 -exec chown 1000:1000 {} +`.

- `./scripts/build_dist.sh`: ends without errors and builds the app for amd64 and arm64.
- Started with `PUID=1000 PGID=1000`: the init container exits 0, the server gets healthy, the log has
  the setup link with port 30659, and everything in `/data` belongs to 1000.

Not done yet: an install on a ZimaOS device.
