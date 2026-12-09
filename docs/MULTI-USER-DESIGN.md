# Garage Server: multiple accounts and vehicle sharing (design)

Status: **proposal, waiting for the owner's choices** (open questions in section 17). No code yet.

Owner request (Dec 8, 2026): "add the option to add an account, share vehicles between accounts on
the same Server, etc".

This design sits on top of what is on `main` plus the two open PRs it has to fit with:

- **#15 `hermes/auth-recovery-mfa`**: recovery codes, `garage-server reset-password`, TOTP
  (`Auth.kt` `AuthStore`, `AuthRoutes.kt`, `Totp.kt`).
- **#16 `hermes/notifications`** (stacked on #15): Web Push, ntfy, Gotify, webhook and SMTP email
  (`NotificationStore.kt`, `Notifications.kt`, `Channels.kt`, `WebPush.kt`, `Mailer.kt`).
- The planned settings sub-pages (`hermes/settings-submenus`, not pushed yet when this was written):
  section 13 says where the new pages go, whatever shape that branch ends up with.

## 1. Summary of the recommendation

- **Separate accounts.** Each account has its own garage: its own backups, sync store, app
  passwords, shared settings, sign-in factors and notification targets. Nobody, the admin
  included, sees another account's data through the UI unless it is shared with them.
- **Per-vehicle sharing in the web dashboard.** An owner shares one vehicle with another account on
  the same server as **view-only** or **can edit**. The recipient reads it (and, with "can edit",
  edits its records) straight from the owner's store; nothing is copied.
- **Phone sync of shared vehicles is phase 2.** It needs changes to the sync protocol and the Garage
  app (section 15), so it waits until web sharing ships and gets used.
- **Accounts are created by the admin or by one-time invite links.** Open sign-up exists as an
  option, off by default, with admin approval.
- **Storage: one directory per account** (`/data/accounts/<id>/`), with a small instance database
  for logins, invites, shares and the audit log. An existing install becomes account #1 by moving
  files, with no data rewritten, no phone reconfigured and a rollback command.

## 2. Goals and non-goals

Goals:

1. More than one person can use one Garage Server, each with a private garage.
2. An owner can share single vehicles with other accounts on the same server, view-only or editable.
3. Upgrading an existing single-user install keeps every backup, synced record, app password and
   setting, and the phone keeps syncing with the same URL, username and app password.
4. The admin can create, disable and delete accounts and issue invites without seeing members' data.
5. #15 (recovery, TOTP) and #16 (notifications) work per account.
6. Secure by default: every route checks the account and share, with tests that try other
   accounts' ids (IDOR).

Non-goals (for now):

- Hosting for strangers or multi-tenant SaaS: still one household, family or small club per server.
- Sharing across servers (federation).
- Encrypting accounts against the server operator. Whoever has shell access to `/data` can read
  every file. The admin boundary is a UI and API boundary, and the docs say so.
- Phone sync of shared vehicles (phase 2, section 15).
- Sharing global things: custom tasks, settings, appearance, notification targets (section 9.8).
- Transferring a vehicle's ownership to another account (open question 13).
- Email-based password reset (follow-up after #16, as already planned).

## 3. Current single-tenant layout (what exists)

Everything below assumes exactly one user. `Store.kt` even says "Users (phase 1: exactly one
admin)", and `Store.adminUsername()` returns the first row of `users`.

### 3.1 Files under `/data` (`Config.kt`)

