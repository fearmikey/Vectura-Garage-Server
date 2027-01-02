# Vectura Garage Server: multiple accounts and household garages (design)

Status: **approved by the owner (Dec 9, 2026)**: every recommendation in section 18 was accepted. No code
yet: implementation starts after #14 to #17 are merged.

Owner decisions this design follows (Dec 8, 2026):

1. **Both models.** Every account has a **private garage**, and there are **household garages**
   that several accounts belong to.
2. **Web dashboard first.** Syncing household vehicles into another member's Garage phone app is
   **phase 2** and needs app changes. The data model must be ready for it now (section 15).
3. Design doc now. Code waits until the open PRs (#14 TrueNAS prep, #15 recovery and TOTP,
   #16 notifications, #17 settings sub-pages) are merged.

This replaces the earlier draft on this branch (separate accounts plus per-vehicle shares). Its
research on the current code is kept. The sharing model changed to garages with members.

## 1. Summary

- **A garage is the unit of ownership.** Every vehicle and its records, files, backups, sync
  store and conflict log belong to exactly one garage. Accounts are people; they reach garages
  through **memberships** with a role: **owner**, **editor** or **viewer**.
- **Private garage:** made with every account, exactly one member (its owner), can't be shared.
  **Household garage:** made by any account, any number of members, at least one owner.
- **Vehicles live in one garage. To share a car, move it (or copy it) into a household.** No
  per-vehicle shares. Section 4.2 has the trade-offs.
- **Accounts:** the server admin creates them with one-time invite links (default 7-day expiry).
  Self-registration exists but is off by default, and needs admin approval when on. The admin
  manages accounts but **can't open garages they aren't a member of**.
- **Storage: one directory per garage** (`/data/garages/<id>/`) with today's file formats
  unchanged (`sync.db`, `snapshots/`, `blobs/`). One instance `server.db` holds people, garages,
  memberships, app passwords, invites and the audit log. An existing install becomes account #1
  with private garage #1 by **renaming** files after a full hard-link backup. Nothing is
  rewritten, and the phone keeps its URL, username and app password.
- **Auth:** sessions are per user. TOTP, recovery codes and `sessions_valid_after` are per user.
  App passwords belong to a user **and one garage**: old Garage apps keep syncing the private
  garage with no change.
- **Pages move under `/g/<garageId>/…`**, with a garage switcher in the top bar. Old URLs redirect
  to the private garage. Every route is classified and covered by an authorization matrix test.
- **Settings split three ways:** per user (units, theme, date and time, reminder windows, alerts),
  per garage (currency, mileage rate, default hidden tabs, custom tasks, members) and per server
  (SMTP, Web Push keys, sign-up, accounts).
- About **3.5 to 4.5 weeks** of agent work in 7 PRs for the web version. Phase 2 (phones) adds
  about 1 week of server work and 1.5 to 2.5 weeks of app work.

## 2. Goals and non-goals

Goals:

1. Several people use one Vectura Garage Server. Each has a private garage nobody else sees.
2. People share vehicles through household garages with owner, editor and viewer roles.
3. Upgrading an existing install keeps every backup, synced record, file, app password, setting,
   recovery code and notification channel. The phone keeps syncing with no change.
4. The admin creates, disables and deletes accounts and invites people without reading their data.
5. #15 (recovery, TOTP), #16 (notifications) and #17 (settings sub-pages) each get a clear per-user,
   per-garage or per-server home.
6. Secure by default: every route checks the user and the garage membership, with tests that use
   other people's ids (IDOR).
7. Phase 2 (household vehicles on members' phones) fits without a second migration.

Non-goals (for now):

- Hosting for strangers or SaaS. It's still one family, household or small club per server.
- Sharing across servers (federation).
- Encryption against the server operator. Whoever has shell access to `/data` can read every file.
  The admin boundary is a UI and API boundary, and the docs say so.
- Per-vehicle shares (section 4.2).
- Phone sync of household vehicles alongside a private garage (phase 2, section 15).
- Email-based password reset (already planned as a follow-up to #16; it becomes per user here).

## 3. What exists today

Everything assumes one user and one dataset. `Store.kt` has `users(id, username, pw_hash)` and
`adminUsername()` returns the first row.

### 3.1 Files under `/data` (`Config.kt`, `SyncMaterializer.kt`)

| Path | Written by | Content |
|---|---|---|
| `server.db` | `Store`; with #15 also `AuthStore`, with #16 `NotificationStore` (same file, own connections) | server state (3.2) |
| `sync.db` | `SyncStore` | two-way sync store |
| `snapshots/s<ms>/` | `Ingestor` | an ingested backup: `garage.db` (opened `mode=ro&immutable=1`), `images/`, optional `appearance.json` |
| `snapshots/sync<ms>/` | `SyncMaterializer` | the "Sync" snapshot built from `sync.db`, blobs hard-linked into `images/` |
| `blobs/<sha[0..2]>/<sha>` | `SyncApi`, `SyncEdit` (`Config.blobFile`) | synced files by SHA-256 |
| `latest-backup.zip` | `Ingestor` | last accepted backup, served by `GET /dav/garage-backup.zip` |
| `tmp/` | `Ingestor`, `SyncApi`, `SyncEdit`, sqlite-jdbc | uploads in progress, native libraries |
| `/import` (read-only, optional) | the user | watched folder (`watchImportFolder`, every 30 s) |

### 3.2 Tables

`server.db`, with the scope each table gets in this design:

| Table | Today | New scope |
|---|---|---|
| `users(id, username, pw_hash)` | the one admin | instance, gains columns |
| `settings(key, value)` | `session_key`, `setup_token`, `current_snapshot`, `sync_live`, `app_appearance`, `accent`, `time_zone`, `date_format`; #15 adds `totp_secret`, `totp_pending_secret`, `totp_last_step`, `reset_token`, `sessions_valid_after`; #16 adds `notify_interval_hours`, `notify_last_check`, `notify_last_result` | split (section 13) |
| `shared_settings(key, value, updated_at)` | settings synced with the app | split per user and per garage (section 13) |
| `app_passwords(id, label, hash, created, last_used)` | WebDAV and sync credentials | instance, bound to user + garage |
| `snapshots(id, received, source, schema_version, size, sha256, dir)` | snapshot index; `dir` relative to `snapshots/` | per garage |
| `recovery_codes(id, hash, created)` (#15) | one-time codes | instance, per user |
| `notify_channels(kind, enabled, config, last_*)` (#16) | channel config and secrets; `email` row holds SMTP settings and recipients; `webpush` row holds the VAPID key pair | split: SMTP and VAPID per server, targets per user |
| `push_subscriptions` (#16) | subscribed browsers | per user |
| `notified_alerts(item_key, status, notified_at)` (#16) | dedupe | per user and garage |

`sync.db` (`records`, `conflicts`, `devices`, `push_receipts`, `files`, `meta`, `local_ids`) belongs
entirely to one dataset: it becomes per garage, schema unchanged.

### 3.3 Singletons in code

`Application.garageServer` (`Main.kt`) builds one `Store`, `AppSettings`, `ThemeService` (also the
static `ThemeService.active`), `Ingestor`, `SyncStore`, `SyncMaterializer` and `SyncRetention`;
#15 adds `Account`/`AuthStore`, #16 `NotificationService`. `data()` opens
`store.currentSnapshot()`. `/dav/` (`WebDav.kt`) and `SyncAuth` (`SyncApi.kt`) accept a request when
the Basic username equals `store.adminUsername()` and the password matches **any** app password.
`UserSession` holds only the username (`user|csrf|issuedMs`).

The core of the work is turning these singletons into per-garage and per-user objects resolved on
each request.

## 4. Concepts

### 4.1 People, garages, roles

| Term | Meaning |
|---|---|
| **Account** (user) | A person who signs in: username, password, TOTP, recovery codes, personal settings, notification targets. One account = one person. |
| **Server admin** | An account flag (`users.is_admin`), not a garage role. Manages accounts, invites, server settings and the audit log. Has a private garage like everyone else. |
| **Garage** | The unit of ownership: vehicles, records, files, backups, sync store, conflict log, devices, garage settings. Kind `private` or `household`. |
| **Membership** | (account, garage, role). |

Garage roles:

| Can… | owner | editor | viewer |
|---|---|---|---|
| See vehicles, records, files, costs, schedule; export CSV | yes | yes | yes |
| Get notifications for the garage (per-user switch) | yes | yes | yes |
| Add, edit and delete records and vehicles in the browser; restore conflicts | yes | yes | no |
| Move or copy a vehicle **into** this garage | yes | yes | no |
| Move a vehicle **out** of this garage | yes | no | no |
| Sync a phone with this garage (app password bound to it) | yes | yes | no |
| Sync a phone with this garage as one of several (app password for all my garages, section 15) | yes | yes | read-only |
| Garage settings (name, currency, mileage rate, hidden tabs, custom tasks) | yes | custom tasks only | no |
| Invite, remove and change members; change roles | yes | no | no |
| Upload or roll back backups, forget devices, merge duplicates | yes | no | no |
| Delete the garage | yes | no | no |
| Leave the garage | yes, unless last owner | yes | yes |

- **Private garage:** created with the account, named "<username>'s garage", exactly one membership
  (owner). It can't get other members or be deleted except with the account. Sharing means moving
  a vehicle into a household. Keeping "private" strict makes it easy to explain and to test.
- **Household garage:** any account creates one (open question 3) and becomes its owner. More
  owners are allowed; the last owner can't leave or be demoted.
- An admin who isn't a member sees a household's name, member count and disk use, never its data.

### 4.2 Can a vehicle be in more than one garage?

| | **A. One garage per vehicle; move or copy (recommended)** | B. Per-vehicle shares across garages |
|---|---|---|
| Model | `vehicle → garage` is 1:1. "Move to garage…" and "Copy to garage…" actions | A vehicle stays in its garage; share rows grant other accounts or garages view or edit on it |
| Authorization | One check per request: membership role in the garage in the URL | Membership **or** a share, per vehicle, per record (child records must be checked against the shared vehicle uuid), per file |
| Storage | Fits per-garage stores directly | Reads and writes cross stores; edits go into another garage's `sync.db` |
| Phase 2 (phones) | A phone syncs whole garages: one cursor per garage, the existing `/changes` feed | Needs a filtered changes feed per vehicle (new indexed `vehicle_uuid` column), scoped push, per-share cursors |
| Notifications | Per garage membership | Per share, plus per garage |
| Costs and totals | Per garage, one currency | Mixed sources in one dashboard (two currencies, whose totals?) |
| What people lose | "My car is mine but my partner sees it" means moving it into a household both belong to, where the partner also sees the other household cars | Nothing |
| Effort | Move/copy: ~2 days | ~5 to 7 days for the web, plus more in phase 2 |

I recommend **A**. Households cover the real case ("we both see the family van"), the
authorization rule stays one line, and phase 2 becomes "sync more than one garage" rather than a
second sync protocol. Per-vehicle shares can still be added later on top of A if a real need shows
up (the old draft of this doc is in git history).

### 4.3 Moving and copying a vehicle

- **Who:** owner of the source garage, plus owner or editor of the target. Within one person's
  memberships only (no "push into a garage I'm not in").
- **Copy** reads the vehicle and its records from the source's `sync.db` when its pages show synced
  data (that also has fields and tables of newer app versions), else from its **current snapshot**
  (`GarageData`), so it works for backup-only private garages too (snapshots stay read-only). It
  writes new rows into the target's `sync.db` through `SyncStore.webEdit`, in one transaction that
  checks every record and file before it is kept.
- **Move** = copy + delete in the source. The delete is a normal web delete (tombstones), so the
  source garage must be **sync-live** (`sync_live`). For a backup-only private garage the page says
  "Copied. Delete it in the Vectura Garage app to finish the move", because the next backup would bring it
  back otherwise. Both sync stores are locked from the first read to the delete, so a phone can't add
  a record in between. A move is refused while a file the records use isn't on the server: deleting
  the original could lose it.
- **Target:** synced or still empty. A garage that shows uploaded backups can't receive a vehicle,
  because its pages would switch to synced data and hide the backup's vehicles.
- **New uuids.** The copy gets new uuids (vehicle and every child, derived keys rebuilt from the
  new vehicle uuid). Reusing uuids would make phase 2 phones see a tombstone in one garage and a
  create in another for the same uuid, and the order would decide whether the car survives.
  The new vehicle uuid is made with the confirmation page, so a form sent twice makes one copy.
- **LubeLogger links are dropped.** The app deletes a record whose linked LubeLogger record it can't
  find; unlinked, it matches the record again or adds it as new.
- **Files** are hard-linked from the source `blobs/` into the target `blobs/` (copy when hard links
  fail). Each garage keeps its own blob store (section 14.3). A file whose name the target already
  uses for other contents gets a new name in the copy.
- History stays behind: the conflict log and old snapshots remain in the source garage.
- Audit entry in both garages' activity lists. The server's audit log names the garages, not the vehicle.
- Code: `VehicleTransfer.kt` (the work), `VehicleTransferPages.kt` (pages, `garage:owner`).

### 4.4 "Assigned to" label (#93)

- A household vehicle can name one active member who drives it. Owners and editors set it, viewers
  see it, on the vehicle card and the vehicle page.
- **It is a label, not a per-vehicle share** (section 4.2, option B): no route, query or permission
  looks at it. Everyone in the household keeps seeing every vehicle; separate access means separate
  households.
- Kept in the garage's `state.db` (`vehicle_assignments`) by vehicle uuid. It isn't in the snapshot
  or `sync.db`, so phones and backups don't have it and the app needs no change. A vehicle shown
  from a backup older than database version 40 has no uuid and can't be assigned.
- Cleared when the person leaves or is removed, and when the vehicle is deleted or moved. A copy
  starts unassigned.
- Private garages don't have it: they have one member.

## 5. Account management

### 5.1 Creating accounts

| Path | How | Default |
|---|---|---|
| **Invite link (main path)** | Admin › Accounts › Invite: optional reserved username, admin flag, optional household membership (garage + role), note, expiry (default 7 days, max 30). The link `<base>/invite?token=…` is shown once; only its SHA-256 is stored (like #15's reset token). The invitee picks username and password, then gets recovery codes as in #15's setup | on |
| **"Create account"** | Same as an invite with the username filled in. The admin never sets someone else's password | on |
| **Self-registration** | `/signup`, server setting `signup_mode`: `off` (default) / `approval` / `open`. With `approval` the account is `pending` until the admin approves. Rate-limited per IP | off |

One code path (invites) serves all three. Usernames keep the setup rules
(`[A-Za-z0-9._-]{3,32}`, unique case-insensitively); passwords 12+ characters. Invites can be
revoked; a used, expired or revoked link shows "This invite link is no longer valid" (no detail).

**Joining a household** (existing accounts): an owner adds a member by exact username and role. The
person sees a pending invitation (top-bar badge, Garages page) and accepts or declines; nothing
appears in their switcher before that. Owners can't create new accounts unless the admin allows it
(open question 4); an admin invite can carry a household membership instead.

### 5.2 Disable and delete

- **Disable:** sign-in refused, existing sessions refused on the next request, app passwords
  refused (sync cache cleared), notifications stop. Data and memberships stay. Households keep
  working for other members. Reversible.
- **Delete** (admin, or the user themself; typed confirmation):
  - The private garage directory moves to `/data/trash/garage-<id>-<ms>/` and is purged after
    7 days (open question 7). The admin can restore it within that time.
  - Household memberships are removed. **Blocked** while the user is the last owner of a household
    that still has other members: promote someone or delete the household first. A household with
    no other members goes to the trash with the private garage.
  - Records the user wrote in households stay (household data), attributed "deleted user".
  - App passwords, sessions, recovery codes, TOTP, notification targets and subscriptions are
    deleted at once. The audit log keeps entries with the username frozen as text.
- The last enabled admin can't be disabled, deleted or demoted.

### 5.3 Can the admin read private garages?

**No**, decided in the design, not just the UI: no route renders a garage for someone without a
membership, admin or not. The admin sees per account: username, admin flag, status, created, last
sign-in, number of garages, disk use. Per household: name, members, disk use.

Why: people will put insurance cards, registration scans and home addresses in their garage, and
in a family server the admin is a relative, not a support desk. A read-only "support view" would
need its own audit trail and still be a privacy surprise. The honest limit goes into the README and
the Accounts page: whoever runs the server can read `/data` from the host, so this protects against
curiosity in the UI, not against the operator.

What the admin can do for a locked-out user: make a one-time reset link (shown once, audit-logged,
the user sees it in their activity list), turn off their two-step sign-in, disable, delete.

## 6. Data layout

### 6.1 Choice: one directory per garage

```
/data/
  server.db                  instance: users, garages, memberships, app passwords, invites, audit, settings
  tmp/                       native libraries (unchanged)
  backup-before-accounts/    written once by the migration (section 7)
  trash/                     deleted garages, purged after 7 days
  garages/
    1/                       account #1's private garage (the old single-user data)
      state.db               garage settings, snapshot index
      sync.db                unchanged schema
      snapshots/             s<ms>/ and sync<ms>/, unchanged format
      blobs/                 unchanged format
      latest-backup.zip      private garages only
      tmp/                   uploads in progress (same filesystem as snapshots/, so the final rename stays atomic)
    2/
      …
```

Directories are named by numeric garage id, never by a name or username, so no user input reaches
a path. The per-garage database is `state.db`, not `garage.db`, to avoid confusion with the
snapshot file of that name.

Why directories and not one database with a `garage_id` column:

| | **Per-garage directories (recommended)** | One DB with `garage_id` |
|---|---|---|
| Code change | `Store`, `SyncStore`, `Ingestor`, `SyncMaterializer`, `SyncRetention`, `GarageData` already take files or `Config` paths: they run unchanged on a rebased `GaragePaths` | Every query in `SyncStore` (~40), `Store`, `AuthStore`, `NotificationStore` gains a `WHERE garage_id = ?`; one forgotten clause is a leak |
| Keys | Unchanged | `files.name` PK, `meta.seq` counter, `local_ids` ids, `records(entity, uuid)` PK all need re-keying |
| Snapshots | Already directories with a relative `dir` and a `garage.db` opened read-only. An ingested backup is one phone's whole app: it maps naturally to one garage | Same directories anyway; only the index moves |
| Blob privacy | Separate blob stores: `/files/missing` can't reveal another garage's files | Shared content-addressed store leaks existence (14.3) unless keyed per garage |
| Delete, export, backup, restore | Directory operations | Row surgery across tables |
| Fault isolation | A corrupt `sync.db` hurts one garage | All garages |
| Cost | More SQLite files and connections | One file |
| Cross-garage queries ("all my vehicles") | Open each garage the user belongs to (households have few garages) | One query |

Costs, handled:

- A `GarageRegistry` opens a garage's connections lazily and closes idle ones after 30 minutes. At
  household scale (tens of garages) this is nothing.
- **Exactly one `SyncStore`, `Store` (state.db) and `SyncMaterializer` per garage per process.**
  Their `@Synchronized` methods and `meta.seq` assume one owner, so the registry hands the same
  instances to every request and background job.

### 6.2 Instance `server.db`

```sql
meta(k TEXT PRIMARY KEY, v TEXT NOT NULL)          -- layout_version = 2 after the migration
users(id INTEGER PRIMARY KEY, username TEXT UNIQUE NOT NULL, pw_hash TEXT NOT NULL,
      -- added:
      is_admin INTEGER NOT NULL DEFAULT 0, status TEXT NOT NULL DEFAULT 'active', -- active|disabled|pending
      display_name TEXT, created INTEGER, last_login INTEGER,
      sessions_valid_after INTEGER NOT NULL DEFAULT 0)                          -- #15, per user
user_auth(user_id INTEGER PRIMARY KEY, totp_secret TEXT, totp_pending_secret TEXT,
          totp_last_step INTEGER, reset_token TEXT)                            -- #15 keys, per user
recovery_codes(id INTEGER PRIMARY KEY, user_id INTEGER NOT NULL, hash TEXT NOT NULL, created INTEGER NOT NULL)
user_settings(user_id INTEGER NOT NULL, key TEXT NOT NULL, value TEXT NOT NULL, updated_at INTEGER NOT NULL,
              PRIMARY KEY(user_id, key))                                       -- personal keys (section 13)
garages(id INTEGER PRIMARY KEY, kind TEXT NOT NULL,                            -- private|household
        name TEXT NOT NULL, created INTEGER NOT NULL, created_by INTEGER,
        status TEXT NOT NULL DEFAULT 'active')                                 -- active|trashed
memberships(garage_id INTEGER NOT NULL, user_id INTEGER NOT NULL, role TEXT NOT NULL, -- owner|editor|viewer
            status TEXT NOT NULL DEFAULT 'active',                             -- active|invited
            notify INTEGER NOT NULL DEFAULT 1, created INTEGER NOT NULL, invited_by INTEGER,
            PRIMARY KEY(garage_id, user_id))
app_passwords(id INTEGER PRIMARY KEY, user_id INTEGER NOT NULL, garage_id INTEGER NOT NULL,
              label TEXT NOT NULL, hash TEXT NOT NULL, created INTEGER NOT NULL, last_used INTEGER,
              scope TEXT NOT NULL DEFAULT 'garage')                            -- garage | all (phase 2)
invites(id INTEGER PRIMARY KEY, token_hash TEXT UNIQUE NOT NULL, created_by INTEGER NOT NULL,
        created INTEGER NOT NULL, expires INTEGER NOT NULL, username TEXT, is_admin INTEGER NOT NULL DEFAULT 0,
        garage_id INTEGER, garage_role TEXT, note TEXT, used_by INTEGER, used_at INTEGER, revoked_at INTEGER)
notify_targets(id INTEGER PRIMARY KEY, user_id INTEGER NOT NULL, kind TEXT NOT NULL,  -- ntfy|gotify|webhook|email
               enabled INTEGER NOT NULL DEFAULT 0, config TEXT NOT NULL, last_at INTEGER, last_ok INTEGER, last_message TEXT)
push_subscriptions(…, user_id INTEGER NOT NULL)                                -- #16 table + user_id
notified_alerts(user_id INTEGER NOT NULL, garage_id INTEGER NOT NULL, item_key TEXT NOT NULL,
                status TEXT NOT NULL, notified_at INTEGER NOT NULL, PRIMARY KEY(user_id, garage_id, item_key))
audit(id INTEGER PRIMARY KEY, at INTEGER NOT NULL, actor_user INTEGER, actor_name TEXT, garage_id INTEGER,
      action TEXT NOT NULL, target TEXT, detail TEXT, ip TEXT)
settings(key TEXT PRIMARY KEY, value TEXT NOT NULL)  -- server keys only (section 13)
```

Constraints enforced in code and by tests: a private garage has exactly one membership, role owner;
every household has at least one active owner; each user has exactly one private garage.

`users` keeps its name and columns so a rollback (7.2) still reads it. App passwords live in the
instance database because the Basic-auth check must find the user and garage before opening any
garage.

### 6.3 Per-garage `state.db`

`settings(key, value)` for garage keys (`current_snapshot`, `sync_live`, `currency_code`,
`mileage_reimbursement_rate`, `default_hidden_tabs`; section 13 has the full split), `snapshots`
(unchanged shape) and `activity(at, user_id, action, detail)`, the garage's own short change list
for members (who moved a car in, who joined). Custom tasks are already rows in `sync.db`, so they
are per garage for free.

### 6.4 Code shape

- `GarageRegistry(config)`: `context(garageId)` returns a cached `GarageContext` with `paths`,
  `state` (`Store` on state.db), `sync`, `materializer`, `ingestor`, and `data()`.
- `call.auth()` replaces `call.user()`: resolves the session to a `Principal(user, isAdmin)` or
  redirects to `/login`.
- `call.garage(need: Role)`: reads `{gid}` from the path, loads the **active** membership of the
  signed-in user, checks `role >= need` and the garage status, and returns the `GarageContext`.
  Missing membership → **404** (not 403, so ids don't reveal which garages exist). It is the only
  way a route gets a `GarageContext`; no route reads a garage id from a form or query.
- `UserSession` carries the user id (`u<id>|csrf|issued`). A legacy cookie (username) is accepted
  once, matched to the user, and reissued, so nobody is signed out by the upgrade.
- `ThemeService.active` (static) goes away. Theme CSS becomes `/g/<gid>/theme.css`: the **user's**
  accent and app appearance plus the **garage's** vehicle colors, content-hash versioned as today.
- `SyncRetention`, the folder watcher and `NotificationService` loop over garages and users.

## 7. Migration of an existing install

Runs at startup before Ktor listens, only when `server.db` has a user and no
`meta.layout_version`. A fresh install creates the new layout; `/setup` then makes account #1
(admin) and its private garage #1.

Promise: **backup first, nothing rewritten, nothing lost, no phone reconfigured.**

### 7.1 Steps

Recorded in a journal (`/data/garages/.migration`) so a crash resumes where it stopped; every step
is idempotent.

1. Downgrade guard: refuse to start when `layout_version` is newer than this build knows.
2. Free-space check (step 3 needs little space when hard links work; when they don't, it needs the
   size of `snapshots/` + `blobs/`). Not enough: refuse to start and log exactly how much is
   missing. The old layout keeps working with the previous image.
3. **Full backup** in `/data/backup-before-accounts/`:
   - `VACUUM INTO` copies of `server.db` and `sync.db` (after `PRAGMA wal_checkpoint(TRUNCATE)`);
   - `snapshots/` and `blobs/` as **hard links** (snapshot files are never modified, `garage.db`
     is opened immutable, and blobs are content-addressed and never rewritten, so a hard link is a
     full backup that costs no space); copies when hard links fail;
   - `latest-backup.zip` hard-linked;
   - `MANIFEST.txt` with every file's size and SHA-256 and a `README.txt` saying what this is and how
     to restore it.
4. Instance tables: create `meta`, `garages`, `memberships`, `user_auth`, `user_settings`,
   `invites`, `notify_targets`, `audit`; add the `users` columns; user 1 gets `is_admin = 1`;
   insert garage 1 (`private`, "<username>'s garage") and membership (1, 1, owner).
5. `mkdir /data/garages/1` and **rename** into it `sync.db`, `snapshots/`, `blobs/`,
   `latest-backup.zip`. Snapshot `dir` values are relative, blob paths are content-addressed and
   the sync snapshot's hard links survive a rename, so nothing inside changes. Cross-filesystem
   rename failure: copy, verify size and SHA-256, then delete the source.
6. Create `garages/1/state.db`; `ATTACH` the old `server.db` and copy `snapshots` and the garage
   settings keys. Split `shared_settings` into garage keys (state.db) and personal keys
   (`user_settings` for user 1) with their `updated_at` kept, so the next phone settings sync
   doesn't flip anything.
7. Bind every app password to (user 1, garage 1). Move #15's keys into `user_auth` and
   `users.sessions_valid_after`; set `recovery_codes.user_id = 1`. Move #16's `notify_channels`:
   the SMTP part of `email` and the VAPID keys of `webpush` to server settings, the targets (ntfy,
   Gotify, webhook, email recipients) to `notify_targets` for user 1, subscriptions to user 1,
   `notified_alerts` to (user 1, garage 1).
8. Compare row counts per moved table and re-hash every moved file against `MANIFEST.txt`. Only
   then drop moved tables and keys from `server.db`, set `layout_version = 2`, remove the journal,
   write an audit entry and log one summary line (snapshots, records, files, app passwords moved).

Keeps working with no action: the browser session (same signing key, cookie reissued with the user
id), WebDAV and sync from the phone (same URLs, username and app passwords, now bound to garage 1),
recovery codes, TOTP, notification channels.

Tests: migrate fixture data dirs (backup-only install; sync-live install with conflicts, blobs and
custom tasks; install with #15 and #16 state), compare every row and hash; kill after each step and
resume; run the whole existing suite against garage 1 through the new routes.

### 7.2 Rollback

`garage-server accounts-rollback` (server stopped) turns garage 1 back into the old layout from its
**current** data, so anything synced after the upgrade is kept. It refuses when other accounts or
garages hold data, unless `--drop-others` (their directories move to `/data/garages-dropped/`,
never deleted). Last resort: `backup-before-accounts/` holds the exact pre-upgrade state, with
restore steps in its README. The CHANGELOG says to run the rollback before starting an older image.

## 8. Authentication

- **Sessions per user.** Sign-in: password, then `/login/totp` when that user has TOTP (#15's flow,
  with `PendingLogin` carrying the user id). Disabled or pending users are refused with the same
  message as a wrong password. New CSRF token per session as today.
- **Unknown usernames** are verified against a dummy Argon2id hash so timing doesn't reveal which
  usernames exist (today `Store.checkUser` returns at once for an unknown name).
- **#15 per user:** recovery codes, TOTP, `sessions_valid_after` (a reset signs out only that user).
  `garage-server reset-password <username>` prints a reset link for that user; without a username it
  works as today when there is exactly one user, else lists usernames and exits with status 2. New
  shell commands for a locked-out admin: `list-users` and `make-admin <username>` (audit-logged).
- **App passwords belong to a user and one garage** (or all of that user's garages, section 15). Created from that garage's Backups page (or
  Settings › Security, picking the garage). The Basic username selects the user; the password must
  match one of **that user's** app passwords; the request then uses its bound garage. A household
  needs an active owner or editor membership at request time. The Backups page lists only my app
  passwords for that garage.
- **WebDAV (`/dav/`)**: one URL for everyone. PROPFIND, GET and PUT of `garage-backup.zip` use the
  bound garage's `latest-backup.zip` and snapshots. **Backups only into private garages** (open
  question 9): a backup ZIP is a whole phone, which fits "my garage", not a shared one. An app
  password bound to a household gets 403 on PUT with "Backups go to your private garage. Use Vectura
  Garage Server sync for household garages."
- **Sync API (`/api/sync/v1`)**: same base path and headers. `SyncAuth`'s 2-minute cache maps the
  header hash to `(user, garage)` and is cleared for that user when an app password is revoked, a
  membership changes or the account is disabled (today a revoked app password can keep working up
  to 2 minutes; this closes it).
- **Manual upload** goes to the garage in the URL (owner only, private garages).
- **Watched `/import` folder** feeds one private garage the admin picks (server setting
  `import_garage`, default garage 1, matching today; open question 14).
- **Rate limits** key on IP **and** username for `/login`, `/login/totp`, `/dav/` and
  `/api/sync/v1`, so one person's typo on a shared home IP doesn't lock everyone out, plus a per-IP
  ceiling against guessing many usernames. `/invite`, `/signup` and `/reset` are rate-limited per IP.

## 9. Authorization

### 9.1 Route classes

Every route is declared as exactly one class. A test walks Ktor's routing tree and fails when a
route has no class, so a new route can't skip the decision.

| Class | Check | Routes |
|---|---|---|
| `public` | none | `/healthz`, `/static/*`, `/login`, `/logout` (POST, CSRF) |
| `secret-link` | valid one-time token, rate-limited | `/setup`, `/invite`, `/signup` (only when enabled), `/reset`, `/recover`, `/login/totp` |
| `user` | signed in | `/` (all-garages home), `/garages`, `/garages/new`, `/settings/general`, `/settings/notifications`, `/settings/security`, invitation accept/decline |
| `garage:viewer` | membership ≥ viewer | `/g/{gid}/`, `/g/{gid}/vehicles/{id}`, `/g/{gid}/files/{name}`, `/g/{gid}/export/*.csv`, `/g/{gid}/theme.css`, `/g/{gid}/status` (read part), notification switch |
| `garage:editor` | membership ≥ editor | `/g/{gid}/sync/edit/*`, conflict restore, custom tasks, move/copy **into**, create and revoke my own app passwords for this garage |
| `garage:owner` | owner | `/g/{gid}/upload`, snapshot activate, devices forget, duplicates merge, garage settings, members, move **out**, delete garage |
| `admin` | `is_admin` | `/settings/accounts/*`, `/settings/server`, `/settings/audit` |
| `basic-auth` | app password → (user, garage) + membership | `/dav/*`, `/api/sync/v1/*` |

Inside a garage, record and file ids are looked up **in that garage's store only**; a uuid or
snapshot id from another garage simply isn't found.

### 9.2 Test matrix

Fixture: users **A** (admin), **B**, **C**, **D** (disabled); garages: **PA**, **PB** (private),
**H** (household: A owner, B editor, C viewer), **H2** (household: B owner only). Each garage has
vehicles, records, files, snapshots, conflicts, devices and app passwords.

| Request | anon | non-member (C → PB, A → H2) | viewer (C → H) | editor (B → H) | owner (A → H) | admin, not member (A → PB) | disabled (D) | app pw bound to other garage |
|---|---|---|---|---|---|---|---|---|
| GET garage page, vehicle, file, CSV | 302 login | 404 | 200 | 200 | 200 | 404 | 302 login | n/a |
| POST record edit/delete (valid CSRF) | 302 | 404 | 403 | 303 | 303 | 404 | 302 | n/a |
| POST without or with wrong CSRF | 302 | 404 | 403 | 403 | 403 | 404 | 302 | n/a |
| Garage settings, members, upload, rollback, move out, delete | 302 | 404 | 404 | 404 | 303 | 404 | 302 | n/a |
| Move vehicle from PA into H2 (A not a member of H2) | 302 | n/a | n/a | n/a | 404 | n/a | 302 | n/a |
| Accounts, server settings, audit | 302 | 404 (non-admin) | 404 | 404 | 200 (A is admin) | 200 | 302 | n/a |
| `/api/sync/v1/changes` | 401 | 401 (B's username, C's app pw) | 403 `read_only` on push, 200 pull (phase 2) | 200 | 200 | n/a | 401 | data of the **bound** garage only |
| `/dav/garage-backup.zip` PUT | 401 | 401 | 403 | 403 (household) | 403 (household) | n/a | 401 | bound private garage only |
| Record uuid of garage X requested under `/g/<Y>/` where user is member of Y | n/a | n/a | 404 | 404 | 404 | n/a | n/a | n/a |
| `/g/{gid}/files/{name}` with `..`, `%2e%2e`, absolute or a name only in another garage | 400/404 | 404 | 404 | 404 | 404 | 404 | 302 | n/a |

Plus: a user removed from H mid-session gets 404 on the next request and their app password bound
to H stops working at once; deleted garage ids are never reused (`AUTOINCREMENT`-style max+1 kept in
`meta`).

## 10. UI

Material 3 look as today (`.btn.filled|tonal|outlined`, cards); works without JavaScript and at
390 px.

- **URLs:** garage pages move under `/g/<gid>/…` (`/g/2/vehicles/3`). A path keeps tabs and forms
  honest: a form opened in garage H always posts to H, even if another tab switched garages, and
  links in notifications point at the right garage. Old URLs (`/vehicles/3`, `/status`, `/sync`,
  `/export/…`) redirect to the user's private garage, so bookmarks and #16's notification links keep
  working.
- **Garage switcher** in the top bar: current garage name with a menu of my garages (private first,
  then households by name), plus "All garages" and "Manage garages". It is a plain list of links
  (a `<details>` menu), so it works without JavaScript. Phone: a sheet from the same button.
- **Home `/` (All garages):** vehicle cards grouped by garage with a garage chip, "Coming up" across
  all garages (labeled), no money totals across garages (they can have different currencies). With
  only a private garage it looks like today's dashboard.
- **Garages page (`/garages`):** my garages with role and member count, pending invitations
  (Accept / Decline), "New household garage".
- **Garage settings (`/g/<gid>/settings`)**, owners: name, currency, mileage rate, default hidden
  tabs, custom tasks, **Members** (list with role, change role, remove; add by username and role;
  pending invitations with Revoke), activity list, Leave, Delete garage (typed confirmation).
  Editors see custom tasks and Leave; viewers see members and Leave.
- **Vehicle page:** "Move to garage…" and "Copy to garage…" in the vehicle menu (section 4.3), with
  a confirmation page listing what moves.
- **Settings › Accounts (admin):** account list (username, admin, status, created, last sign-in,
  garages, disk use), Invite, Create account, pending invites (Revoke), pending sign-ups (Approve /
  Decline), Disable / Enable, Make reset link, Turn off two-step, Delete (typed), sign-up mode,
  invite expiry, import folder garage, members' notification target policy. Household list with
  members and disk use (no data).
- **Settings › Audit (admin):** filterable list, 90 days.
- The phone navbar (Vehicles | Sync | Backups | Settings) stays; Vehicles, Sync and Backups act on
  the current garage. Viewers don't see edit buttons; owners only see Backups actions on private
  garages.

## 11. Notifications (#16)

| Piece | Scope | Why |
|---|---|---|
| SMTP server (host, port, security, username, password, from) | **server**, admin only | One mail server per install; invites and password-reset mail will use it too |
| Web Push VAPID key pair | **server** | One origin, one application server key |
| Email recipients, ntfy, Gotify, webhook targets | **per user** (`notify_targets`) | My phone, my topic |
| Web Push subscriptions | **per user** | My browsers |
| Check interval | **per user** (default 6 h) | Personal noise level |
| Due-soon and expiring windows | **per user** (from personal settings, section 13) | Same windows as the dashboard I see |
| Which garages notify me | **per membership** (`memberships.notify`) | Mute a household without leaving it |
| Dedupe (`notified_alerts`) | **per user and garage** | Two members each get the van's oil change once |

- `NotificationService` runs per user: for each garage with `notify = 1`, it computes items with
  `Reminders.kt` on that garage's snapshot and the user's windows, groups them by garage in one
  message ("Smith household: Van oil change overdue"), and sends through the user's targets. A new
  snapshot in a garage triggers a check for its members.
- Default `notify`: on for the private garage; for households, on for every member with a
  per-garage switch (open question 11).
- **Outbound connections by members.** #16 amends AGENTS.md to allow targets "the admin explicitly
  configured". Members configuring their own ntfy, Gotify or webhook URLs can make the server
  connect to addresses on the home network (SSRF, e.g. `http://192.168.1.1/…`). Server setting
  **Members' notification targets**: `public addresses only` (default; resolved address checked at
  send time, private, loopback and link-local refused for non-admins), `any address`, `off`.
  Redirects are already never followed. AGENTS.md gets one more clause in the PR that ships this.
- Email for members goes through the server SMTP with their own recipients, limited to 5
  recipients per user and the existing check interval (no spam relay).

## 12. Sign-in pages and #17 settings pages

#17 splits Settings into `/settings/general`, `/settings/vehicles`, `/settings/notifications`,
`/settings/security` and `/settings/server` (`SettingsMenu.PAGES`). Where each card goes:

| #17 page / card | New home | Scope |
|---|---|---|
| general: units, appearance, dashboard | `/settings/general` | user |
| vehicles: vehicles (default hidden tabs) | `/g/<gid>/settings` | garage |
| vehicles: reminders (windows) | `/settings/general` (renamed "Display & reminders") | user |
| vehicles: custom tasks | `/g/<gid>/settings` | garage |
| vehicles: costs (include mods, include purchase) | `/settings/general` | user |
| vehicles: costs (mileage rate) | `/g/<gid>/settings` | garage |
| notifications: targets, subscriptions, interval | `/settings/notifications` + per-garage switches | user |
| notifications: SMTP | `/settings/server` | server (admin) |
| security: password, two-step, recovery codes | `/settings/security` | user |
| security: app passwords (today `/status#app-passwords`) | `/g/<gid>/status` and a list of all mine in `/settings/security` | user + garage |
| server: time zone, date format | `/settings/general` (per user, default from the server's) | user |
| server: (new) sign-up, invites, import folder, SMTP, member targets | `/settings/server` | server (admin) |
| (new) Accounts, Audit | `/settings/accounts`, `/settings/audit` | admin |

Non-admins don't see the Server, Accounts and Audit rows in the Settings menu, and those routes
answer 404 for them.

## 13. Settings scope

| Key | Today | Scope | Synced with the app |
|---|---|---|---|
| `session_key`, `setup_token` | settings | server | no |
| `signup_mode`, `invite_days`, `import_garage`, `notify_member_targets` (new) | — | server | no |
| SMTP settings, VAPID keys (#16) | `notify_channels` | server | no |
| `current_snapshot`, `sync_live` | settings | garage | no |
| `currency_code` | shared_settings | **garage** (amounts were entered in it) | yes |
| `mileage_reimbursement_rate` | shared_settings | **garage** (starting rate of new trips in this garage) | yes |
| `default_hidden_tabs` | shared_settings | **garage** (new vehicles in this garage) | yes |
| custom tasks | `sync.db` rows | garage | yes (entity) |
| `units_type`, `fuel_economy_unit`, `theme_type` | shared_settings | **user** | yes |
| `show_fuel_trend_graph`, `show_fleet_overview`, `default_vehicle` | shared_settings | **user** | yes |
| `maintenance_mileage_window`, `maintenance_days_window`, `document_expiration_days_window` | shared_settings | **user** | yes |
| `include_mods_in_cost`, `include_purchase_in_cost` | shared_settings | **user** (how I like to see costs) | yes |
| `app_appearance` (from `PUT /appearance`), `accent` | settings | **user** | appearance one way |
| `time_zone`, `date_format` | settings | **user**, default from server | no |
| #15 TOTP, recovery codes, reset token, `sessions_valid_after` | settings, recovery_codes | user | no |
| #16 targets, subscriptions, interval, dedupe | notify tables, settings | user (dedupe per user and garage) | no |

**Settings sync with the app (`GET`/`PUT /api/sync/v1/settings`):** the endpoint keeps its shape.
The server reads and writes user keys for the app password's user and garage keys for its bound
garage, per-key last writer wins as today. For the private garage (all of today's phones) the person
is the only member, so nothing changes in behavior. A phone bound to a household writes the
household's currency; only owners and editors can bind a phone there anyway. When a viewer looks at
a garage, money uses **the garage's currency** (no conversion), units and dates the viewer's.

## 14. Security and privacy

### 14.1 Data separation tests

- The section 9.2 matrix as ktor `testApplication` tests, generated from the route class table so
  every route gets at least the non-member and wrong-role cases.
- Two phones (two users, two garages) syncing at the same time: each garage's `seq`, conflicts,
  devices and files stay separate.
- Every query that takes a record uuid, snapshot id, device id, conflict id, app password id or file
  name runs inside one `GarageContext`; a test feeds ids from another garage and expects 404.
- Export CSVs, theme CSS and the notification texts contain only the requested garage's vehicles.

### 14.2 Path traversal

- Garage directories come from integer ids in `server.db`, never from a name, username or request
  string. `GaragePaths` resolves every path and checks `canonicalFile` stays under
  `/data/garages/<id>/` (the same pattern as `Ingestor`'s ZIP checks).
- `/g/{gid}/files/{name}` keeps today's allowlist and only serves from that garage's current
  snapshot `images/`. Sync file names keep `[A-Za-z0-9._-]{1,200}`; entity names `[a-z_]{1,64}`.
- The `{gid}` path segment must be digits; anything else is 404 before any lookup.

### 14.3 Blob dedupe and existence leaks

With one shared content-addressed store, `POST /api/sync/v1/files/missing` would tell user B that
*some* garage already has a file with a given SHA-256 (an existence oracle, e.g. "does anyone here
have this insurance scan?"), and retention would need cross-garage reference counts. **Each garage
has its own `blobs/`**, so `files/missing` answers only for the bound garage. Moving a car
hard-links blobs inside the server; it never consults another garage on a client's behalf. The
cost is duplicate storage for the same photo in two garages, which only happens after a copy.

### 14.4 Audit log

`audit` table, kept 90 days: sign-in success and failure, password, TOTP and recovery-code changes
and use, reset links (command or admin), invites created, used, revoked, accounts created,
approved, disabled, deleted, admin flag changes, garages created and deleted, members added,
removed, role changed, invitations accepted, vehicles moved or copied, app passwords created and
revoked, migration and rollback. The admin sees all of it; each user sees entries about their
account and their garages' membership changes. No secrets and no record contents in entries.

### 14.5 Other

- CSRF on every new form (session token); public `/invite` and `/signup` forms get a per-page token.
- New session id at sign-in; disabled or deleted users' cookies refused on the next request.
- Disk use per account and garage shown to the admin. Quotas: open question 15. Upload limits
  (`GARAGE_MAX_UPLOAD_MB`, push limits) stay per request.
- The household member list shows usernames to members only. The "add member" form takes an exact
  username, not a directory of all accounts, so members can't enumerate the server.

## 15. Phase 2: household vehicles on members' phones

Not part of the web version, but its data model is already in place: whole garages, per-garage
`sync.db` with its own `seq`, app passwords with a `scope` column.

### 15.1 What the app does today (fearmikey/Vectura-Garage)

`GarageSyncApi` talks to `<server>/api/sync/v1` with HTTP Basic. `GarageSyncEngine` keeps **one**
`cursor` in `sync_state`, a trigger-fed `sync_outbox` for every table, `collectAll()` pushes every
row on the first sync and `wipeForReplace()` clears every table. Backups and LubeLogger sync cover
the whole database. So one phone = one garage. Without changes, household rows would be pushed into
the private garage, included in backups, and wiped or duplicated on "replace".

### 15.2 What works with no app change (phase 1)

An app password bound to a household (owner or editor) lets a phone that **only** keeps household
vehicles (for example a shared tablet in the van) sync that household. Its settings sync writes the
household's garage keys and that person's user keys. Old apps keep syncing whatever their app
password is bound to: after the upgrade that's the private garage.

### 15.3 Server additions (additive v1, feature `garages` in `/info`; built, issue #105)

- **App passwords for all garages** (`app_passwords.scope = 'all'`): an explicit choice when making one,
  "Also sync my household garages", on Settings › Connect a phone and on the private garage's Backups page.
  Existing app passwords keep `scope = 'garage'` and their bound garage; nothing upgrades them. An `all`
  password is always bound to its owner's **private** garage, so leaving a household never disconnects the
  whole phone, and an older app that gets one syncs the private garage as before. WebDAV ignores the scope.
- `GET /api/sync/v1/garages` → `{garages: [{id, name, kind, role, main, syncLive, currency}]}` for the app
  password's user; `main` marks the bound garage. 404 with a `scope = garage` password.
- Garage selection by header **`X-Garage-Id: <id>`** on every endpoint. No header = the bound garage,
  exactly as before. A header naming a garage outside the user's memberships, a malformed one, or any header
  with a `scope = garage` password is 404. The membership is read on every request, so someone who is removed
  or leaves gets 404 on the next one.
- `/info` reports the named garage's `empty` and `seq`, plus `garageId` (so a phone that is connected again with
  another app password notices that its own garage changed), `role` (this person's role in it) and `scope`
  (`all` or `garage`: whether the app password reaches the other garages).
- A **viewer** reads everything. Every write (`/push`, `PUT /settings`, `PUT /files/*`, `PUT /appearance`)
  answers **403** `{error: "read_only", message}` and changes nothing.
- Per garage as already built: `/changes`, `/push`, `/match`, `/conflicts`, `/files/*`, the mass-delete
  guard. `/settings` has the user's keys plus that garage's keys.
- **Devices:** a phone gets one `devices` row per garage it syncs. In a garage named by the header the name
  carries the person ("Pixel 8 (jamie)"). `/changes` takes an optional `deviceName`, because a viewer's
  phone never pushes one.
- **Owner actions** (`app_password_garages`): the member list counts phones that synced the household with an
  `all` password. "Disconnect phones" and erasing the household's data shut that garage for the members'
  current `all` passwords (404, not listed) without touching their private garage; a new app password connects
  again, as with bound ones. Demoting to viewer deletes bound passwords only: an `all` password goes on, read-only.

### 15.4 What the app would need

- A local `garage_id` per vehicle (new column, default = the main garage) and a `sync_garages(id,
  name, role, cursor, enabled)` table: one cursor per garage instead of one.
- Outbox routing: each outbox row goes to its vehicle's garage; custom tasks and settings per
  garage. `collectAll()`, `wipeForReplace()` and "replace phone data" work per garage.
- Read-only household vehicles for viewers: edit UI off, outbox rows for them dropped.
- Backups, WebDAV upload and LubeLogger sync skip household vehicles (they aren't this phone's
  private data), or include them only as an opt-in.
- Removal: leaving a garage, being removed, or the garage being deleted removes those vehicles
  locally (after saying so once); they were never the person's private data.
- Move between garages on the phone = server move (new uuids, section 4.3), not a local edit.
- Money per garage currency; the app's currency setting becomes "my private garage's currency".
- UI: garage chip on vehicles, a garage filter on the vehicle list, "Garages" section in Vectura Garage
  Server sync settings with a switch per garage.
- Effort: ~1 week server, ~1.5 to 2.5 weeks app, plus a test matrix of old/new app × old/new server.

## 16. Build plan

Each PR ships on its own, with tests; nothing user-visible changes until PR 2. Estimates are agent
work, plus review and testing on the R340.

| # | PR | Content | Effort |
|---|---|---|---|
| 0 | This doc | — | done |
| 1 | Garages foundation + migration | `GarageRegistry`/`GarageContext`/`GaragePaths`, per-garage `state.db`, `call.auth()`/`call.garage()`, `/g/<gid>/` routes with old-URL redirects, migration with hard-link backup, journal and verification, `accounts-rollback`, route-class test. One account, one garage; the existing suite passes through the new routes | 5 to 6 days |
| 2 | Accounts | `users` columns, admin flag, Settings › Accounts, invite links, disable/delete with trash, per-user TOTP, recovery codes and `sessions_valid_after`, `reset-password <username>`, `list-users`, `make-admin`, dummy-hash timing fix, audit log | 3 to 4 days |
| 3 | Per-user WebDAV and sync | App passwords bound to user + garage, `SyncAuth` cache keyed and invalidated per user, rate limits by IP + username, import folder garage; two phones syncing two accounts at once | 1 to 2 days |
| 4 | Household garages | Create, members and roles, invitations, garage switcher, All-garages home, garage settings page, settings scope split (user vs garage keys, settings sync mapping), the 9.2 matrix tests | 4 to 5 days |
| 5 | Move and copy vehicles (built, #93) | Section 4.3: new uuids, blob hard links, sync-live gating, confirmation page, activity and audit | 2 days |
| 6 | Notifications per user and membership | Section 11: server SMTP and VAPID, per-user targets, per-membership switch, grouped messages, members' target policy and the AGENTS.md clause | 2 to 3 days |
| 7 | Self-registration (optional) | `signup_mode` with approval | 1 day |
| — | Phase 2 | Section 15 | ~1 week server + 1.5 to 2.5 weeks app |

Total for the web version (PRs 1 to 6): about **3.5 to 4.5 weeks**. PR 1 is the riskiest: it should
run on the R340 for a few days before PR 2. It moves #15's and #16's tables and #17's settings
cards, so it starts only after #14 to #17 are merged.

## 17. Risks

| Risk | Mitigation |
|---|---|
| Migration loses or mangles data | Hard-link full backup first, journal, row counts and file hashes verified before anything is dropped, rollback command, fixture tests that kill it after each step |
| A route forgets the membership check | `call.garage()` is the only way to a `GarageContext`; route-class test; generated matrix tests |
| Old phones stop syncing | App passwords migrate bound to garage 1; same URL and username; tested with the current app on the emulator |
| Settings split surprises (currency differs between my garages) | Garage chip shows the currency; garage settings explain it; private garage keeps today's values |
| Members point webhooks at the LAN | Public-addresses-only default for non-admins |
| More files and connections | Lazy registry with idle close; household scale |
| Household and private copies drift after "Copy" | Copy is labeled as a copy (new uuids, activity entry); Move is the default action |

## 18. Decisions (owner accepted every recommendation, Dec 9, 2026)

The recommended answer below is the decision for each item.

1. **Private garages stay private:** exactly one member, no sharing; to share a car you move it into a household. Recommended: yes.
2. **Vehicles in one garage only, moved or copied (new uuids), no per-vehicle shares.** Moving needs owner of the source and owner or editor of the target. Recommended: yes.
3. **Who can create household garages:** any account (recommended) or only the admin?
4. **Adding people to a household:** owners add existing accounts by exact username and the person accepts (recommended). Can household owners also create invite links for new accounts, or only the admin (recommended: only the admin; an admin invite can include a household membership)?
5. **Self-registration:** off by default, and admin approval required when turned on (recommended)? Or drop it entirely?
6. **Admin visibility:** the admin can't open private garages or households they aren't in; sees names, status, last sign-in, disk use (recommended). Or do you want a read-only support view?
7. **Deleting an account:** private garage goes to a 7-day trash, then is purged; deletion blocked while the person is the last owner of a household with other members (recommended)?
8. **App passwords bound to one garage:** existing ones go to account #1's private garage; owners and editors may bind a new one to a household (a phone that only keeps household vehicles) (recommended)?
9. **WebDAV backups only into private garages** (a backup ZIP is one whole phone), households filled by sync, moves and the browser (recommended)?
10. **Settings split:** units, theme, date and time, reminder windows and cost options per person; currency, mileage rate, default hidden tabs and custom tasks per garage (recommended)?
11. **Household notifications:** on by default for every member with a per-garage mute (recommended), or off until each member opts in?
12. **Members' notification targets:** allowed, with private-network addresses refused for non-admins by default (recommended)?
13. **Email:** one server SMTP set by the admin that members use with their own recipients (recommended), or each person enters their own mail server?
14. **Watched `/import` folder:** feeds one private garage the admin picks, default account #1 (recommended), or per-user subfolders `/import/<username>/`?
15. **Disk quotas:** none in v1, usage shown to the admin (recommended), or a per-account limit?
16. **URLs:** garage pages under `/g/<id>/…` with old URLs redirecting to the private garage (recommended), or keep today's URLs and remember the current garage in the session?
17. **Migration backup:** keep `/data/backup-before-accounts/` until you delete it by hand (recommended), or remove it automatically after a release or two?
18. **Phase 2 timing:** start phone sync of households after the web version has been used for a few weeks (recommended), or right after PR 6?
