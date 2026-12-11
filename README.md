# Garage Server

A self-hosted **web dashboard and sync server** for the [Garage](https://github.com/fearmikey/Garage)
Android app. Run it on your own homelab, NAS or Raspberry Pi with Docker and see your vehicles,
service history, fuel economy, costs and documents in a browser.

Garage keeps working fully offline without a server. Garage Server can simply read the backups
the app already makes, or, with the optional two-way sync turned on in the app, let you edit
everything in the browser too.

> **Status: proof of concept (0.1.0-poc).** Expect rough edges. Back up your data in the app as usual.

## Features

- **Dashboard** with totals, a "coming up" list of registration/insurance/inspection dates
  (color-coded: expired, due soon, fine) and a card per vehicle.
- **Vehicles** with photo, odometer, average economy and total spent, and the same tabs as
  the app: overview, service, schedule (your custom intervals with next due), fuel, charging,
  expenses (breakdown, by year, cost of ownership), specs, parts (cheat sheet, torque specs,
  supplies), mods (with photos), documents (registration, insurance, inspection, emissions,
  purchase, license and your own documents), recalls, notes and trips. Tabs you hid in Garage
  stay hidden, and empty ones are left out.
- **Service history** grouped by year, searchable, filterable by category, with every
  attached receipt, photo and PDF.
- **Fuel log** with economy per fill-up (partial fills handled) and a trend chart drawn like the
  Garage app's: economy, cost per distance or price per volume over the last 10 fill-ups, 6 months,
  1 year or everything; evenly spaced points, a smooth line with a 3-fill average, and a tooltip
  on hover, tap or arrow keys. Unusual values such as a missed fill-up are marked and left out of
  averages. EV charging log.
- **Dates**: registration, insurance, inspection and emissions expirations.
- **CSV export** of the service history and fuel log.
- **Backup history**: the last 7 backups are kept; switch back to an older one in one click.
- **Two-way sync (optional)** with the app: edit, add and delete any record in the browser
  (vehicles, service with receipts, fuel, charging, schedule, specs, parts, supplies, torque specs,
  mods with photos, registration and insurance, documents, recalls, notes, trips) right from the
  vehicle tabs. The most recent edit wins; overwritten versions stay in a conflict log for 7 days.
- **Your app's colors**: the pages follow the accent color you picked in Garage, including your
  phone's wallpaper colors (Material You), and each vehicle's own color. Or pick one of the app's
  palettes under Settings › Appearance.
- **Settings like the app's**: units, currency (the app's list), theme (system/light/dark), dashboard
  cards and default vehicle, tabs hidden by default, reminder windows (what counts as due soon or
  expiring soon), cost options and mileage rate. They sync with the app when it uses Garage Server
  sync. Server-only: accent override, time zone, date format and your sign-in password.
- Works on phones; light and dark mode follow the system unless you pick one.

## How data gets in

Any of these, and you can use several:

1. **WebDAV from the app (recommended).** Garage Server has a built-in WebDAV target. In Garage,
   open **Settings › Data, Backup & Sync › WebDAV Cloud Sync** and enter the URL, username and
   an app password shown on the server's **Backups & settings** page. Garage then uploads its
   backup on its normal schedule.
2. **Watched folder.** Mount a folder that already receives `garage-backup.zip` (for example a
   Nextcloud or Syncthing folder) at `/import`. New backups are picked up within a minute.
3. **Manual upload.** Export a backup in the app and upload the ZIP on the **Backups & settings**
   page, with a progress bar.

## Quick start

```sh
mkdir garage-server && cd garage-server
curl -O https://raw.githubusercontent.com/fearmikey/Garage-Server/main/docker-compose.yml
docker compose up -d
docker compose logs garage-server   # shows the one-time setup link
```

Open the setup link, create your account, then create an **app password** for your phone on the
**Backups & settings** page.

The container stores everything in `/data` (the `./data` folder next to the compose file). It runs
as uid 10001 by default but works as any uid/gid that can write `/data`; if that folder must belong
to another user, set `user:` in the compose file.

### Building from source

```sh
docker build -t garage-server .
# or, with JDK 21:
./gradlew installDist && GARAGE_DATA_DIR=./data build/install/garage-server/bin/garage-server
```

## Installing on TrueNAS

A Garage Server app in the TrueNAS Community catalog is planned for the first release (a draft lives
in [`packaging/truenas/`](packaging/truenas/)). Until then, install it as a custom app:

1. Create a dataset for the data, e.g. `tank/apps/garage-server`, and give the `apps` user
   (uid/gid 568) write access to it (**Datasets › Edit Permissions**, or set owner `apps:apps`).