| Path | Written by | Content |
|---|---|---|
| `/data/server.db` | `Store`, plus `AuthStore` (#15) and `NotificationStore` (#16) on their own connections | server state (tables below) |
| `/data/sync.db` | `SyncStore` | the two-way sync store |
| `/data/snapshots/s<ms>/` | `Ingestor` | an ingested backup: `garage.db` (opened `mode=ro&immutable=1`), `images/`, optional `appearance.json` |
| `/data/snapshots/sync<ms>/` | `SyncMaterializer` | the "Sync" snapshot built from `sync.db` (blobs hard-linked into `images/`) |
| `/data/blobs/<sha[0..2]>/<sha>` | `SyncApi`, `SyncEdit` | synced file contents, content-addressed |
| `/data/latest-backup.zip` | `Ingestor` | the last accepted backup (served back by `GET /dav/garage-backup.zip`) |
| `/data/tmp/` | `Ingestor`, sqlite-jdbc | uploads in progress and native libraries |
| `/import` (read-only, optional) | the user | watched folder polled every 30 s by `watchImportFolder` |

### 3.2 Tables

`server.db`:

| Table | Purpose | Scope in this design |
|---|---|---|
| `users(id, username, pw_hash)` | the one admin | instance (gains columns) |
| `settings(key, value)` | `session_key`, `setup_token`, `current_snapshot`, `sync_live`, `app_appearance`, `accent`, `time_zone`, `date_format`; #15 adds `totp_secret`, `totp_pending_secret`, `totp_last_step`, `reset_token`, `sessions_valid_after`; #16 adds the check interval and last-check keys | split: see 6.4 |
| `shared_settings(key, value, updated_at)` | settings synced with the app (units, currency, windows, …) | account |
| `app_passwords(id, label, hash, created, last_used)` | WebDAV and sync credentials | account |
| `snapshots(id, received, source, schema_version, size, sha256, dir)` | snapshot index; `dir` is relative to `snapshots/` | account |
| `recovery_codes(id, hash, created)` (#15) | one-time recovery codes | instance, per user |
| `notify_channels(kind, enabled, config, last_*)` (#16) | channel settings and secrets; the `webpush` row holds the VAPID key pair | account (VAPID keys move to instance) |
| `push_subscriptions(…)` (#16) | browsers subscribed to Web Push | account |
| `notified_alerts(item_key, status, notified_at)` (#16) | notification dedupe | account |

`sync.db`: `records`, `conflicts`, `devices`, `push_receipts`, `files`, `meta` (seq counter,
client schema, mass-delete state), `local_ids`. All of it belongs to one garage.

### 3.3 Singletons in code

`Application.garageServer` (`Main.kt`) builds exactly one of each: `Store`, `AppSettings`,
`ThemeService` (also published as the static `ThemeService.active`), `Ingestor`, `SyncStore`,
`SyncMaterializer`, `SyncRetention`, and with the open PRs `Account`/`AuthStore` and
`NotificationService`. `data()` opens the one `store.currentSnapshot()`. `/dav/` (`WebDav.kt`) and
`SyncAuth` (`SyncApi.kt`) accept a request when the Basic username equals `store.adminUsername()` and
the password matches any app password. `UserSession` carries only the username.

The core of the work is turning these singletons into per-account objects resolved per request.

## 4. Options

### 4.1 Account models

| | **A. Separate accounts + web sharing (recommended)** | B. A + phone sync of shared vehicles now | C. Household logins into one shared garage |
|---|---|---|---|
| What people get | Private garages; share a car view-only or editable in the browser | Same, and the shared car also appears in the recipient's Garage app | Several logins, one garage, roles admin/editor/viewer |
| Privacy between people | Full (per account) | Full | None: everyone sees every vehicle |
| Phone | Each person syncs their own garage, as today | Recipient's phone also syncs shared cars | Everyone's phone syncs the same garage (conflicts between people's phones go through the existing LWW log) |
| Server work | ~3 to 4 weeks of agent work in 6 to 7 PRs (section 16) | A plus ~1 week server (scoped changes feed, scoped push, per-share cursors) | ~1 to 1.5 weeks (users table with roles, role checks on edit routes, per-user TOTP) |
| Garage app work | None | ~1.5 to 2.5 weeks: second sync source per shared vehicle, read-only UI, keep shared rows out of own push, backups and LubeLogger | None (maybe a username field hint) |
| Ongoing cost | Every new route and feature must decide "account or instance" and pass the authorization test; migration code kept for a few releases | A, plus a second protocol surface in two repos that must stay compatible across app and server versions, plus app UI states (revoked, read-only, owner deleted the car) | Lowest; but if separate garages are wanted later, splitting one shared store is much harder than starting split |
| Risk | Medium (refactor of singletons, migration) | High (sync is the riskiest code in both repos; data from two owners on one phone) | Low |

Why A: it is the only option that gives privacy and sharing, it needs no app release, and B can be
added on top later without redoing anything (section 15). C is cheaper, but it can't do "my car is
mine, my partner's car is theirs, we both see the family van", which is what "share vehicles between
accounts" asks for. The data model in section 6 keeps `users` separate from `accounts`, so
household-style logins (several users in one account, option C) can still be added later as a
small change if wanted.

### 4.2 Account creation

| Option | Pros | Cons |
|---|---|---|
| **Admin creates accounts and/or sends one-time invite links (recommended)** | Admin stays in control; the invitee picks their own password, so the admin never knows it; links expire and work once | Admin has to send the link (no email until SMTP is used for it) |
| Admin-only creation (admin types username and a temporary password) | Simplest | Admin knows the first password; needs a forced change at first sign-in |
| Open sign-up (off by default) | No admin effort | Anyone who can reach the server can create an account and store files; needs rate limits, approval and quotas. Off by default; when on, new accounts wait for admin approval (recommended) |

Recommended: **invite links as the main path, "create account" in the admin page as a shortcut
that generates an invite for a chosen username, open sign-up as an option off by default with
approval required.** One code path (invites) serves all three.

## 5. Roles

Two roles in v1. Roles belong to users; in option A every account has exactly one user.

| Can… | admin | member |
|---|---|---|
| Use their own garage (backups, sync, editing, settings, notifications, app passwords) | yes | yes |
| Share their own vehicles, accept shares | yes | yes |
| Create and revoke invites; create accounts | yes | no |
| See the account list: username, role, created, last sign-in, status, disk used, number of vehicles shared in/out | yes | no |
| Disable or enable an account (disabled = can't sign in, app passwords refused, shares hidden) | yes | no |
| Delete an account (typed confirmation; deletes `/data/accounts/<id>/` and its shares) | yes | no |
| Make a one-time password reset link for another user (same as the reset command) | yes | no |
| Turn off another user's two-step sign-in (after they lost the phone and the codes) | yes | no |
| Change roles; at least one enabled admin must remain | yes | no |
| Instance settings: sign-up mode, invite expiry, import folder target, notification limits, audit log | yes | no |
| **Read another account's vehicles, records, files, settings, notification targets or app passwords** | **no** | no |

The admin cannot read members' data in the UI, even read-only. Every admin action on another
account (reset link, two-step off, disable, delete, role change) goes to the audit log, and the
affected user sees it under Settings › Account › Recent activity. The README says plainly that
the server operator can still read files on disk.

The first user (setup, or the existing user at migration) is admin.

## 6. Data layout

### 6.1 Choice: per-account directories

```
/data/
  server.db                 instance: users, accounts, invites, shares, audit log, instance settings
  tmp/                      native libraries (unchanged)
  backup-before-accounts/   written once by the migration (section 7)
  accounts/
    1/
      account.db            settings, shared_settings, app_passwords, snapshots, notify_*, push_subscriptions, notified_alerts
      sync.db               unchanged schema
      snapshots/            s<ms>/, sync<ms>/  (unchanged format)
      blobs/                unchanged format
      latest-backup.zip
      tmp/                  uploads in progress (same filesystem as snapshots/, so the final rename stays atomic)
    2/
      …
```

Directories are named by the numeric account id, never by username (renames stay cheap, and no
user input reaches a path).

Why directories rather than an `account_id` column in the existing databases:

- **The existing code is already scoped by file.** `Store(file)`, `SyncStore(file)`, `Ingestor`,
  `SyncMaterializer`, `SyncRetention` and `GarageData(dir)` take paths. Giving each account an
  `AccountPaths` (today's `Config` paths rebased to `accounts/<id>/`) lets them run unchanged. An
  `account_id` column would touch every query in `SyncStore` (about 40), `Store`, `AuthStore` and
  `NotificationStore`, and one forgotten `WHERE` is a data leak.
- **Some keys would collide.** `sync.db` `files` has `name` as its primary key, `meta.seq` is one
  counter, `local_ids` ids are per store. All of them would need re-keying.
- **Blobs must not be shared across accounts.** With one content-addressed blob store,
  `POST /api/sync/v1/files/missing` would tell account B that some other account already has a file
  with that SHA-256 (a privacy leak), and retention would need cross-account reference counting.
- **Snapshots are directories anyway**, and the materializer builds one per garage.
- **Account delete, export and backup are directory operations**, and a bug in one account's store
  can't corrupt another's.

Costs, and how they are handled:

- More SQLite connections: two per active account. An `AccountRegistry` opens them lazily and closes
  idle accounts after 30 minutes. At household scale (tens of accounts) this is nothing.
- **Exactly one `SyncStore`, `Store` and `SyncMaterializer` per account per process.** Their
  `@Synchronized` methods and the `meta.seq` counter assume one owner. The registry hands out the
  same instance to every request, including a recipient editing a shared vehicle (section 9).
- Cross-account data (shares, invites, audit) lives in the instance `server.db`, which is small.

### 6.2 Instance `server.db` (new and changed tables)

```sql
meta(k TEXT PRIMARY KEY, v TEXT NOT NULL)            -- layout_version = 2 after migration
accounts(id INTEGER PRIMARY KEY, name TEXT NOT NULL, created INTEGER NOT NULL,
         status TEXT NOT NULL DEFAULT 'active')      -- active | disabled | pending (sign-up awaiting approval)
users(id INTEGER PRIMARY KEY, username TEXT UNIQUE NOT NULL, pw_hash TEXT NOT NULL,
      -- added columns:
      account_id INTEGER NOT NULL REFERENCES accounts(id), role TEXT NOT NULL DEFAULT 'member',
      created INTEGER, last_login INTEGER, sessions_valid_after INTEGER NOT NULL DEFAULT 0,
      display_name TEXT)
user_auth(user_id INTEGER PRIMARY KEY, totp_secret TEXT, totp_pending_secret TEXT,
          totp_last_step INTEGER, reset_token TEXT)  -- #15's settings keys, per user
recovery_codes(id, hash, created, user_id INTEGER NOT NULL)   -- #15 table + user_id
invites(id INTEGER PRIMARY KEY, token_hash TEXT UNIQUE NOT NULL, created_by INTEGER NOT NULL,
        created INTEGER NOT NULL, expires INTEGER NOT NULL, username TEXT, role TEXT NOT NULL DEFAULT 'member',
        note TEXT, used_by INTEGER, used_at INTEGER, revoked_at INTEGER)
shares(id INTEGER PRIMARY KEY, owner_account INTEGER NOT NULL, vehicle_uuid TEXT NOT NULL,
       recipient_account INTEGER NOT NULL, permission TEXT NOT NULL,      -- view | edit
       notify INTEGER NOT NULL DEFAULT 0,                                 -- recipient's opt-in (section 11)
       created_by INTEGER NOT NULL, created INTEGER NOT NULL, vehicle_missing_since INTEGER,
       UNIQUE(owner_account, vehicle_uuid, recipient_account))
audit(id INTEGER PRIMARY KEY, at INTEGER NOT NULL, actor_user INTEGER, account INTEGER,
      action TEXT NOT NULL, target TEXT, detail TEXT, ip TEXT)
settings(key, value)   -- instance keys only: session_key, setup_token, signup_mode, invite_days,
                       -- import_account, vapid keys, notify_member_targets (section 11)
```

`users` keeps its table name and existing columns, so the old code path (and a rollback) still reads
it. `users.account_id` instead of `accounts.user_id` keeps option C possible later.

### 6.3 Per-account `account.db`

The tables that move, unchanged in shape: `settings` (per-account keys), `shared_settings`,
`app_passwords`, `snapshots`, `notify_channels`, `push_subscriptions`, `notified_alerts`.

### 6.4 Which settings keys go where

| Key | Scope |
|---|---|
| `session_key`, `setup_token` | instance |
| `current_snapshot`, `sync_live`, `app_appearance`, `accent`, `time_zone`, `date_format` | account |
| #15 `totp_*`, `reset_token`, `sessions_valid_after` | per user (`user_auth`, `users`) |
| #16 check interval, last check, last result | account |
| #16 VAPID key pair (today inside the `webpush` channel config) | instance (one origin, one application server key); subscriptions stay per account |
| all `shared_settings` keys (units, currency, windows, `default_vehicle`, …) | account |

### 6.5 Code shape

- `AccountRegistry(config)`: `context(accountId)` returns an `AccountContext` with `paths`,
  `store` (account.db), `settings` (`AppSettings`), `sync`, `materializer`, `ingestor`, `theme`,
  `notifications`, and `data()`, all cached per account.
- `call.auth()` replaces `call.user()`: resolves the session to `(user, account, role)` or redirects.
  Pages get the `AccountContext` from it; **no route reads an account id from a form, query or path**.
- `call.shareAccess(shareId, need = VIEW|EDIT)`: loads the share, checks that the signed-in account is
  the recipient (or the owner), the owner account is active, and the permission, then returns the
  owner's `AccountContext` plus the vehicle uuid. Everything under `/shared/…` goes through it.
- `UserSession` carries the user id instead of the username (`id|csrf|issued`). Old cookies (username)
  are accepted once and reissued, so nobody is signed out by the upgrade.
- `ThemeService.active` (static) goes away; `/theme.css` is served per account.
- `SyncRetention`, the folder watcher and `NotificationService` loop over accounts.

## 7. Migration of an existing install to account #1

Runs at startup, before Ktor listens, only when `server.db` has a user and no `meta.layout_version`.
A fresh install creates the new layout directly; setup then creates account #1 as admin.

Promise: **nothing is rewritten, nothing is lost, the phone needs no change.** Big data (snapshots,
blobs) is moved with `rename`, which is instant on one volume. Snapshot `dir` values are relative,
blob paths are content-addressed, and the sync snapshot's hard links survive a rename, so nothing
inside has to change.

Steps, recorded in a journal (`/data/accounts/.migration`) so a crash or kill resumes where it
stopped; each step is idempotent:

1. Refuse to start if a newer layout version is found (downgrade guard), and log what to do.
2. `PRAGMA wal_checkpoint(TRUNCATE)` on `server.db` and `sync.db` (busy timeout, as #15 already sets
   for the reset command).
3. Safety copy: `VACUUM INTO /data/backup-before-accounts/server.db` and `sync.db`, plus a
   `README.txt` saying what they are. These are small; snapshots and blobs are not copied because
   they are moved, never edited.
4. Instance tables: create `meta`, `accounts`, `user_auth`, `invites`, `shares`, `audit`; add the
   new `users` columns; insert account 1 named after the existing username; set that user's
   `account_id = 1`, `role = 'admin'`.
5. `mkdir /data/accounts/1` and rename into it: `sync.db`, `snapshots/`, `blobs/`,
   `latest-backup.zip`. If a rename fails across filesystems (unusual bind mounts), copy, verify
   size and SHA-256, then delete the source.
6. Create `accounts/1/account.db`; `ATTACH` the old `server.db` and copy the per-account tables
   (6.3) and settings keys (6.4); compare row counts per table.
7. Move #15's settings keys into `user_auth`/`users` for user 1 and set `recovery_codes.user_id = 1`.
   Move the VAPID key pair to instance settings.
8. Only after the counts match: drop the moved tables and keys from `server.db`, set
   `layout_version = 2`, remove the journal, write an audit entry and log a one-line summary
   (accounts, snapshots, records, files moved).

What keeps working with no action: the signed-in browser session (same signing key; the cookie is
reissued with the user id), WebDAV and sync from the phone (same `/dav/` and `/api/sync/v1` URLs,
same username, same app passwords; the username now picks the account), recovery codes, TOTP and
notification channels.

Tests: migrate fixture data directories (backup-only install; sync-live install with conflicts and
blobs; install with #15 and #16 state), then check every row, file and hash; kill the migration after
every step and resume; run the full existing test suite against account 1.

### 7.1 Rollback

`garage-server accounts-rollback` (server stopped) turns account 1 back into the legacy layout from
its **current** data, so anything synced after the upgrade is kept: it copies account 1's
`account.db` tables and keys back into `server.db`, puts #15's keys back into `settings`, renames
`sync.db`, `snapshots/`, `blobs/` and `latest-backup.zip` back to `/data`, and sets
`layout_version = 1`. Then the previous image starts as before.

- It refuses when other accounts exist, unless `--drop-other-accounts` (their directories are moved
  to `/data/accounts-dropped/`, not deleted).
- Shares and invites are dropped (they mean nothing in a single-user install).
- Last resort: `/data/backup-before-accounts/` has the exact pre-upgrade databases.
- If someone starts an old image without running the rollback, it sees its `users` row, shows the
  sign-in page and an empty dashboard (the moved data is untouched). A backup the phone uploads in
  that state lands in `/data/snapshots/`; the new version imports such leftovers into account 1 as
  history at its next start. The CHANGELOG and README say to run the rollback command first.

## 8. Invites and sign-up

- Admin › Accounts › **Invite**: optional username (reserved for the invite), role, note, expiry
  (default 7 days, max 30). The server shows the link once: `<base>/invite?token=…`. Only the
  SHA-256 of the token is stored (like #15's reset token). Invites can be revoked.
- `/invite` is public but needs the token (like `/reset` and `/recover` in #15). The page asks for a
  username (if not reserved) and a password (same rules as setup: 12+ characters), then shows the
  new account's recovery codes once, as setup does in #15. Using the invite and creating the account
  is one transaction; a used or expired token shows a plain "This invite link is no longer valid".
- "Create account" is the same thing with the username filled in: it creates an invite, so the admin
  never sets someone else's password.
- **Open sign-up** (instance setting `signup_mode`: `off` (default) | `approval` | `open`): `/signup`
  exists only when not `off`, rate-limited per IP; with `approval` the new account is `pending` (it
  can't sign in) until an admin approves it. The Accounts page shows a badge for pending accounts.
- Usernames: same pattern as setup (`[A-Za-z0-9._-]{3,32}`), unique case-insensitively.
- Later, once SMTP from #16 exists: an "email this invite" button. Not in v1.

## 9. Per-vehicle sharing

### 9.1 Model

A share is one row: owner account, vehicle uuid, recipient account, permission `view` or `edit`,
and the recipient's notification opt-in. Shares are by **vehicle uuid**:

- Sync-live owners: the uuid from `sync.db`.
- Backup-only owners: `vehicles.uuid` from the snapshot, which exists from Garage database v40 (the
  sync migration). Older backups have no stable vehicle id (integer ids change after a phone
  reinstall), so sharing is unavailable there, with the message "Update the Garage app and back up
  again to share vehicles."

Who can share: only the owner. Recipients can't reshare (open question 5). Recipients must be
active accounts on the same server, picked from a list of usernames (shown to signed-in users only
on the share form; open question 16 covers hiding the list).

The recipient can **leave** a share; the owner can change the permission or revoke it at any time.
There's no "accept" step: sharing is between people on the same server who know each other, and the
recipient can leave in one click. The recipient sees "Shared by Michael" on the vehicle.

### 9.2 Reading a shared vehicle

- Recipient's dashboard: own vehicles first, then a **"Shared with me"** group with the owner's
  name and a view-only or can-edit chip. Shared vehicles appear in "Coming up", labeled, but are not
  counted in the recipient's own cost totals, fleet overview or CSV exports (not their money).
- Pages live under `/shared/{shareId}/vehicles/{vehicleId}` with the same tabs as today. The route
  resolves `shareAccess`, opens the **owner's** current snapshot (`GarageData`), and looks up the
  vehicle by uuid. The integer `vehicleId` in the path must match that uuid, or it's a 404. All child
  reads are already by `vehicleId` (`GarageData.rows(table, vehicleId)`, `service`, `fuel`, …), so
  the existing page code renders it with a different context.
- Files: `/shared/{shareId}/files/{name}` serves only names referenced by that vehicle's rows (image
  columns and `attachments[].filename`, the same list `SyncStore.referencedFiles` uses). Today
  `/files/{name}` serves any file in the current snapshot; that stays true only for the account's
  own garage.
- Display: distances, volumes, dates and time zone follow the **viewer's** settings. **Money follows
  the owner's `currency_code`**, because the amounts were entered in it (open question 8). Due-soon
  windows follow the viewer's settings.
- Theme: vehicle accents use `data-v="s<shareId>"` instead of the integer id, so a shared vehicle's
  color can't collide with the viewer's own vehicle 3. Colors come from the owner's data.
- The owner's backup rollback (Backups page) changes what recipients see too; the share page says
  "as of <time of the owner's data>".

### 9.3 Editing a shared vehicle ("can edit")

- Possible only when the owner's garage is **sync-live** (`sync_live`). Edits go into the owner's
  `sync.db` through the owner's `SyncStore.webEdit`, then the owner's materializer rebuilds, so the
  owner's phone pulls the change on its next sync like any browser edit. **Backup-only owners'
  shares are always effectively view-only**: snapshots are immutable and the next backup would
  replace them anyway. The owner can still set "can edit"; it takes effect once they turn on sync, and
  both sides see "view-only until Michael turns on sync in the Garage app".
- What an editor can do: edit the vehicle's own fields (name, plate, odometer, …; open question 4),
  add, edit and delete its child records (service, fuel, charging, mods, supplies, trips, documents,
  intervals, specs, parts, notes, recalls), attach files (stored in the owner's blobs, counted in the
  owner's disk use).
- What an editor can't do: delete the vehicle, merge duplicates, change shares, touch the owner's
  custom tasks, settings, appearance, conflicts, devices, backups or app passwords.
- Server-side checks on every write, not just hidden buttons: the stored record's `vehicleUuid` (or
  the derived key's vehicle part for 1:1 tables) must be the shared uuid, and so must the incoming
  one. A new record gets `vehicleUuid` forced to the shared uuid. Entity names come from the existing
  `EDIT_FORMS` list minus `vehicles` delete and `custom_tasks`.
- The service form's task suggestions come from the owner's custom tasks (read-only), so names match
  what the owner's app offers.

### 9.4 Attribution

Browser edits today use device id `web`. Edits through a share use **`web:u<userId>`**; the owner's
own browser edits become `web:u<ownerUserId>` (plain `web` stays readable for old rows). The device
id is already stored on each record and in the conflict log, so the owner's Sync page can show
"Browser (Jamie)" and each shared vehicle gets a small "Recent changes by others" list from `records`
where `device_id` is another user. The audit log records share-level actions (section 14), not every
field edit.

### 9.5 Conflict rules

Unchanged: per-record last writer wins with the server clock, absent fields kept, the loser written
to the owner's conflict log (`SyncStore.apply`). A browser edit is always based on the current
version, so recipient and owner browser edits don't conflict with each other; an edit can still lose
to the owner's phone pushing an older-based change for the same record, which the owner's conflict
log shows (with "Browser (Jamie)" as the loser) and the owner can restore. The conflict log stays
the owner's; recipients don't see it in v1.

The mass-delete guard (`guardMassDelete`) is per device; a recipient deleting many records gets the
same protection under its own `web:u<id>` device.

### 9.6 Revocation

Deleting the share row takes effect on the next request; nothing caches share decisions beyond one
request. Open pages of the recipient get a 404 and a "This vehicle is no longer shared with you"
page. The recipient's notification dedupe rows for that vehicle are deleted. Records the recipient
already edited stay in the owner's store (they are the owner's data now) with their attribution.

Disabling or deleting the owner account hides all its shares at once (`shareAccess` checks the owner
account's status). Deleting the recipient account deletes their shares.

### 9.7 When the vehicle is deleted

- Sync-live owner deletes the vehicle (browser, or a tombstone from the phone): the share is hidden at
  once (the vehicle is no longer in the owner's snapshot) and `vehicle_missing_since` is set. If the
  vehicle comes back within 7 days (conflict restore, or an undo pushed from the phone), the share
  works again. After 7 days, the same retention job as `SyncRetention` deletes the share row.
- Backup-only owner: if a new backup lacks the vehicle, same rule; restoring an older backup within 7
  days brings it back.
- The owner's Sharing page lists such shares as "vehicle deleted, share removed on <date>".

### 9.8 Not shared

Global entities stay with their account: `custom_tasks` (global in Garage DB v42), shared settings,
appearance and accent, notification targets, app passwords, devices, conflict log, backups history,
CSV exports. A recipient adding a service record on a shared vehicle can pick from the owner's task
suggestions, but can't add to the owner's list.

## 10. Backups (WebDAV, folder, upload) and the sync API

### 10.1 WebDAV and manual upload

- `/dav/` stays one URL for everyone. Basic auth: the **username selects the account**, and the
  password must be one of **that account's** app passwords. PROPFIND and GET return that account's
  `latest-backup.zip`; PUT ingests into that account's snapshots. No Garage app change.
- Manual upload on the Backups page goes to the signed-in account.
- Ingested snapshots stay immutable (`mode=ro&immutable=1`). Shared vehicles from backup-only
  accounts are therefore view-only (9.3).

### 10.2 Watched folder (`/import`)

One instance-level folder. v1: the admin picks which account it feeds (instance setting
`import_account`, default account 1, which matches today). Option: per-account subfolders
`/import/<username>/garage-backup.zip` (open question 9).

### 10.3 Sync API

- Same base path, same headers. `SyncAuth.check` resolves the username to an account and checks only
  that account's app passwords. Its 2-minute cache maps the header hash to the account id, and is
  cleared for an account when one of its app passwords is revoked or the account is disabled (today a
  revoked app password can keep working for up to 2 minutes; this closes that too).
- Every handler then uses that account's `SyncStore`, materializer, settings and theme.
- `/info` is unchanged in v1. Phase 2 adds the `sharedVehicles` feature (section 15).
- Rate limiting for `/login`, `/dav/` and `/api/sync/v1` keys on IP **and** username, so one family
  member's typo on a shared home IP doesn't lock everyone out; a per-IP ceiling stays against
  guessing many usernames.
- App passwords are per account; the Backups page lists only the signed-in account's.

## 11. Notifications (#16) per account

- Channels, subscriptions, the interval and dedupe move to `account.db`, so each person configures
  their own ntfy topic, Gotify app, webhook, email recipients and browsers. The VAPID key pair is
  instance-wide (one origin), subscriptions are per account.
- `NotificationService` runs per account on that account's snapshot, with that account's windows and
  time zone. A change in an owner's snapshot also triggers checks for recipients who opted in on its
  shares.
- **Shared vehicles: opt-in per share by the recipient** (`shares.notify`, off by default; a switch
  on the recipient's Sharing page and on the shared vehicle). The owner keeps getting their own alerts
  as before. Item keys gain the owner account and vehicle uuid, so the same interval on a shared
  vehicle doesn't collide with the recipient's own.
- Outbound connections: AGENTS.md (as amended by #16) allows connections to targets "the admin
  explicitly configured". With members, a member can make the server connect to URLs they choose,
  which is a server-side request forgery risk on a home network (webhook to `http://192.168.1.1/…`).
  Proposal: an instance setting **"Members' notification targets"**: `public addresses only`
  (default: ntfy, Gotify and webhook hosts must resolve to public IPs; private, loopback and
  link-local ranges are refused for non-admins, checked on the resolved address at send time) |
  `any address` | `off`. Redirects are already never followed. The AGENTS.md rule gets one more
  clause in the PR that ships this.
- Email: either each account enters its own SMTP server (today's #16 form), or the admin configures
  server mail once and members only choose recipients (open question 11; recommended: server mail
  set by the admin, with members allowed to use it, because invites and password-reset emails will
  need it anyway).

## 12. Sign-in, recovery and TOTP (#15) per account

- Recovery codes and TOTP are per user (`recovery_codes.user_id`, `user_auth`). Every user sets up
  their own on Settings › Account, and gets codes at the end of the invite flow as at setup.
- Sign-in: `/login` → password → `/login/totp` when that user has TOTP, as #15 does now; the pending
  sign-in state (`PendingLogin`) carries the user id.
- `sessions_valid_after` moves to `users`, so a password reset signs out only that user.
- **`garage-server reset-password <username>`**: prints a one-time reset link for that user. Without
  a username: if there is exactly one user, it works as in #15; otherwise it lists usernames and exits
  with status 2. The reset token lives in `user_auth.reset_token`.
- New commands for a locked-out admin: `garage-server list-users` and
  `garage-server make-admin <username>` (both need shell access, like the reset command; both write
  an audit entry).
- Admin, from the Accounts page: "Make a reset link" for a member (shown once, audit-logged) and
  "Turn off two-step sign-in" for a member. The admin never sees TOTP secrets or codes.
- Disabled accounts: sign-in refused, sessions invalid on the next request, app passwords refused.

## 13. Settings sections

The settings page is being split into sub-pages (`hermes/settings-submenus`). The new pages:

| Section | Who | Content |
|---|---|---|
| **Account** (personal) | everyone | username, display name, sign-in password, two-step sign-in and recovery codes (moved from #15's card), recent activity on my account, delete my account (members; the last admin can't) |
| **Sharing** | everyone | "Vehicles I share": per vehicle, recipients with permission and Revoke; "Share a vehicle" form. "Shared with me": owner, permission, notification switch, Leave |
| **Accounts** (admin) | admin | account list (section 5), Invite / Create account, pending invites with Revoke, pending sign-ups with Approve, sign-up mode, invite expiry, members' notification targets, import folder account |
| **Audit log** (admin; can sit inside Accounts) | admin | filterable list, 90 days |

Today's "Server & account" card splits: the account items go to **Account**, server-wide items go to
the admin-only **Accounts** page or a "Server" page. Everything else on Settings (units, appearance,
dashboard, vehicles, reminders, custom tasks, costs, notifications) stays per account and looks the
same for every user. The phone navbar (Vehicles | Sync | Backups | Settings) doesn't change.

## 14. Security

- **Authorization on every route.** Each route is declared as one of: `public`, `secret-link`
  (`/setup`, `/invite`, `/reset`, `/recover`, `/login/totp`), `account` (signed in; works only on
  that account's context), `share` (goes through `shareAccess`), `admin`, `basic-auth` (`/dav/`,
  `/api/sync/v1`). A test walks Ktor's routing tree and fails when a route isn't declared, so a new
  route can't skip the decision.
- **IDOR tests.** Two accounts (A, B), each with vehicles, records, files, snapshots, app passwords,
  conflicts, devices and notification channels. For every `account` route with an id (vehicle,
  record uuid, snapshot, app password, device, conflict, file name, subscription), B requests A's
  ids and must get **404** (not 403, so existence doesn't leak). Share routes: a revoked share, a
  share for another recipient, a view-only share used for POSTs, an edit share used on another
  vehicle's record (by uuid and by changing `vehicleUuid`), and a file of another vehicle of the
  same owner. Basic auth: A's username with B's app password fails.
- **CSRF** on every new form (session token, as today). Invite and sign-up forms are public and
  carry a per-page token too.
- **Audit log** (`audit` table): sign-in success and failure (per user), password and TOTP changes,
  recovery code use, reset links created (by the command or an admin), invites created, used and
  revoked, accounts created, approved, disabled, deleted, role changes, shares created, changed,
  revoked and left, admin "turn off two-step", migration and rollback. Kept 90 days. Admins see all
  of it; each user sees entries about their own account and shares. No secrets or record contents
  in entries.
- **Admin is not a data reader.** No admin route renders another account's garage. The README and
  the Accounts page say that file access on the host bypasses this.
- **Usernames** are not secret, but they aren't listed publicly: the login page already gives the
  same error for an unknown user and a wrong password. Today `Store.checkUser` returns at once for an
  unknown username, so timing reveals which usernames exist; PR 2 verifies against a dummy Argon2
  hash in that case.
- **Disk use**: per-account usage shown to the admin; quotas are open question 12. Upload size limits
  (`GARAGE_MAX_UPLOAD_MB`, push limits) stay per request.
- Session fixation and reuse: new session id at sign-in; `sessions_valid_after` per user; a disabled
  or deleted user's cookie is refused.

## 15. Phase 2 sketch: phone sync of shared vehicles

Not part of the recommended v1, but v1 must not block it.

What the Garage app does today (`GarageSyncEngine.kt`, `GarageSyncApi.kt` in fearmikey/Garage): one
server cursor in `sync_state`, trigger-fed `sync_outbox` for every table, `collectAll()` pushes all
rows at first sync, `apply()` maps `vehicleUuid` to local ids, `wipeForReplace()` deletes every
table. So a shared vehicle stored in the same Room database would, without changes, be pushed into
the recipient's own account, included in their backups and LubeLogger sync, and wiped or duplicated
on "replace".

Server (additive v1 changes, feature `sharedVehicles` in `/info`):

- `GET /api/sync/v1/shares` → `[{shareId, owner, vehicleUuid, permission, ownerSyncLive}]`.
- `GET /changes?scope=share:<id>&since=<seq>`: the owner's changes filtered to that vehicle and its
  children, with the owner store's `seq` as cursor. Needs an indexed `vehicle_uuid` column on
  `records` (filled from `fields.vehicleUuid` or the derived key; a small `SyncStore` migration).
- `POST /push?scope=share:<id>`: only with `edit` and a sync-live owner; every record must belong to
  that vehicle (same checks as 9.3); vehicle tombstones refused; device id recorded as
  `<deviceId>@u<userId>` for attribution.
- `/files/missing`, `PUT/GET /files/<name>` with the scope: only names referenced by that vehicle.
- A revoked share answers 404 on its scope, and `/shares` no longer lists it.

App:

- A local `sync_origin(vehicleUuid, scope, permission, cursor)` table. Outbox rows of a shared vehicle
  and its children go to that scope's push; own `collectAll()`, backups, WebDAV uploads and LubeLogger
  skip shared vehicles.
- View-only vehicles: edit UI disabled, and outbox rows for them dropped (triggers still fire).
- Revoked or deleted: the app removes the local copy of that vehicle (it was never the user's data)
  and says so once.
- UI: a "Shared by Michael" badge, a Shared vehicles section in Garage Server sync settings with a
  per-vehicle on/off switch (cars can be shared on the web without being pulled to the phone).
- Effort: ~1 week server, ~1.5 to 2.5 weeks app, plus a test matrix across app and server versions.

## 16. Build plan (PRs)

Agent-work estimates, plus review. Each PR is shippable on its own; nothing user-visible changes
until PR 2.

| # | PR | Content | Effort |
|---|---|---|---|
| 1 | Accounts foundation + migration | Instance/account split (`AccountRegistry`, `AccountContext`, `call.auth()`), per-account Store/Sync/Materializer/Ingestor/Theme/Notifications, migration with journal and safety copy, `accounts-rollback`, route classification test. One account only; all existing tests pass against account 1; migration tests on fixture data dirs | 4 to 6 days |
| 2 | Multiple accounts | Roles, invites (`/invite`), Accounts admin page, disable/delete, per-user TOTP and recovery codes, `reset-password <username>`, `list-users`, `make-admin`, audit log, Account settings section, IDOR tests | 3 to 4 days |
| 3 | Per-account WebDAV and sync | Basic auth by username → account, per-account app passwords and cache invalidation, rate limits by IP + username, import folder target; tests with two phones (accounts) syncing at once | 1 to 2 days |
| 4 | Sharing, view-only | `shares` table, Sharing section, "Shared with me" on the dashboard, `/shared/...` pages and files allowlist, owner currency, revoke/leave, vehicle-deleted handling, retention | 3 to 4 days |
| 5 | Sharing, can edit | Edit routes through `shareAccess`, per-write vehicle checks, `web:u<id>` attribution, "recent changes by others", sync-live gating | 2 to 3 days |
| 6 | Notifications for accounts and shares | Per-share opt-in, item keys, owner-change triggers, members' target policy (public addresses only), AGENTS.md clause | 2 days |
| 7 | Optional sign-up | `signup_mode` with approval | 1 day |
| — | Phase 2 | Section 15 | ~1 week server + 1.5 to 2.5 weeks app |

Total for v1 (PRs 1 to 6): about **3 to 4 weeks**. PR 1 is the riskiest; it should land and run on
the R340 for a few days before PR 2. It depends on #15 and #16 being merged first (it moves their
tables).

## 17. Open questions for Michael

1. Which model: **A** (separate accounts + web sharing, phone sync later; recommended), **B** (A plus
   phone sync of shared vehicles now), or **C** (household logins into one shared garage)?
2. Account creation: invite links plus "create account" (which makes an invite) as the main path
   (recommended)? Should open sign-up exist at all, off by default and with admin approval?
3. Admin visibility: the admin sees only usernames, status, last sign-in and disk use, never
   members' vehicles or records (recommended). OK, or do you want a read-only "support view"?
4. "Can edit" sharing: may the recipient edit the vehicle's own fields (name, plate, odometer) and
   delete records, or only add and edit records? Recommended: vehicle fields and records yes, never
   delete the vehicle or change its shares.
5. Resharing: may a recipient share a vehicle onward? Recommended: no, only the owner shares.
6. Sharing only between accounts on the same server (recommended), never across servers?
7. Alerts for shared vehicles: opt-in per share by the recipient, off by default (recommended), or
   should the owner decide?
8. Money on a shared vehicle: in the owner's currency (recommended), or the viewer's?
9. Watched `/import` folder: keeps feeding one account chosen by the admin (default account 1;
   recommended), or per-user subfolders `/import/<username>/`?
10. Members' notification targets: allowed, with private-network addresses refused for members by
    default (recommended)?
11. Email: one server-wide SMTP set by the admin that members can use for their alerts (recommended),
    or each account enters its own mail server?
12. Disk quotas per account: none in v1, usage shown to the admin (recommended), or a limit?
13. Moving a vehicle to another account (sold to a family member): later, or part of this?
14. Phone sync of shared vehicles: phase 2 after web sharing has been used for a while (recommended)?
15. Keep `/data/backup-before-accounts/` until you delete it by hand (recommended), or remove it
    automatically after a release or two?
16. The share form lists the usernames of all active accounts to every signed-in user. OK for a
    household server (recommended), or should the owner type the exact username instead?
