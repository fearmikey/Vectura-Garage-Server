<h1 align="center"><img src="docs/readme/header.svg" width="100%" alt="Vectura Garage Server"></h1>

<p align="center">
  <a href="https://github.com/fearmikey/Vectura-Garage-Server/releases/latest"><img src="https://img.shields.io/github/v/release/fearmikey/Vectura-Garage-Server?style=flat-square&color=3D5AFE&labelColor=0D1024&label=release" alt="Latest release"></a>
  <a href="https://github.com/fearmikey/Vectura-Garage-Server/pkgs/container/garage-server"><img src="https://img.shields.io/badge/image-amd64%20|%20arm64-16A9D3?style=flat-square&labelColor=0D1024" alt="image amd64 | arm64"></a>
  <img src="https://img.shields.io/badge/hosted%20by-you-A43DF5?style=flat-square&labelColor=0D1024" alt="hosted by you">
</p>

<p align="center">
  <a href="#how-it-fits-together">How it fits together</a> ·
  <a href="#features">Features</a> ·
  <a href="#install">Install</a> ·
  <a href="#quick-start">Quick start</a> ·
  <a href="#configuration">Configuration</a> ·
  <a href="#security">Security</a>
</p>

A self-hosted **web dashboard and sync server** for the [Vectura Garage](https://github.com/fearmikey/Vectura-Garage)
Android app. Run it on your own homelab, NAS or Raspberry Pi with Docker and see your vehicles,
service history, fuel economy, costs and documents in a browser.

Vectura Garage keeps working fully offline without a server. Vectura Garage Server can simply read the backups
the app already makes, or, with the optional two-way sync turned on in the app, let you edit
everything in the browser too.

> **Get the app:** Vectura Garage is free and open source on
> [F-Droid](https://f-droid.org/packages/com.fearmikey.garage/) and
> [GitHub releases](https://github.com/fearmikey/Vectura-Garage/releases/latest). Source code:
> [fearmikey/Vectura-Garage](https://github.com/fearmikey/Vectura-Garage).

> **Status: proof of concept (0.1.0-poc).** Expect rough edges. Back up your data in the app as usual.

<p align="center"><img src="packaging/truenas/assets/screenshot1-dashboard.png" width="85%" alt="Dashboard with vehicles and upcoming service"></p>

<p align="center">
  <img src="packaging/truenas/assets/screenshot2-vehicle.png" width="42%" alt="Vehicle page">
  <img src="packaging/truenas/assets/screenshot3-schedule.png" width="42%" alt="Maintenance schedule">
</p>

<p align="center"><img src="docs/readme/divider.svg" width="100%" alt=""></p>

## How it fits together

```mermaid
%%{init: {"theme": "base", "themeVariables": {"primaryColor": "#DDE1FF", "primaryTextColor": "#00105C", "primaryBorderColor": "#3D5AFE", "lineColor": "#6F83FF", "edgeLabelBackground": "#DDE1FF"}}}%%
flowchart LR
    app["📱 Vectura Garage app"]
    server["🗄️ Your server"]
    web["🖥️ Any browser"]
    app -- "backups (WebDAV, folder or upload)" --> server
    app <-- "two-way sync (optional)" --> server
    server <-- "dashboard" --> web
```

<p align="center"><img src="docs/readme/divider.svg" width="100%" alt=""></p>

## Features

- **Dashboard** with totals, a "coming up" list of overdue and due-soon service plus
  registration/insurance/inspection dates (color-coded: overdue/expired, due soon, fine) and a
  card per vehicle.
- **Vehicles** with photo, odometer, average economy and total spent, and the same tabs as
  the app: overview, service, schedule (Vectura Garage's built-in maintenance schedule
  for the vehicle plus your custom intervals: last done, next due, status; ignored tasks listed), fuel, charging,
  expenses (breakdown, by year, cost of ownership and cost per mile or km, filtered like the
  app's Cost of Ownership: All Time, This Year, Last Year, 12 Months or 6 Months), specs, parts
  (cheat sheet with the app's estimated parts and fluids until you save your own, torque specs,
  supplies), mods (with photos), documents (registration, insurance, inspection, emissions,
  purchase, license and your own documents with their category, date and attached photos and PDFs), recalls, notes and trips. Tabs you hid in Vectura Garage
  stay hidden, and empty ones are left out.
- **Service history** grouped by year, searchable, filterable by category, with every
  attached receipt, photo and PDF.
- **Fuel log** with economy per fill-up (partial fills handled) and a trend chart drawn like the
  Vectura Garage app's: economy, cost per distance or price per volume over the last 10 fill-ups, 6 months,
  1 year or everything; evenly spaced points, a smooth line with a 3-fill average, and a tooltip
  on hover, tap or arrow keys. Unusual values such as a missed fill-up are marked and left out of
  averages. EV charging log.
- **Fast photos**: cards and thumbnails load small, upright copies of your phone photos (made once
  and kept on the server, without location data), cached by the browser; tap a photo for the original.
- **Vehicle cards** with a small fuel graph: the latest economy and how it compares with the
  vehicle's average ("3% better than average"), the last 10 fill-ups with the average as a dashed
  line, and a link to the fuel log. Electric vehicles show energy use from their charging log.
- **Dates**: registration, insurance, inspection and emissions expirations.
- **CSV export** of the service history, fuel log, charging log and mods (all vehicles or one), and
  a **PDF service report** per vehicle (the app's "Vehicle Service & History Book": overview with
  the cover photo, care investment, recall status, parts, mods, optional fuel & charging log and the
  full service history) with the app's export options: the four "Included sections" switches and
  an Open / Serviced checklist per recall campaign.
- **Fleet costs**: what every vehicle cost in a year (or all time), by fuel & charging, service &
  repairs, mods, documents/insurance/registration, other recurring costs and tolls & parking, with
  cost per mile and fleet totals, as a page, PDF and CSV. The numbers match each vehicle's Expenses tab.
- **Backup history**: the last 7 backups are kept; switch back to an older one in one click.
- **Download a backup** (garage owners): the Backups page downloads the data the garage shows now
  as a dated `garage-backup-<date>.zip`, the same layout the app exports, so you can restore it in Vectura Garage
  (Settings › Data, Backup & Sync › Import backup) or upload it again. With two-way sync it includes
  the edits made in the browser.
- **Erase all data in a garage** (garage owners, Backups page › Danger zone): deletes every backup
  and the backup history, synced records, photos and files, and the activity list, after you type
  the garage's name to confirm. The garage, its members and roles, and its settings stay. Every
  app password for that garage is revoked (for all members), so phones syncing with it are
  disconnected and must be paired again (Settings › Connect a phone); nothing can send the old data
  back. It can't be undone, so download a backup first.
- **Two-way sync (optional)** with the app: edit, add and delete any record in the browser
  (vehicles, service with receipts, fuel, charging, schedule, specs, parts, supplies, torque specs,
  mods with photos, registration and insurance, documents, recalls, notes, trips) right from the
  vehicle tabs. The most recent edit wins; overwritten versions stay in a conflict log for 30 days.
- **Your app's colors**: the pages follow the accent color you picked in Vectura Garage, including your
  phone's wallpaper colors (Material You), and each vehicle's own color. Or pick one of the app's
  palettes under Settings › Appearance.
- **Settings like the app's**: units, currency (the app's list), theme (system/light/dark), dashboard
  cards and default vehicle, tabs hidden by default, reminder windows (what counts as due soon or
  expiring soon), cost options and mileage rate. They sync with the app when it uses Vectura Garage Server
  sync. Server-only: accent override, time zone, date format, online lookups and your sign-in password.
- **Recall lookup and VIN decode (optional, off by default)**, like the app: with Settings ›
  Server › Online lookups on, the Recalls tab lists NHTSA's campaigns for the vehicle's year, make
  and model with the status you set (Open, Serviced / Completed, Does Not Affect Vehicle; it syncs
  to the app), and the vehicle form gets a **Decode VIN** button that fills in year, make, model,
  trim and specs.
- **Notifications (optional, off by default)** when service is due or overdue and when a document
  is about to expire: browser push, ntfy, Gotify, a webhook or email. See [Notifications](#notifications).
- **Single sign-on (optional, off by default)** for the web pages with Authentik, Keycloak, Authelia,
  Pocket ID or another OpenID Connect provider: "Sign in with ..." buttons on the sign-in page, linking
  from Settings (never matched by email), optional account creation and admin group, and an optional
  "SSO only" mode. Phones keep using app passwords. See [docs/OIDC.md](docs/OIDC.md).
- **Several people on one server** (Settings › People): the admin creates an account or an invite
  link (shown once, with a QR code; the person picks their own password, so the admin never knows it),
  disables and re-enables accounts, makes one-time reset links, turns off someone's two-step sign-in
  grants or removes admin, and deletes accounts (the garage waits 7 days in the trash and can be
  restored until then; people can also delete their own account). Invite links work with single
  sign-on too. Everyone has their own private garage, and nobody (admins included)
  can open a garage they aren't a member of. An audit log (Settings › Audit, kept 90 days) records who
  changed what.
- Works on phones; light and dark mode follow the system unless you pick one; can be added to the
  Home Screen.

<p align="center"><img src="docs/readme/divider.svg" width="100%" alt=""></p>

## How data gets in

Any of these, and you can use several:

1. **WebDAV from the app (recommended).** Vectura Garage Server has a built-in WebDAV target. In Vectura Garage,
   open **Settings › Data, Backup & Sync › WebDAV Cloud Sync** and enter the URL, username and
   an app password shown on the server's **Backups & settings** page. Vectura Garage then uploads its
   backup on its normal schedule.
2. **Watched folder.** Mount a folder that already receives `garage-backup.zip` (for example a
   Nextcloud or Syncthing folder) at `/import`. New backups are picked up within a minute.
3. **Manual upload.** Export a backup in the app and upload the ZIP on the **Backups & settings**
   page, with a progress bar.

<p align="center"><img src="docs/readme/divider.svg" width="100%" alt=""></p>

## Install

| Platform | How |
|---|---|
| Docker / Docker Compose (any Linux box, Raspberry Pi) | [Quick start](#quick-start) |
| TrueNAS SCALE | [Installing on TrueNAS](#installing-on-truenas), from the Community app catalog |
| Unraid | [Installing on Unraid](#installing-on-unraid); a Community Applications listing is planned |
| ZimaOS / CasaOS | [Installing on ZimaOS or CasaOS](#installing-on-zimaos-or-casaos); an App Store listing is planned |
| Umbrel | [Installing on Umbrel](#installing-on-umbrel); a community app store is planned |
| Home Assistant OS / Supervised | [Installing as a Home Assistant add-on](#installing-as-a-home-assistant-add-on) |

The image (`ghcr.io/fearmikey/garage-server`) is multi-arch (amd64, arm64). Store packages and how they
get submitted: [`packaging/STORES.md`](packaging/STORES.md).

## Quick start

```sh
mkdir garage-server && cd garage-server
curl -O https://raw.githubusercontent.com/fearmikey/Vectura-Garage-Server/main/docker-compose.yml
docker compose up -d
docker compose logs garage-server   # shows the one-time setup link
```

Open the setup link and create your account (or set `GARAGE_ADMIN_USER` and `GARAGE_ADMIN_PASSWORD`
before the first start and sign in with those), then create an **app password** for your phone on the
**Backups & settings** page.

The container stores everything in `/data` (the `./data` folder next to the compose file): `server.db`
(account, app passwords, server settings) and one folder per garage, `garages/<id>/` (that garage's
sync store, backups and files; today there is one, `garages/1/`). It runs
as uid 10001 by default but works as any uid/gid that can write `/data`; if that folder must belong
to another user, set `user:` in the compose file.

### Building from source

```sh
docker build -t garage-server .
# or, with JDK 21:
./gradlew installDist && GARAGE_DATA_DIR=./data build/install/garage-server/bin/garage-server
```

## Installing on TrueNAS

Vectura Garage Server is in the TrueNAS app catalog, in the
[Community train](https://apps.truenas.com/catalog/vectura-garage-server_community/).

1. Open **Apps › Discover Apps**, search for **Vectura Garage Server** and click **Install**. If it
   isn't listed, click **Refresh Catalog** first.
2. Set these, and leave the rest as it is:
   - **Timezone**.
   - **Base URL**: the address you open the server at, e.g. `http://192.168.1.10:30705`. It makes the
     setup link and the WebDAV address shown in the pages right.
   - **Secure Cookies**: only when you always reach the server over HTTPS, for example through a
     reverse proxy.
   - **Data Storage**: an ixVolume (the default), or **Host Path** to keep the data in a dataset of your
     own.
   - **Enable Import Folder**: optional, for a folder that already receives `garage-backup.zip`.
3. Create your account. To skip the logs, add `GARAGE_ADMIN_USER` and `GARAGE_ADMIN_PASSWORD` (at least 12
   characters) under **Additional Environment Variables** when you install, then open the **Web UI** and
   sign in. Otherwise open the app's logs from its **Workloads** card and follow the one-time setup link
   (`Finish setup at: ...`). Without a Base URL, put your server's address in place of `<this-server>`.

The default port is 30705. Other settings from [Configuration](#configuration), such as
`GARAGE_KEEP_SNAPSHOTS`, go under **Additional Environment Variables**. New versions show up as an app
update in TrueNAS.

If you installed it as a custom app before it was in the catalog, that install keeps working.

## Installing on Unraid

A template for Community Applications is ready in [`packaging/unraid/`](packaging/unraid/); once it is
listed, search the **Apps** tab for Vectura Garage Server. Until then, load the template by hand:

1. In the Unraid terminal:

   ```sh
   wget -O /boot/config/plugins/dockerMan/templates-user/my-garage-server.xml \
     https://raw.githubusercontent.com/fearmikey/Vectura-Garage-Server/main/packaging/unraid/garage-server.xml
   ```

2. **Docker › Add Container**, pick **garage-server** under Template, fill in **Base URL** (the address
   you'll open it at, e.g. `http://192.168.1.10:30659`), **Admin username** and **Admin password** (at
   least 12 characters), and **Apply**.
3. Open the web UI and sign in. If you left the username or password empty, the container's log (click its
   icon › **Logs**) has a setup link.

It runs as `99:100` (`nobody:users`) with a read-only root filesystem and keeps everything in
`/mnt/user/appdata/garage-server`.

## Installing on ZimaOS or CasaOS

An app for the ZimaOS/CasaOS App Store is ready in [`packaging/casaos/`](packaging/casaos/). Until it
is in the store, use **App Store › Custom Install › Import** with
[`packaging/casaos/GarageServer/docker-compose.yml`](packaging/casaos/GarageServer/docker-compose.yml).
It listens on port 30659 and keeps its data in `/DATA/AppData/garage-server/data`. In the app's
settings, fill in `GARAGE_ADMIN_USER` and `GARAGE_ADMIN_PASSWORD` (at least 12 characters, no `$`), save, then
open it and sign in (or use the setup link in the app's logs). Also add the environment variable `GARAGE_BASE_URL` with the address you use.

## Installing on Umbrel

A community app store for umbrelOS is prepared in [`packaging/umbrel/`](packaging/umbrel/). Once it is
published, add its URL under **App Store › ⋯ › Community App Stores** and install Vectura Garage Server from
there. It opens at `http://umbrel.local:30659` behind your Umbrel login; sign in with the
username and password Umbrel shows for the app. The phone's WebDAV and sync paths skip the Umbrel login and
use an app password instead.

## Installing as a Home Assistant add-on

This repository is also a Home Assistant add-on repository (Home Assistant OS or Supervised):

1. **Settings › Add-ons › Add-on Store › ⋮ › Repositories**, add
   `https://github.com/fearmikey/Vectura-Garage-Server`.
2. Install **Vectura Garage Server**, set **Base URL** on the **Configuration** tab (e.g.
   `http://homeassistant.local:8080`), **Admin username** and **Admin password**, start it, open the web
   interface and sign in.

It listens on port 8080 (changeable under **Network**) with its own login, not in the Home Assistant
sidebar, and its data is part of Home Assistant backups. Each add-on version runs the server release
with the same number. Details: [`packaging/homeassistant/garage-server/DOCS.md`](packaging/homeassistant/garage-server/DOCS.md).

<p align="center"><img src="docs/readme/divider.svg" width="100%" alt=""></p>

## Configuration

| Variable | Default | Meaning |
|---|---|---|
| `GARAGE_BASE_URL` | (none) | Public address, e.g. `https://garage.example.com`. Used in the setup link and the WebDAV URL shown in the UI. |
| `GARAGE_ADMIN_USER`, `GARAGE_ADMIN_PASSWORD` | (none) | The first account: username (3 to 32 letters, digits, dots, dashes or underscores) and password (at least 12 characters). Only used while the server has no account; later changes have no effect. Without them the log shows a setup link. |
| `GARAGE_SECURE_COOKIES` | `false` | Set `true` when the server is only reached over HTTPS. |
| `GARAGE_KEEP_SNAPSHOTS` | `7` | How many backups to keep. |
| `GARAGE_MAX_UPLOAD_MB` | `1024` | Largest accepted backup. |
| `GARAGE_IMPORT_DIR` | `/import` | Watched folder (only used if it exists). |
| `GARAGE_IMPORT_FILE` | `garage-backup.zip` | File name to watch for. |
| `GARAGE_PORT` | `8080` | Port inside the container. |
| `GARAGE_DATA_DIR` | `/data` | Where everything is stored (`server.db`, `sync.db`, `snapshots/`, `blobs/`, `tmp/`). The only folder the server writes to. |
| `TZ` | system | Default time zone for dates (Settings › Server can override it). |
| `GARAGE_OIDC_ISSUER` | (none) | Optional single sign-on provider: its issuer URL. Needs `GARAGE_OIDC_CLIENT_ID`; providers can also be added in Settings › Server. |
| `GARAGE_OIDC_CLIENT_ID` | (none) | Client ID of that provider. |
| `GARAGE_OIDC_CLIENT_SECRET` | (none) | Its client secret (empty for a public client). |
| `GARAGE_OIDC_NAME` | `SSO` | Button label: "Sign in with <name>". |
| `GARAGE_OIDC_ID`, `GARAGE_OIDC_SCOPES`, `GARAGE_OIDC_AUTO_CREATE`, `GARAGE_OIDC_ADMIN_GROUP`, `GARAGE_OIDC_GROUPS_CLAIM`, `GARAGE_OIDC_ALLOW_INSECURE` | | Redirect URI id (`sso`), scopes (`openid profile email`), account creation (`false`), admin group, groups claim (`groups`), plain-http issuers (`false`). See [docs/OIDC.md](docs/OIDC.md). |

These names and the `/data` and `/import` paths stay stable: the TrueNAS, Unraid, ZimaOS/CasaOS,
Umbrel and Home Assistant packages set them.

## Security

- **Sign-in is required** for everything. There is no default password: the first account comes
  from `GARAGE_ADMIN_USER` and `GARAGE_ADMIN_PASSWORD` if you set them, or from a one-time setup link in the log.
- The phone uses **app passwords** (one per device, revocable), never your sign-in password.
- Passwords are hashed with Argon2id; sessions use signed, HttpOnly, SameSite=Strict cookies;
  forms are CSRF-protected; failed sign-ins are rate limited.
- Optional **two-step sign-in** with an authenticator app (TOTP), and one-time **recovery codes**
  (Settings › Sign-in & security). The Vectura Garage app keeps using its app password either way.
- **Accounts are made by invite only**: an admin's one-time link (stored as a SHA-256 hash, valid 1 to
  30 days, rate limited) lets the person choose their own password. The last active admin can't be
  disabled or demoted, and admins can't open other people's garages.
- Optional **single sign-on** (OpenID Connect, Authorization Code + PKCE, signed ID tokens checked
  against the provider's keys). Single sign-on skips this server's two-step sign-in: the provider does
  MFA. [docs/OIDC.md](docs/OIDC.md).
- The server makes **no outbound connections** unless you turn on a notification channel, and then
  only to the targets you entered (and your browsers' push services), or turn on online lookups
  (then only the year, make and model for recalls, or the VIN you decode, go to NHTSA), or add a single
  sign-on provider (then only its discovery document, keys and token endpoint). No telemetry, no analytics,
  no update checks, no CDNs.
- It speaks plain HTTP inside the container. **Put it behind HTTPS** (Nginx Proxy Manager, Caddy,
  Traefik) or reach it over a private network such as Tailscale, and set
  `GARAGE_SECURE_COOKIES=true` when it's HTTPS only.
- Uploaded backups are checked before use (ZIP paths, size limits, SQLite integrity) and opened
  read-only; they are never changed. Browser edits go only to the sync store (`/data/garages/<id>/sync.db`).
- Resized photo copies (`/data/garages/<id>/cache/thumbs/`) carry no EXIF data, so no GPS position;
  the original, with its metadata, is only sent when you open or download the photo.

## Upgrading from a version before garages

The first start of a version with garages moves the data in `/data` into `/data/garages/1/` once,
before the web server starts (the log shows each step and a summary line). It first makes a full
backup in `/data/backup-before-accounts/`: hard links, so it needs almost no extra space when `/data`
is one filesystem (it checks the free space first and refuses to start, saying how much is missing,
when there isn't enough). Nothing is deleted from the old tables until every row count and file hash
matched. If the server stops in the middle, the next start finishes the job. Keep the backup folder
until you are happy with the upgrade, then delete it by hand.

To go back to the previous version, stop the server and run the rollback **before** starting the
older image (it keeps everything synced since the upgrade):

```sh
docker compose stop garage-server
docker compose run --rm garage-server /app/bin/garage-server accounts-rollback
# TrueNAS: stop the app, then run the same command in a one-off container with the same /data volume.
```

`/data/backup-before-accounts/README.txt` explains how to restore that backup by hand as a last resort.

## Recovering access

**Recovery codes.** Setup shows 10 one-time recovery codes (download them as a .txt file). On the
sign-in page, **Forgot password?** takes your username and one code and lets you set a new password;
a code also works instead of an authenticator code. Each code works once. Settings › Sign-in & security
shows how many are left and creates new ones (the old ones stop working).

**Reset link from the server.** Without a recovery code, whoever can run commands on the server
can create a one-time reset link (valid for 30 minutes, works while the server runs):

```sh
# Docker / Docker Compose (container name from docker-compose.yml)
docker exec garage-server /app/bin/garage-server reset-password

# TrueNAS SCALE: open the app's shell (Apps › your Vectura Garage Server app › Workloads), then
/app/bin/garage-server reset-password
# or from the TrueNAS host shell:
sudo docker exec $(sudo docker ps -qf name=garage-server) /app/bin/garage-server reset-password

# From source
GARAGE_DATA_DIR=./data build/install/garage-server/bin/garage-server reset-password
```

It prints `<GARAGE_BASE_URL>/reset?token=...` (or `http://localhost:<port>/...` when
`GARAGE_BASE_URL` isn't set: replace the host with your server's address). The page sets a new
password and signs out every session. Two-step sign-in stays on unless you tick **Also turn off
two-step sign-in** (for a lost phone). Using the link is written to the server log. Running the
command again replaces the earlier link. With several accounts, add the username:
`garage-server reset-password <username>`. An admin can also make a reset link for someone else in
the browser (Settings › People › ⋮ › Make reset link); it is shown once and works the same way.

**No working admin left?** `garage-server list-users` lists the accounts (admin, status, last
sign-in), and `garage-server make-admin <username>` makes one of them a server admin again (and
enables it if it was disabled). Run them the same way as `reset-password`; both are written to the
audit log.

**Single sign-on broken?** If **SSO only** is on and the provider is down, run
`garage-server sso-only off` the same way (password sign-in works again), or use a reset link: with
SSO only on it signs you in right away.

<p align="center"><img src="docs/readme/divider.svg" width="100%" alt=""></p>

## Notifications

**Settings › Notifications** sends a message when a custom service interval is due soon or overdue
and when a registration, insurance, inspection or other document date is expiring or has expired.
It uses the windows from **Settings › Vehicles & reminders**, so it matches what the dashboard shows. The
server checks at startup, after each new backup or sync, and every 6 hours (1 to 24, adjustable),
and sends one message per check listing only what is new: each item notifies once when it becomes
due soon, once when it is overdue, and again only after it was fine in between.

Every channel is **off until you turn it on**, has **Save & send test**, and shows its last result.
Saved passwords and tokens are never shown again (leave the field blank to keep them).

| Channel | What you enter |
|---|---|
| **Browser (Web Push)** | Turn it on, then **Subscribe this browser** on each phone or computer. No app or account needed. |
| **ntfy** | Server (blank = ntfy.sh), topic, optional access token or username/password, priority. |
| **Gotify** | Server address and an application token. |
| **Webhook** | Any URL, plus an optional signing secret. |
| **Email** | SMTP host, port, security (none, STARTTLS, TLS), optional username/password, from, to. |

Set `GARAGE_BASE_URL` so ntfy, Gotify, email and webhook messages link back to the right page.

### Web Push needs HTTPS

Browsers only allow push notifications on **https://** pages (or `http://localhost`), so reach
Vectura Garage Server through your HTTPS reverse proxy to subscribe. On **iPhone and iPad** (iOS/iPadOS
16.4 or newer), first add Vectura Garage Server to the Home Screen (Share › Add to Home Screen), open it
from there, then subscribe. Messages travel end-to-end encrypted through your browser's push
service (Google for Chrome/Android, Mozilla for Firefox, Apple for Safari); that is the only
third party involved, and only when you subscribe a browser. Clicking a notification opens the
vehicle it is about.

### Webhook format

`POST` with `Content-Type: application/json`, `X-Garage-Event: reminders` (or `test`), and, when a
secret is set, `X-Garage-Signature: sha256=<hex HMAC-SHA256 of the raw body with the secret>`:

```json
{
  "event": "reminders",
  "version": 1,
  "sentAt": "2026-12-08T15:00:00Z",
  "title": "2 Vectura Garage reminders",
  "message": "2021 Ford F-150: Oil change overdue (due at 10,000 mi; now 10,250 mi)\n2021 Ford F-150: Registration expires on Dec 20, 2026 (in 12 days)",
  "url": "https://garage.example.com/g/1/vehicles/1",
  "alerts": [
    {
      "vehicle": { "id": 1, "key": "8c1f…", "name": "2021 Ford F-150" },
      "kind": "maintenance",
      "item": "Oil change",
      "status": "overdue",
      "dueDate": null,
      "dueOdometer": 10000,
      "odometer": 10250,
      "distanceUnit": "mi",
      "text": "2021 Ford F-150: Oil change overdue (due at 10,000 mi; now 10,250 mi)",
      "url": "https://garage.example.com/g/1/vehicles/1?tab=schedule"
    }
  ]
}
```

`kind` is `maintenance` or `document`; `status` is `due_soon`, `overdue`, `expiring` or `expired`;
`dueDate` is `YYYY-MM-DD` in the server's time zone; distances are in your display unit; `url`
fields are `null` without `GARAGE_BASE_URL`; `vehicle.key` is stable across backups (the sync
uuid when there is one). Redirects are not followed; answer with any 2xx status.

## Compatibility

Vectura Garage Server reads the Vectura Garage database inside the backup. It supports Vectura Garage database versions
30 and newer. Backups from a newer app than the server knows still open, with a notice to update
the server image.

<p align="center"><img src="docs/readme/divider.svg" width="100%" alt=""></p>

## Development

```sh
./gradlew test        # unit and HTTP tests
./gradlew run         # runs on :8080 with data in /data (set GARAGE_DATA_DIR to change)
```

See [docs/DESIGN.md](docs/DESIGN.md) for the design and roadmap, and [AGENTS.md](AGENTS.md) for
contributor rules.

## License

MIT, same as Vectura Garage. See [LICENSE](LICENSE). Icons are adapted from
[Feather Icons](https://feathericons.com) (MIT).