2. **Apps › Discover Apps › ⋮ › Install via YAML**, name it `garage-server`, and paste:

   ```yaml
   services:
     garage-server:
       image: ghcr.io/fearmikey/garage-server:latest
       restart: unless-stopped
       user: "568:568"
       ports:
         - "30655:8080"
       volumes:
         - /mnt/tank/apps/garage-server:/data
         # Optional: a folder that already receives garage-backup.zip.
         # - /mnt/tank/nextcloud/garage-backups:/import:ro
       environment:
         TZ: America/Chicago
         # GARAGE_BASE_URL: https://garage.example.com
         # GARAGE_SECURE_COOKIES: "true"
       read_only: true
       tmpfs:
         - /tmp
       security_opt:
         - no-new-privileges:true
   ```

   Change the paths, port and time zone to yours. Use an existing host path; TrueNAS ixVolumes are
   only available to catalog apps.
3. Open the app's logs (**Apps › garage-server › Logs**) and follow the one-time setup link
   (`Finish setup at: ...`). Set `GARAGE_BASE_URL` to the address you use so the link and the
   WebDAV URL in the UI are right, and `GARAGE_SECURE_COOKIES` to `"true"` when it is reached only
   over HTTPS (for example through Nginx Proxy Manager).

The image has a built-in health check on `/healthz`, so TrueNAS shows the app as healthy once it is
up.

## Configuration

| Variable | Default | Meaning |
|---|---|---|
| `GARAGE_BASE_URL` | (none) | Public address, e.g. `https://garage.example.com`. Used in the setup link and the WebDAV URL shown in the UI. |
| `GARAGE_SECURE_COOKIES` | `false` | Set `true` when the server is only reached over HTTPS. |
| `GARAGE_KEEP_SNAPSHOTS` | `7` | How many backups to keep. |
| `GARAGE_MAX_UPLOAD_MB` | `1024` | Largest accepted backup. |
| `GARAGE_IMPORT_DIR` | `/import` | Watched folder (only used if it exists). |
| `GARAGE_IMPORT_FILE` | `garage-backup.zip` | File name to watch for. |
| `GARAGE_PORT` | `8080` | Port inside the container. |
| `TZ` | system | Default time zone for dates (Settings › Server & account can override it). |

## Security

- **Sign-in is required** for everything. There is no default password: the first start prints
  a one-time setup link to the log.
- The phone uses **app passwords** (one per device, revocable), never your sign-in password.
- Passwords are hashed with Argon2id; sessions use signed, HttpOnly, SameSite=Strict cookies;
  forms are CSRF-protected; failed sign-ins are rate limited.
- Optional **two-step sign-in** with an authenticator app (TOTP), and one-time **recovery codes**
  (Settings › Sign-in security). The Garage app keeps using its app password either way.
- The server makes **no outbound connections**: no telemetry, no analytics, no CDNs.
- It speaks plain HTTP inside the container. **Put it behind HTTPS** (Nginx Proxy Manager, Caddy,
  Traefik) or reach it over a private network such as Tailscale, and set
  `GARAGE_SECURE_COOKIES=true` when it's HTTPS only.
- Uploaded backups are checked before use (ZIP paths, size limits, SQLite integrity) and opened
  read-only; they are never changed. Browser edits go only to the sync store (`/data/sync.db`).

## Recovering access

**Recovery codes.** Setup shows 10 one-time recovery codes (download them as a .txt file). On the
sign-in page, **Forgot password?** takes your username and one code and lets you set a new password;
a code also works instead of an authenticator code. Each code works once. Settings › Recovery codes
shows how many are left and creates new ones (the old ones stop working).

**Reset link from the server.** Without a recovery code, whoever can run commands on the server
can create a one-time reset link (valid for 30 minutes, works while the server runs):

```sh
# Docker / Docker Compose (container name from docker-compose.yml)
docker exec garage-server /app/bin/garage-server reset-password

# TrueNAS SCALE: Apps › garage-server › Shell (or the container's shell), then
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
command again replaces the earlier link.

## Compatibility

Garage Server reads the Garage database inside the backup. It supports Garage database versions
30 and newer. Backups from a newer app than the server knows still open, with a notice to update
the server image.

## Development

```sh
./gradlew test        # unit and HTTP tests
./gradlew run         # runs on :8080 with data in /data (set GARAGE_DATA_DIR to change)
```

See [docs/DESIGN.md](docs/DESIGN.md) for the design and roadmap, and [AGENTS.md](AGENTS.md) for
contributor rules.

## License

MIT, same as Garage. See [LICENSE](LICENSE). Icons are adapted from
[Feather Icons](https://feathericons.com) (MIT).
