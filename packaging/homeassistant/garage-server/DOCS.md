# Vectura Garage Server

A self-hosted web dashboard and sync server for Vectura Garage, the vehicle maintenance app for
Android: vehicles, service history with receipts and photos, fuel economy, charging, expenses,
documents and the maintenance schedule in a browser, with optional two-way sync to the phone.

## Installation

1. **Settings › Add-ons › Add-on Store › ⋮ › Repositories**, add
   `https://github.com/fearmikey/Vectura-Garage-Server` and close the dialog.
2. Find **Vectura Garage Server** in the store and **Install** it. The first install builds a small
   layer on top of the published image, so it takes a minute.
3. On the **Configuration** tab, set **Base URL** to the address you will open it at, e.g.
   `http://homeassistant.local:8080` (use your Home Assistant's IP address if `.local` names don't
   resolve on your phone). Fill in **Admin username** and **Admin password** (at least 12 characters):
   they create your account. Save.
4. **Start** it, open the web interface and sign in. There are no default credentials. If you left the
   username or password empty, follow the one-time setup link (`Finish setup at: ...`) in the **Log** tab.
5. Create an app password for your phone (**Settings › Connect a phone** shows a QR code that
   Vectura Garage scans), or set up WebDAV backups in the app.

The add-on has its own login; it is not tied to your Home Assistant users. It is reached on its own
port (8080, changeable under **Network**), not through the Home Assistant sidebar.

## Configuration

| Option | Meaning |
|---|---|
| Base URL | Public address of the add-on. Used in the setup link, the phone's "Scan to connect" code and the WebDAV address shown in the UI. Empty: the address the page was opened with. |
| Admin username, Admin password | The first account. Only used while the add-on has no account: changing them later has no effect, change your password in the web interface instead. |
| Secure cookies | Turn on when the add-on is reached only over HTTPS, e.g. through a reverse proxy. |

The time zone comes from Home Assistant (Settings › Server in the add-on can override it).

## Data and backups

Everything lives in the add-on's data folder (accounts, synced data, uploaded backups and photos).
Home Assistant backups include it; the add-on is stopped for a moment while a backup runs so the
SQLite databases are copied consistently. Temporary files and the photo thumbnail cache are left out.

## Updates

Each add-on version runs the server release with the same number, so an add-on update is a server
update. Release notes: <https://github.com/fearmikey/Vectura-Garage-Server/blob/main/CHANGELOG.md>.

## Support

Report problems at <https://github.com/fearmikey/Vectura-Garage-Server/issues>.
