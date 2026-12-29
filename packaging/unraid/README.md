# Unraid template (Community Applications)

`garage-server.xml` is a Community Applications (CA) Docker template, Container v2 format.
`ca_profile.xml` is the repository profile CA requires at the root of the template repository.
How to get it listed is in [../STORES.md](../STORES.md#unraid-community-applications); the drafted
support thread is at the end of this file.

Rules checked on December 12, 2026 against the CA submission docs
(<https://ca.unraid.net/submit/help>, linked from <https://docs.unraid.net/community-applications/>)
and the starter repository <https://github.com/unraid/unraid-community-apps-starter>.

## What the template sets up

| | |
|---|---|
| Image | `ghcr.io/fearmikey/garage-server:latest` (CI pushes `latest`, `X.Y.Z` and `X.Y` on `v*` tags, amd64 + arm64), so Unraid's update check sees new releases |
| Port | host `30659` → container `8080`; `WebUI` is `http://[IP]:[PORT:8080]/`, so Unraid follows whatever host port the user picks |
| `/data` | `/mnt/user/appdata/garage-server`, read/write, required |
| `/import` | optional, read-only, advanced; empty by default, and Unraid skips a path with no host folder |
| Variables | `GARAGE_BASE_URL` (required), `GARAGE_ADMIN_USER` and `GARAGE_ADMIN_PASSWORD` (optional, the first account; the password is masked), `GARAGE_SECURE_COOKIES` (`false`/`true`), `GARAGE_KEEP_SNAPSHOTS` and `GARAGE_MAX_UPLOAD_MB` (advanced). `TZ` is not in the template: Unraid adds `TZ` with the server's time zone to every container. Names are the frozen ones from [`../truenas/README.md`](../truenas/README.md#frozen-at-submission) |
| Extra parameters | `--user 99:100 --read-only --tmpfs /tmp --security-opt no-new-privileges` |

### Why `--user 99:100` and not PUID/PGID

The image has no root entrypoint that could read `PUID`/`PGID` and drop privileges; it starts directly
as a non-root user (`USER 10001:10001`). So the user is set with Docker's `--user` in Extra Parameters.

`99:100` is `nobody:users`, the owner Unraid gives a missing host folder when it creates a container:
`emhttp/plugins/dynamix.docker.manager/include/Helpers.php` in unraid/webgui runs `mkdir($hostConfig, 0777)`,
`chown(99)`, `chgrp(100)` for each path. Files the server writes then belong to `nobody:users` like
every other appdata folder, and the share stays editable.

The image works as any uid/gid. Checked in the `Dockerfile` and the code:

- `/app` is made world-readable (`chmod -R a+rX build/install`) and nothing in it is written to.
- `GARAGE_DATA_DIR=/data` is the only folder the app writes to (`Config.kt`); Java's and SQLite's temp
  dirs are `/data/tmp` (`JAVA_OPTS`), created by the entrypoint before the JVM starts.
- Nothing reads `user.home` or `HOME`, so a uid without a `/etc/passwd` entry (like 99) is fine.
- The `HEALTHCHECK` uses `curl`, which runs as the same user.
- `.github/workflows/truenas-catalog.yml` runs the image as `568:568` (also not in `/etc/passwd`) with
  `--read-only --tmpfs /tmp --security-opt no-new-privileges:true`, waits for `healthy`, checks the
  setup link is logged and that every file in `/data` belongs to `568:568`. That run covers the
  same case as 99:100. There is no Docker daemon on the machine that prepared this, so the template
  itself has not been started on Unraid yet; see the checklist in STORES.md.

If someone points `/data` at a folder that already exists and belongs to root, the server can't write
to it. Fix it with `chown -R 99:100 /mnt/user/appdata/garage-server` (or pick a new folder).

### Why Base URL is required

Without `GARAGE_BASE_URL` the server can't know the address users open it at, so the setup link in the
log reads `http://<this-server>:8080/setup?...` (the container port, not Unraid's 30659), and
notification links have no host. A required field makes the user fill it in on the install page.
Blank variables are safe: since Vectura Garage Server 1.0 an empty `GARAGE_*` value counts as unset,
so leaving an optional field (like `GARAGE_IMPORT_FILE`, which users can add as a variable) empty
falls back to the default.

## Installing it before it's in CA

Once the repo is public, on the Unraid server:

```sh
wget -O /boot/config/plugins/dockerMan/templates-user/my-garage-server.xml \
  https://raw.githubusercontent.com/fearmikey/Vectura-Garage-Server/main/packaging/unraid/garage-server.xml
```

Then **Docker › Add Container › Template: garage-server**, fill in **Base URL**, **Admin username** and
**Admin password**, **Apply**, then open the web UI and sign in. Without a username and password, the
container's log (Docker tab, click the icon, **Logs**) has a setup link.

## Template repository layout

CA lists templates from a public GitHub repository with an OSI license, a non-empty `ca_profile.xml` at
the root, and one XML file per app. The starter repository's layout:

```text
unraid-templates/
  README.md
  LICENSE               # MIT
  ca_profile.xml        # this folder's ca_profile.xml
  icon.svg              # ../truenas/assets/icon.svg
  templates/garage-server.xml
```

In that copy, set `<TemplateURL>` to
`https://raw.githubusercontent.com/fearmikey/unraid-templates/main/templates/garage-server.xml`
(the starter README asks for the raw URL of that exact file) and `<Support>` to the forum thread.

## Support thread (draft)

Post it in **Application Support › Docker Containers** (<https://forums.unraid.net/forum/47-docker-containers/>)
before submitting, then put its URL in `<Support>` and `ca_profile.xml` `<Forum>`. New posts there are
held for moderator approval.

Title: `[Support] Vectura Garage Server`

```text
Vectura Garage Server is a self-hosted web dashboard and sync server for Vectura Garage, my vehicle maintenance app
for Android. I wrote both, and this is the support thread for the Unraid template.

What it does
- Vehicles, service history (with receipts and photos), fuel economy, charging, expenses and cost of
  ownership, documents and expiry dates, and Vectura Garage's maintenance schedule, in a browser.
- The app sends its backups to the built-in WebDAV target (or use a watched folder, or upload a ZIP).
- Optional two-way sync: edit, add and delete records in the browser and they reach the phone.
- Optional notifications when service is due or a document expires: browser push, ntfy, Gotify,
  webhook or email.
- No telemetry, no outbound connections unless you turn on notifications or NHTSA recall lookups.

Install
1. Apps tab, search "Vectura Garage Server", Install.
2. Fill in Base URL with the address you'll open it at, e.g. http://192.168.1.10:30659
   (or your HTTPS address behind a reverse proxy, and set Secure cookies to true).
3. Fill in Admin username and Admin password (at least 12 characters), Apply, then open the web UI
   and sign in. There are no default credentials. If you leave them empty, the container's log has a
   one-time setup link ("Finish setup at: ...").
4. On the Backups & settings page, create an app password for your phone and enter the WebDAV URL,
   username and app password in Vectura Garage (Settings > Data, Backup & Sync > WebDAV Cloud Sync).

Details
- Image: ghcr.io/fearmikey/garage-server (amd64 and arm64), source: https://github.com/fearmikey/Vectura-Garage-Server
- Runs as 99:100 with a read-only root filesystem; everything lives in /mnt/user/appdata/garage-server.
- Forgot your password: docker exec garage-server /app/bin/garage-server reset-password prints a
  one-time reset link.
- Docs: https://github.com/fearmikey/Vectura-Garage-Server#readme
- Bugs and feature requests: here or https://github.com/fearmikey/Vectura-Garage-Server/issues

Please include the container log (with the setup token removed) when you report a problem.
```
