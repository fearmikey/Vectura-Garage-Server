# Vectura Garage ⇄ Vectura Garage Server: two-way sync (phase 2 design)

Status: **owner approved building it (Dec 7, 2026)**. Implementation lands as stacked PRs (see
section 15). This document is the reference for both repos.

Owner decisions this design follows:

1. **Last edit wins** by timestamp; the overwritten version is **logged** in a conflict/history log
   you can read on the server and in the app.
2. Phase 3 (**editing in the browser**) must fall out of this design, not need a second one.
3. Garage stays **fully offline-first** and usable with no server; sync is **opt-in**.
4. **Self-hosted** by users; never hosted by the Garage author.

## 1. Summary

- Every synced Garage row gets a stable **`uuid`** and an **`updatedAt`** (ms). Deletes are
  recorded as **tombstones** in a side table. All of it is filled in by **SQLite triggers**
  created in the Room migration 39 → 40, so none of the 16 DAOs or their ~40 write call sites
  change, and the app works exactly as before when sync is off.
- Changes are queued in a trigger-fed **outbox** (`sync_outbox`). A WorkManager job pushes the
  outbox, then pulls everything newer than its **server cursor** (a server-assigned sequence
  number, so device clocks never decide *what* you get, only *who wins*).
- Conflicts are resolved **per record, last writer wins** on `updatedAt` (made monotonic per
  record and clamped by the server against fast clocks). The losing version goes to the
  server's **conflict log**, viewable on the web and in the app.
- The server keeps a **writable sync store** (`/data/sync.db`, JSON rows keyed by entity +
  uuid) separate from the read-only backup snapshots. After each change it **materializes** a
  normal `garage.db` snapshot from the store, so every existing page keeps working unchanged.
- Browser edits are just another device (`web`) writing into the same store with the same LWW
  rules: phase 3 needs forms, not protocol changes.
- Auth uses the server's existing **app passwords** (HTTP Basic, same as `/dav/`).
  Photos/attachments move separately, **content-addressed by SHA-256**.

## 2. What exists today

| Piece | Where | Relevance |
|---|---|---|
| Room DB, `GARAGE_DATABASE_VERSION = 39`, auto-migrations 1–38, manual `MIGRATION_38_39` | `app/…/data/local/GarageDatabase.kt`, `Migrations.kt`, `app/schemas/…/39.json` | Sync adds manual `MIGRATION_39_40` |
| 17 tables, all `INTEGER PRIMARY KEY AUTOINCREMENT` or `vehicleId` PKs, `ON DELETE CASCADE` to `vehicles` | `data/local/entity/*.kt` | Integer ids differ per device: need UUIDs |
| Backup ZIP: `garage.db` (`VACUUM INTO`) + `images/` | `BackupRepository.writeBackupZip()` | Server's current input; still supported |
| WebDAV upload of `garage-backup.zip`, daily WorkManager job | `WebDavBackupRepository`, `CloudBackupScheduler`, `CloudBackupWorker` | Model for the sync worker/settings |
| LubeLogger two-way sync: id + fingerprint hash per row, pending-delete table, "Garage wins" on both-changed, 50% mass-delete guard | `data/remote/lubelogger/LubeLoggerRecordSync.kt`, `LubeLoggerSyncWorker`, `LubeLoggerPendingDelete` | Precedent for tombstones, the delete guard and status UI (`LubeLoggerSyncStatus`) |
| Server: read-only snapshots, `server.db` (users, app passwords, snapshot index), `/dav/` | `Store.kt`, `Ingest.kt`, `WebDav.kt`, `GarageData.kt` | Sync store is added beside it |

Note: `entity/` has 20 files, but only **17 are Room tables**. `MaintenanceAttachment` is JSON
inside `maintenance_records.attachments`, `MaintenanceCategory`/`ModificationCategory` are
enums, and `CustomSpec` (in `VehicleSpecs.kt`) is JSON inside `vehicle_specs.customSpecs`.

## 3. Entity inventory

Wire name = table name. "Key" is the sync key stored in the new `uuid` column.

| Table (entity class) | Syncs | Local PK | Foreign keys → wire | Sync key (`uuid`) | Files referenced |
|---|---|---|---|---|---|
| `vehicles` (`Vehicle`) | yes | `id` autoinc | none | random UUIDv4 | `imageUri`, `imageUri2`, `imageUri3` |
| `maintenance_records` (`MaintenanceRecord`) | yes | `id` | `vehicleId` → `vehicleUuid` | random | `attachments[].filename` (JSON) |
| `fuel_records` (`FuelRecord`) | yes | `id` | `vehicleId` | random | – |
| `charging_records` (`ChargingRecord`) | yes | `id` | `vehicleId` | random | – |
| `modification_records` (`ModificationRecord`) | yes | `id` | `vehicleId` | random | `imageUri`, `imageUri2..6` |
| `supply_records` (`SupplyRecord`) | yes | `id` | `vehicleId` | random | – |
| `trip_records` (`TripRecord`) | yes | `id` | `vehicleId` | random | – |
| `custom_documents` (`CustomDocument`) | yes | `id` | `vehicleId` | random | `imageUri` (v47 and older), `attachments[].filename` (JSON, v48+) |
| `custom_maintenance_rules` (`CustomMaintenanceRule`) | yes | `id` | `vehicleId` | random | – |
| `torque_specs` (`TorqueSpec`) | yes | `id` | `vehicleId` | random | – |
| `vehicle_notes` (`VehicleNote`) | yes | `id` | `vehicleId` | random | – |
| `ignored_maintenance_rules` (`IgnoredMaintenanceRule`) | yes | `id`, unique (`vehicleId`,`taskName`) | `vehicleId` | **derived**: `<vehicleUuid>/<taskName>` | – |
| `vehicle_specs` (`VehicleSpecs`) | yes | `vehicleId` (1:1) | `vehicleId` | **derived**: `<vehicleUuid>` | – |
| `vehicle_parts_info` (`VehiclePartsInfo`) | yes | `vehicleId` (1:1) | `vehicleId` | **derived**: `<vehicleUuid>` | – |
| `vehicle_registration_insurance` (`VehicleRegistrationInsurance`) | yes | `vehicleId` (1:1) | `vehicleId` | **derived**: `<vehicleUuid>` | `registrationImageUri`, `registrationImageUri2`, `insuranceImageUri`, `purchaseImageUri` |
| `recall_campaign_states` (`RecallCampaignState`) | yes | (`vehicleId`,`campaignNumber`) | `vehicleId` | **derived**: `<vehicleUuid>/<campaignNumber>` | – |
| `lubelogger_pending_deletes` (`LubeLoggerPendingDelete`) | **no** | `id` | `lubeLoggerVehicleId` | – | – (device-local LubeLogger queue) |

Rules:

- **Integer ids never leave the device.** On the wire every row is
  `{entity, uuid, updatedAt, deletedAt, fields}` where `fields` holds every column except
  `id`, `uuid`, `updatedAt` and `vehicleId`; `vehicleId` is replaced by `vehicleUuid`. On apply,
  the client maps `vehicleUuid` back to its local `vehicles.id` (and allocates a new local `id`
  for new rows).
- **Derived keys** for 1:1 and natural-key tables make two devices that independently create
  "the specs of vehicle X" converge on one record instead of fighting over a unique index.
- **LubeLogger columns** (`lubeLoggerId`, `lubeLoggerSyncHash`, `lubeLoggerRecordType`,
  `lubeLoggerFileLocations`) sync as ordinary fields so a second phone connected to the same
  LubeLogger doesn't re-upload records as duplicates. (Open question 3.)
- **Enums** travel by name (as Room stores them); JSON columns (`attachments`, `customSpecs`,
  `lubeLoggerFileLocations`) travel as their stored JSON string, unchanged.

### Spec groups (`vehicle_specs.customSpecs`, Vectura Garage#134, #168)

`customSpecs` is a JSON list of `{"label", "value", "group"?, "subgroup"?}`. No schema change or `/info` feature:

- **`group`** is a fixed, untranslated key (`engine`, `wheels`, `battery`, `electrical`, `weights`, `body`, `manufacturing`, `other`) or
  `custom:<name>` for a group the user made, so a group named "engine" is `custom:engine` and never the fixed one. Missing,
  blank or unknown: shown under "Other specs" (the app first tries the group of a preset with that label). Unknown keys are kept.
- **`subgroup`** is the user's text, left out when empty. The same label may appear in several subgroups.
- **Order** is the list order. Fixed groups come in the order above, then user-made groups by first appearance, then "other";
  inside a group, rows without a subgroup come first, then subgroups by first appearance. A group or subgroup exists only
  while a row is in it.
- **Editing on the server** (`labelValuesJson`, `SpecGroups.kt`): rows are matched within their `[Group › Subgroup]` heading. A changed
  row keeps every key it had. Unchanged rows, and a form saved unchanged, stay byte for byte.
- **Older versions** don't fail on the new values and show such rows under "Other specs". An older app (up to 1.8.0) keeps `group`
  but drops `subgroup` from every row when that vehicle's specs are saved on it. An older server (up to 1.4.2) keeps both on rows
  it doesn't touch, and drops `subgroup` from a row whose value is changed there. `manufacturing` is newer than the other fixed keys
  (Vectura Garage#198): an app up to 1.9.0 and a server up to 1.7.0 show those rows under "Other specs" and keep the key.

## 4. Room migration 39 → 40 (app)

Manual `MIGRATION_39_40` (Room auto-migrations can't create triggers or backfill):

1. For each of the 16 synced tables:
   `ALTER TABLE t ADD COLUMN uuid TEXT NOT NULL DEFAULT ''` and
   `ADD COLUMN updatedAt INTEGER NOT NULL DEFAULT 0`; the entity classes get
   `@ColumnInfo(defaultValue = "") val uuid: String = ""` and
   `@ColumnInfo(defaultValue = "0") val updatedAt: Long = 0` (Room validates the schema).
2. **Backfill**: random UUIDv4 in SQL (`randomblob`) for `vehicles` first, then children;
   derived keys for the four derived tables; `updatedAt` = migration time. Then
   `CREATE INDEX index_<t>_uuid ON t(uuid)`.
3. New tables, not Room entities (so DAOs and the exported schema JSON stay focused):
   - `sync_outbox(tbl, uuid, base, PRIMARY KEY(tbl, uuid))`: rows changed since the last push;
     `base` = the `updatedAt` the device had before its first unpushed edit (for conflict detection).
   - `sync_tombstones(tbl, uuid, deletedAt, PRIMARY KEY(tbl, uuid))`.
   - `sync_state(k PRIMARY KEY, v)`: `cursor` (server seq), `applying` flag.
   - `sync_stash(tbl, rid, uuid, updatedAt)`: scratch for `INSERT OR REPLACE` (below).
4. **Triggers per table** (generated from one Kotlin list of tables, also run from a
   `RoomDatabase.Callback.onCreate` for fresh installs):
   - `BEFORE INSERT` → stash the existing row's `uuid`/`updatedAt` when the insert is a REPLACE
     (Room `@Insert(REPLACE)` deletes and re-inserts; `KnowledgeDao`, `TripDao`,
     `RecallCampaignStateDao`, `VehicleRegistrationDao`, `IgnoredMaintenanceRuleDao` use it).
   - `AFTER INSERT` → set `uuid` (keep given/stashed, else new UUID or derived key),
     `updatedAt = max(now, previous + 1)`, add to outbox.
   - `AFTER UPDATE` (only when `NEW.updatedAt <= OLD.updatedAt`, i.e. a normal app write, not the
     trigger's own stamp) → keep `OLD.uuid` if the app wrote `''`, stamp `updatedAt`, outbox.
   - `AFTER DELETE` → tombstone + outbox. SQLite runs delete triggers for **FK cascades** too,
     so deleting a vehicle tombstones all its records; REPLACE's internal delete does **not**
     fire them (recursive triggers are off), which is what we want.
   - All triggers are skipped while `sync_state.applying = 1`, which the sync engine sets inside
     its transaction when it writes server data.

**Triggers vs DAO-level stamping.** Triggers win here: 16 DAOs and many ViewModels build entity
objects in different ways (fresh constructors with an existing `id`, `copy()`, REPLACE inserts);
stamping in Kotlin would mean touching every write path and keeping it right forever, and a
missed path silently stops syncing. Triggers also cover `MIGRATION`s, the LubeLogger worker and
raw `@Query` deletes. Cost: SQL that's harder to read, and a test suite that exercises every
table's triggers (section 13). Room's `clearAllTables()` (Settings › Delete all data) fires the
delete triggers, so it is guarded like a mass delete (section 9).

Why tombstones in a side table instead of a `deletedAt` column: a column would force every
read query in every DAO to add `WHERE deletedAt IS NULL`; a missed one shows deleted data. Rows
stay hard-deleted locally exactly as today. On the wire and on the server, a tombstone is just a
record with `deletedAt` set.

**Device id**: random UUID in app preferences (not in the DB, so restoring a backup on a new
phone doesn't impersonate the old one). The cursor lives in `sync_state` *inside* the DB, so a
restored backup rewinds the cursor together with the data and re-pulls what it lacks.

## 5. Clocks and last-writer-wins

- `updatedAt` = device wall clock in ms, but **monotonic per record**:
  `max(now, previous updatedAt + 1)`. An edit made after seeing a version always beats that
  version, even on a phone whose clock is behind (the useful part of a hybrid logical clock,
  without a per-device counter).
- The server **clamps** future timestamps: `updatedAt > serverNow + 5 min` is stored as
  `serverNow` (logged). A phone with a clock set to 2030 can't win every conflict forever.
- `GET /api/sync/v1/info` returns `serverTime`; the app shows a warning when its clock is off
  by more than 2 minutes.
- **What to fetch** is never decided by clocks: the server assigns a strictly increasing
  `seq` to every accepted change and clients pull `seq > cursor`.
- **Tie-break**: equal `updatedAt` → higher `deviceId` string wins (deterministic everywhere).

**Record-level vs field-level LWW.** Recommended: **record-level**.

| | Record-level (recommended) | Field-level |
|---|---|---|
| Matches owner rule "last edit wins, log the loser" | exactly | partly (records merge; "loser" is per field) |
| Storage | one `updatedAt` per row | a timestamp per column (~400 columns) or a change log |
| Conflict log | one readable "before/after" per record | many field entries |
| Risk | concurrent edits of *different* fields of the same record lose one side (logged, restorable) | merged records can be inconsistent (e.g. `gallons` from one edit, `totalCost` from another, `pricePerGallon` derived from neither) |

Real concurrent edits of the same record are rare in a single-user/household logbook; the log
makes the rare loss recoverable. One mitigation is built in: **absent fields are kept** — the
server merges an incoming row over the stored one, so an older app that doesn't know a newer
column can't wipe it.

**Conflict detection**: a push carries `base` (the version the device last saw). If the stored
row's `updatedAt != base` and it was written by another device, the edit was concurrent → LWW
decides and the **losing** version is logged. Non-concurrent updates are not logged.

## 6. Sync protocol (REST, versioned)

Base path `/api/sync/v1`. JSON, UTF-8, gzip allowed. Auth: HTTP Basic with the server username
and an **app password** (same check as `/dav/`, rate-limited per IP). Every request sends
`X-Garage-Device: <deviceId>`, `X-Garage-Schema: <room version>`, `X-Garage-App: <versionName>`.

| Method & path | Purpose |
|---|---|
| `GET /info` | `{apiVersion, minApiVersion, serverVersion, knownSchema, serverTime, empty}` |
| `POST /push` | `{batchId, records:[{entity, uuid, updatedAt, deletedAt?, base, fields}]}` (≤ 500) → `{results:[{entity, uuid, status: "accepted" \| "stale", record}], seq}` |
| `GET /changes?since=<seq>&limit=500` | `{records:[… + seq, deviceId], next, more}` ordered by `seq` |
| `POST /files/missing` | `{files:[{name, sha256, size}]}` → names the server lacks |
| `PUT /files/<name>` | upload bytes; header `X-Content-SHA256`; verified before it's stored |
| `GET /files/<name>` | download (only names referenced by a live record) |
| `GET /conflicts?limit=` | conflict log for the app's viewer |
| `GET /garages` *(added Dec 2026, feature `garages`)* | `{garages:[{id, name, kind, role, main, syncLive, currency}]}`: the garages this app password can name in `X-Garage-Id` |
| `POST /match` *(added Dec 2026, feature `match`)* | `{records:[{entity, uuid, fields}], vehicleMap?}` (≤ 5000) → `{matches:[{entity, uuid, serverUuid}]}`: which of the device's own rows already exist on the server under another uuid (section 8.1) |
| `PUT /appearance` *(added Dec 2026, feature `appearance`)* | the app's `appearance.json` (≤ 64 KB, below) → `{stored}`; 400 when a scheme lacks an accent role |
| `GET /settings` *(added Dec 2026, feature `settings`)* | `{settings: {<key>: {value, updatedAt}}}`: the shared settings the server has a value for (below) |
| `PUT /settings` *(added Dec 2026, feature `settings`)* | same shape in → merged map out, plus `ignored` (unknown keys) and `rejected` (invalid values) |

**Additive v1 changes (Dec 2026).** All optional, so the first sync client keeps working:
`/info` gains `retentionDays`, `features` (`massDeleteGuard`, `match`, `retention`, later
`appearance`, `settings`, `customTasks`, `recurringCosts`, `missedFuelUp`, `fuelNotes`, `modPartNumber`, `customDocumentAttachments`, `fuelOdometerSource`, `maintenanceShop`, `batteryVoltageTable`, `secondFuelTank`, `measuredTirePressure`, `fuelAttachments` and `garages`) and
`massDeleteGuard {minDeletes, maxFraction, confirmField}`; `/push` accepts `confirmDeletes: true`
(or header `X-Garage-Confirm-Deletes: true`) and can answer **409** with
`{error: "mass_delete", message, deletes, liveRecords, minDeletes}` (section 9); `/match` is new.
Clients check `features` before relying on any of them. Nothing was removed or changed in meaning.

**Several garages on one phone (additive, Dec 2026, feature `garages`; issue #105).** With an app password for
all garages, every endpoint takes `X-Garage-Id: <id>` and works on that garage; without the header it works
on the bound garage as before. `GET /garages` lists them, and `/info` adds `garageId`, `role` and `scope`. A garage the person isn't
in is 404, and a viewer's write is 403 `{error: "read_only"}`. Each garage has its own `seq`, so the client keeps
one cursor per garage. See MULTI-USER-DESIGN.md section 15.3.

**Custom tasks (additive, Dec 2026, feature `customTasks`; Garage issue #75).** Garage DB v42 adds
`custom_tasks` (`name`, `category` = MaintenanceCategory name, `createdAt`; no vehicle link): task
names the user added to a category's "Specific task" list, global to every vehicle. It syncs as an
ordinary entity (random uuid). The app only pushes it when `/info` lists `customTasks`; otherwise the
rows stay in its outbox until the server does. First-sync merge matches custom tasks by category +
name, case-insensitively. The server lists them on `/settings/vehicles` (add, rename, delete as the `web`
device, CSRF-protected forms) and offers them as suggestions (a `<datalist>`) for the service form's
Task field. Records keep task names as text: renaming or deleting a custom task never edits records.

**Recurring costs (additive, Dec 2026, feature `recurringCosts`; Garage issue #79).** Garage DB v43
adds `recurring_costs` (per vehicle: `name`, `category` = INSURANCE/TAX/REGISTRATION/LOAN_LEASE/OTHER,
`amount` per payment, `interval` = MONTHLY/QUARTERLY/ANNUAL, `startDate`, optional `endDate`, `notes`).
It syncs as an ordinary vehicle entity (random uuid). The app only pushes it when `/info` lists
`recurringCosts`; until then the rows stay in its outbox. First-sync merge matches by name
(case-insensitive) + category + first payment day + amount. Payments fall on the start date plus k x
interval months, always counted from the start, up to the end date and today (inclusive, by calendar
day); the server counts each one in Expenses and the dashboard totals like the app's Cost of Ownership.
The registration fee and insurance premium fields stay informational in the app; the server's
Expenses tab keeps showing them as undated totals (in the All Time period only, like an undated
purchase price), apart from the recurring groups.

**Missed fill-ups (additive, Dec 2026, feature `missedFuelUp`).** Garage DB v45 adds
`fuel_records.missedFuelUp` (`INTEGER NOT NULL DEFAULT 0`, a JSON boolean on the wire): at least one
fill-up before this record (since the previous logged one) wasn't logged, as in LubeLogger's gas
records. Old apps ignore the field and old servers keep it (absent fields are kept). Economy, walking
records by odometer: a marked record ends no segment, the fuel and cost since the last full tank are
dropped, and the record is the next baseline if it filled the tank; if it was partial, the next full
tank is the baseline and gives no value itself. Totals that don't depend on segments (spent, gallons,
price per gallon, fill-up count) are unchanged. `GarageData.economy` is the server's only MPG
calculation (stats tiles, dashboard averages, card graph, trend charts). A segment that is an
unusual value on the high side (above the vehicle's median, `GarageData.likelyMissed`) gets a
"likely missed" hint with a one-tap **Mark as missed fill-up** (POST
`/sync/edit/fuel_records/{uuid}/missed`, CSRF, synced vehicles only); nothing is changed without
that tap. The fuel form has a "Missed a fill-up before this one" checkbox. While a phone still
reports schema 44, the sync snapshot is built without the column, so the flag is stored and synced
but doesn't affect the server's economy until the app is on v45.

**Fill-up notes (additive, Dec 2026, feature `fuelNotes`; Garage issue #103).** Garage DB v46 adds
`fuel_records.notes` (`TEXT NOT NULL DEFAULT ''`, plain text, a JSON string on the wire). It syncs as
an ordinary field: old apps ignore it and old servers keep it. The fuel tab shows the notes under the
fill-up's date (HTML-escaped, line breaks kept), and the fuel form has a Notes box. While a phone still
reports schema 45, the sync snapshot is built without the column, so the notes are stored and synced
but not shown until the app is on v46.

**Mod part numbers (additive, Dec 2026, feature `modPartNumber`; issue #45).** Garage DB v47 adds
`modification_records.partNumber` (`TEXT NOT NULL DEFAULT ''`, like `supply_records.partNumber`). It
syncs as an ordinary field: old apps ignore it and old servers keep it. The Mods tab shows it, the
service report puts it in front of the description, the mods CSV has a `part_number` column and the
mod form a Part number box. The duplicate finder (`Dedupe`) leaves it out of a mod's fingerprint, so a
v46 phone (no field) and a v47 phone still match the same mod on a first sync.

**Custom document attachments (Dec 2026, feature `customDocumentAttachments`; app issue #126).**
Garage DB v48 rebuilds `custom_documents`: the single `imageUri` is replaced by `attachments` (the JSON
list maintenance records use, `TEXT NOT NULL DEFAULT '[]'`), and `category` (CustomDocumentCategory
name: REGISTRATION, INSURANCE, TAX, FINE, ROADSIDE, OTHER; default OTHER), `date` (epoch ms, nullable,
separate from `expiration`) and the LubeLogger tax record link (`lubeLoggerId`, `lubeLoggerSyncHash`,
`lubeLoggerFileLocations`) are added. All of them sync as ordinary fields (the LubeLogger columns too,
like on maintenance records). The app's migration turns an existing photo or PDF into the first
attachment and touches those rows, so they are pushed once with the new list. Server rules:

- **The store is never rewritten.** Absent fields are kept as always: a v47 phone's push (with
  `imageUri`, without the v48 columns) leaves a v48 phone's attachments, category, date and LubeLogger
  link alone, and a v48 phone's push (no `imageUri`) leaves the stored `imageUri`, so a v47 phone keeps
  showing its photo. Retention counts both `imageUri` and `attachments[].filename`, so no file either
  side names is deleted.
- **One fallback rule for v47 records:** a custom document with no `attachments` field (written by a v47
  app) stands for `[{"filename": <imageUri>}]`, exactly what MIGRATION_47_48 writes
  (`CustomDocuments.legacyAttachmentsJson`). The v48 sync snapshot, the documents tab and the edit form
  use it, and `/changes` adds it to the pulled fields (never to the store), so a v48 phone shows a photo
  a v47 phone added. v47 phones ignore the extra field.
- **What a v47 phone sees:** a document from a v48 phone arrives with every field, but the v47 app has
  no column for the attachments, category, date or LubeLogger link, so it shows the document without a
  photo (or with the photo it last had) and downloads the attached files without showing them. The
  server does not derive `imageUri` from the first attachment for old phones: doing it on a v48 push
  would write a field that phone didn't send, and when it removes or reorders files the derived value
  would go stale or point at a file the user deleted. Updating the app is the fix.
- **Known mixed-fleet gap:** a photo a v47 phone changes on a document that already has an attachments
  list is stored (`imageUri`) and kept by retention, and the v47 phone shows it, but v48 phones and the
  web list don't, since the list is the newer data. Every phone on v48 ends it.
- **Browser form:** shows Category (default Other), Date and the attachments (photos and PDFs, the
  service form's ATTACHMENTS field with `legacyFile = imageUri`). An unchanged save writes back every
  stored value and adds nothing: a v47 record keeps having no list and no category. Adding a file to a
  v47 record keeps its photo first (and keeps `imageUri`); removing that photo in the browser also
  clears `imageUri`, so v47 phones drop it too. While the newest phone that synced reports schema 47 or
  older (`clientSchema`), the form stays the single "Scan or photo" field (`editForm()`), since a list
  added there would never reach those phones.
- Dedupe still matches documents by title and reference number, so v47 and v48 copies of a document
  match on a first sync.

**Fuel odometer source (Dec 2026, feature `fuelOdometerSource`; app issue #113 phase 2, app PR #144).**
Garage DB v49 adds `fuel_records.odometerSource` (`TEXT NOT NULL DEFAULT 'MANUAL'`): `MANUAL` for a
typed reading, `GPS_ESTIMATE` when the app saved the fill-up without an odometer and stored the
previous fill-up's reading plus the GPS trip distance since then in `mileage`. `mileage` still means
"the odometer", so it syncs as an ordinary field and nothing else changes on the wire. Server rules
(`FuelOdometer.kt`):

- **Reading it:** only the exact name `GPS_ESTIMATE` is an estimate. A missing field (v48 phones,
  v48 and older backups), null or an unknown value reads as `MANUAL`, like the app's
  `Converters.toOdometerSource`. The store keeps whatever was sent; the v49 sync snapshot fills a
  missing value with the column default `MANUAL`.
- **Mixed fleet:** absent fields are kept as always, so a v48 phone's push (no `odometerSource`)
  never wipes a v49 phone's value, and `/changes` sends the stored value to every phone (v48 phones
  ignore it). Known gap: when a v48 phone types a new odometer over a v49 estimate, the record keeps
  `GPS_ESTIMATE` (that phone can't send the source and the server doesn't guess it), so v49 phones
  and the web still mark the typed reading as an estimate until someone saves it on a v49 phone or
  in the browser. Every phone on v49 ends it.
- **Calculations:** economy (`GarageData.economy`), the latest odometer, the schedule and costs per
  mile use estimated readings like typed ones. That matches the app: its `FuelEconomyCalculator`
  ignores the source, and the fill-up row shows an economy figure for a tank that ends at an
  estimate. (The app's GPS-vs-odometer % comparison, which skips estimates, has no server
  counterpart.)
- **Display:** the fuel tab shows `≈ 10,312 mi` with "GPS estimate" under it, repeats that under the
  date on phones (where the odometer column is hidden), and adds one legend line under the table.
  The vehicle page's odometer chip gets the `≈` when the latest odometer comes only from estimated
  fill-ups. The service report PDF prints `~10,312 mi` (its WinAnsi fonts have no `≈`) with a
  legend line; the fuel CSV keeps `odometer_miles` numeric and adds an `odometer_source` column
  (`MANUAL` / `GPS_ESTIMATE`).
- **Browser form:** no new field. An estimated fill-up's Odometer box says it is a GPS estimate and
  that typing the real reading corrects it. When the posted odometer differs from the stored one, the
  save writes `odometerSource = MANUAL` (the app's rule: any typed change makes it `MANUAL`). Saving
  unchanged, or changing only other fields, writes back the stored value byte for byte and adds
  nothing to a v48 record. A new fill-up from the browser gets the column default `MANUAL`.
- Dedupe's fuel fingerprint (date, odometer, gallons, cost) leaves the source out, so v48 and v49
  copies of a fill-up still match on a first sync.

**Service record shop (additive, Dec 2026, feature `maintenanceShop`; app discussion #131).** Garage DB
v50 adds `maintenance_records.shop` (`TEXT NOT NULL DEFAULT ''`, plain text, a JSON string on the
wire): the shop or garage that did the work, blank for your own work. It syncs as an ordinary field,
so nothing on the wire changes. Rules, both directions:

- **Old app, new server:** a v49 phone pushes service records without `shop`; absent fields are kept,
  so its edits never wipe a shop a v50 phone or the browser set. `/changes` sends the stored value to
  every phone; v49 phones ignore it (their apply only writes columns they have).
- **New app, old server:** the store is schema-agnostic, so a v50 phone's `shop` is stored and served
  by servers that don't know it yet; they just don't show it. Nothing is gated on the feature flag.
- **Snapshot:** while the newest phone reports schema 49, the sync snapshot is built without the
  column, so a shop is stored and synced but not shown until a phone is on v50. A shop typed in the
  browser meanwhile is stored too and appears on phones once they update.
- **Display:** the Service tab shows it in the record's meta line (store icon, also found by the
  tab's search), the service CSV has a `shop` column before `currency`, the service report PDF adds
  "Shop: <name>" after the attachment count (as the app's Service history report does), and the
  service form has a Shop / garage box offering the shops used on earlier records (a `<datalist>`,
  most recent first, one spelling each). An unchanged save adds no `shop` to a v49 record.
- **One visit, several jobs:** the app's "Save and add another" saves one record per job with the
  same date, odometer and shop; the server needs nothing for it (each job is an ordinary record, so
  schedule intervals and costs stay per job).
- Dedupe's service fingerprint (date, odometer, cost, category, task) leaves the shop out, so v49 and
  v50 copies of a record still match on a first sync.

**Battery % by voltage (additive, Dec 2026, feature `batteryVoltageTable`; Vectura Garage#168).** Garage DB v51 adds
`vehicles.batteryVoltageTable` (`TEXT NOT NULL DEFAULT '[]'`): the table the app's charging form uses to estimate the
battery % on vehicles that only show their voltage. On the wire it's the stored JSON string, a list of
`{"volts": number, "percent": whole number}`, lowest voltage first, `[]` when there is none. The app writes only tables with at
least two rows, volts above 0 and unique, and percent from 0 to 100 rising with the voltage; a table that breaks these rules
is treated as not set up. A charging session keeps only its start and end %, never a voltage.

- **On the server** it's an ordinary field: stored, synced, put in the sync snapshot and in backups. No page shows or edits it.
  Editing the vehicle or its specs in the browser leaves it byte for byte, and adds nothing to a vehicle without it.
- **Old app, new server:** a v50 phone pushes vehicles without the field; absent fields are kept, so its edits never drop a table.
- **New app, old server:** the store is schema-agnostic, so servers up to 1.5.0 store and serve it too. Nothing is gated on the
  feature flag.
- **A phone updating from v50 to v51** resets its cursor to 0 (not to "never synced") and pulls everything once: it may have
  passed a vehicle whose table it couldn't store.

**Second fuel tank (additive, Dec 2026, feature `secondFuelTank`; Vectura Garage discussion #185).** Garage DB v52 adds
`vehicles.hasSecondTank` (`INTEGER NOT NULL DEFAULT 0`), `vehicles.tank1Fuel` and `vehicles.tank2Fuel` (`TEXT NOT NULL DEFAULT ''`:
`GASOLINE`, `DIESEL`, `LPG`, `CNG`, `E85`, or empty when not set; other text is shown as it is), and `fuel_records.tank`
(`INTEGER NOT NULL DEFAULT 0`: 1 main, 2 second, 0 not recorded, which counts as the main tank).

- **Economy** follows the app's `TankEconomy`: one full-to-full chain per tank, so partial and missed fill-ups only affect their own
  tank. An odometer gap is judged on the fill-ups of both tanks and drops the segments across it. The two figures are never
  averaged. Cost per mile is for both fuels: everything paid after the first stop over the miles since it, without gaps and
  stretches that end at a missed fill-up. With `hasSecondTank` off, stored tanks are ignored and nothing changes.
- **Accuracy:** nothing records which fuel was burned, so a tank's miles include those driven on the other one. The fuel tab says so.
- **In the browser** the vehicle form has the switch and the fuels, and the fill-up form a tank choice while the switch is on. Turning
  it off keeps the stored tanks. An unchanged save adds nothing to records that don't have the fields.
- **Old app, new server:** a v51 phone pushes without the fields; absent fields are kept.
- **New app, old server:** the store is schema-agnostic, so older servers store and serve the fields but show one mixed economy.
- **A phone updating from v51 to v52** resets its cursor to 0 and pulls everything once, as from v50 to v51.

**Measured tire pressure (additive, Dec 2026, feature `measuredTirePressure`; Vectura Garage discussion #188).** Garage DB v53 adds
`maintenance_records.tirePressureFront` and `maintenance_records.tirePressureRear` (`TEXT NOT NULL DEFAULT ''`): the pressures measured in a
"Tire Pressure Check", as text with its unit like the Part numbers fields (`35 PSI`, `2.4 bar`), empty when not measured.

- **The task** is a built-in rule in both schedules (category `TIRES`, every month, no mileage). `TirePressure.kt` has the app's matching
  rules (`TirePressureCheck.kt`); keep both identical. Never logged never alerts, and a custom rule about tire pressure under another name hides it.
- **In the browser** the service form shows the fields for this task (always without JavaScript). An unchanged save keeps the stored text and adds
  nothing to records that don't have the fields. Changing the task keeps the readings.
- **Old app, new server:** a v52 phone pushes without the fields; absent fields are kept.
- **New app, old server:** the store is schema-agnostic, so older servers store and serve the fields but don't show them, and their schedule
  doesn't have the task.
- **Snapshot:** while the newest phone reports schema 52, the snapshot is built without the columns, so a reading typed in the browser is
  stored but not shown until a phone is on v53.
- **A phone updating from v52 to v53** resets its cursor to 0 and pulls everything once, as from v51 to v52.
- Dedupe's service fingerprint leaves the pressures out, so v52 and v53 copies of a record still match on a first sync.

**Receipts on fill-ups (additive, Dec 2026, feature `fuelAttachments`; Vectura Garage discussion #191).** Garage DB v54 adds
`fuel_records.attachments` and `fuel_records.lubeLoggerFileLocations` (`TEXT NOT NULL DEFAULT '[]'`), with the format and meaning they have in
`maintenance_records`: the attached files (`[{"filename", "name", "lubeLoggerLocation"}]`) and the LubeLogger files the app already mirrored.

- **Files** travel like every other attachment. The file sweep, backups and moving or copying a vehicle look at `attachments` in any table.
- **In the browser** the fuel tab shows the receipts and the fill-up form adds and removes them. An unchanged save adds nothing to records that
  don't have the field.
- **Old app, new server:** a v53 phone pushes without the fields; absent fields are kept.
- **New app, old server:** the store is schema-agnostic, so older servers store and serve the fields and files but don't show them.
- **Snapshot:** while the newest phone reports schema 53, the snapshot is built without the columns, so a receipt added in the browser is
  stored but not shown until a phone is on v54.
- **A phone updating from v53 to v54** resets its cursor to 0 and pulls everything once, as from v52 to v53.
- Dedupe's fill-up fingerprint leaves the receipts out, so v53 and v54 copies of a record still match on a first sync.

**Appearance (additive, Dec 2026, feature `appearance`).** So the web pages can match the app's
accent color, including wallpaper (Material You) colors, the app sends its **resolved** color
schemes; the server never reimplements Material's color science. The same file is written as
`appearance.json` in the backup ZIP root (restores ignore it):

```json
{"format": 1, "app": "Garage", "appVersion": "1.6.0", "generatedAt": 1796654990595,
 "paletteId": "tuner_amber", "paletteName": "Tuner Amber", "dynamicColor": false,
 "dynamicColorActive": false, "amoledDark": false, "vehicleTheming": true, "themeMode": "system",
 "light": {"primary": "#9C4300", "onPrimary": "#FFFFFF", "primaryContainer": "#FFDBCF", "...": "..."},
 "dark":  {"primary": "#FFB59A", "...": "..."}}
```

Each scheme carries the Material 3 roles by their Compose names (`primary`, `onPrimary`,
`primaryContainer`, `onPrimaryContainer`, `inversePrimary`, `secondary…`, `tertiary…`,
`background`, `surface`, `surfaceVariant`, `surfaceDim`, `surfaceBright`,
`surfaceContainerLowest…Highest`, `inverseSurface`, `inverseOnSurface`, `outline`,
`outlineVariant`, `error…`) as opaque `#RRGGBB`. `dynamicColorActive` is true when wallpaper
colors are really in use (switch on and Android 12+). Readers ignore unknown keys. The app sends it
after a successful cycle when `/info` lists `appearance` and the colors changed; a failure never
fails the sync. The server keeps the copy with the latest `generatedAt` (an old backup uploaded by
hand doesn't override newer colors), and serves `/theme.css` from it: the 12 accent roles always,
surfaces only for wallpaper colors (the app's palettes keep the web's neutral surfaces). Server
setting "Accent color": follow the app (default) or one of the app's six palettes. Vectura Blue is
the fallback until the app sends anything. Each vehicle's `themeColor` becomes its accent on the
vehicle cards and header (contrast-adjusted server-side), unless `vehicleTheming` is false.

**Settings (additive, Dec 2026, feature `settings`).** Settings that mean the same thing in the app
and on the server sync per key. Key names are the app's DataStore keys; every value is a string
(booleans `"true"`/`"false"`, numbers in plain decimal):

| key | values (app default) | server use |
|---|---|---|
| `units_type` | `imperial` / `metric` / `uk_mixed` (`imperial`; `uk_mixed` = miles, liters, UK mpg) | all distance, volume and economy display |
| `fuel_economy_unit` | `l_100km` / `km_l` (`l_100km`) | fuel economy display while `units_type` is `metric`; stored but without effect in the other units |
| `currency_code` | ISO 4217 code from the app's `AppCurrency` list (`USD`) | money: that currency's symbol before the amount, or after it for PLN, CZK, HUF, SEK, NOK and DKK |
| `theme_type` | `system` / `light` / `dark` (`system`) | `<html data-theme>`; app.css and `/theme.css` switch on it |
| `include_mods_in_cost` | bool (`false`) | mods in spending, expenses breakdown and cost per distance |
| `include_purchase_in_cost` | bool (`false`) | purchase price in the cost of ownership and dashboard totals |
| `mileage_reimbursement_rate` | decimal ≥ 0 (`0.725`) | rate a new trip starts with (each trip keeps its own, as in the app) |
| `maintenance_mileage_window` | int ≥ 0, miles (`500`) | schedule: "due soon" within this distance |
| `maintenance_days_window` | int ≥ 0 (`10`) | schedule: "due soon" within this many days |
| `document_expiration_days_window` | int ≥ 0 (`30`) | registration/insurance/document "expiring soon" (at least 1 day, like the app) |
| `default_hidden_tabs` | comma-separated `VehicleTab` names (`""`) | tabs a vehicle added in the browser starts with hidden (like the app's new vehicles) |
| `show_fuel_trend_graph` | bool (`true`) | fuel economy graph on dashboard vehicle cards |
| `show_fleet_overview` | bool (`false`) | dashboard totals row |
| `default_vehicle` | vehicle sync uuid or `""` (`""`) | listed first on the dashboard |

Per key, last writer wins: an incoming value replaces the server's when its `updatedAt` is newer, or
when the server has no value for that key; ties keep the server's. `updatedAt` is server time (the
app corrects with its tracked clock skew); a value never changed on the phone goes up with
`updatedAt = 0`, so the server's value wins if it has one and is adopted otherwise. The server clamps
an `updatedAt` later than its clock to now, so a wrong phone clock can't pin a value forever. Unknown
keys are listed in `ignored`, invalid values in `rejected`; the rest still applies. Unknown tab names
in `default_hidden_tabs` are kept so a newer app's value round-trips. The server stores them in
`server.db` (`shared_settings(key, value, updated_at)`); edits on the Settings page are stamped with
the server's time, and only when the value really changes (saving a page doesn't override the
phone). `fuel_economy_unit` was
added later (Vectura Garage issue #167) without an API change: an older server lists it in `ignored`
and the app keeps its own value and sends it again next time; an older app skips the unknown key in the
answer. Not synced: device or platform settings (palette, dynamic color and AMOLED go one way through
`/appearance`; notifications, OBD, active trip, WebDAV/LubeLogger/sync connection, driver's license).
Server-only: accent override, time zone, date format, sign-in password, app passwords, backups.

- **Idempotency**: `batchId` (UUID) responses are stored for 7 days; a retried push gets the same
  answer. Applying the same record twice is a no-op anyway (same `updatedAt` + device).
- **Pagination**: pull loops while `more`; push sends batches of 500 in outbox order, vehicles
  first so parents exist before children. A vehicle edited after its records has a higher `seq`
  than they do, so `/changes` puts the current version of every live vehicle a page's records
  belong to at the front of that page when the vehicle itself only comes later (`next` and `more`
  still follow the page's own rows). A phone that applies page by page never meets a record before
  its vehicle; the vehicle arriving again at its own `seq` is a no-op.
- **Client cycle**: `info` → upload missing files referenced by outbox rows → push (apply any
  `stale` results: the server's newer version) → pull pages and apply → download missing
  files → save cursor. Applying skips rows still in the outbox (edited locally during the
  cycle; the next push resolves them).
- Order of apply on the device: vehicles before children; a child whose vehicle doesn't exist
  (deleted locally) is skipped and logged.
- **Attachments**: Garage file names are already random (`ImageStorageManager`), so files are
  addressed by name and verified by SHA-256; blobs are stored once under
  `/data/garages/<id>/blobs/<sha[0..2]>/<sha>` (each garage has its own; `/data/blobs/` before garages). Files no live record references are deleted after 7 days
  (section 7.1).

## 7. Server storage

New `/data/sync.db` (SQLite, WAL), separate from `server.db` and the snapshots (since garages:
`/data/garages/<id>/sync.db`, one per garage, same schema; the app password picks the garage):

```sql
records(entity TEXT, uuid TEXT, updated_at INTEGER, deleted_at INTEGER, device_id TEXT,
        seq INTEGER UNIQUE, fields TEXT /* JSON */, PRIMARY KEY(entity, uuid))
conflicts(id INTEGER PK, at INTEGER, entity, uuid, winner_device, loser_device,
          winner_updated_at, loser_updated_at, loser_fields TEXT, winner_fields TEXT, restored_at)
devices(id TEXT PK, name, app_version, schema_version, first_seen, last_seen, last_push, last_pull)
push_receipts(batch_id TEXT PK, device_id, at, response TEXT)
files(name TEXT PK, sha256, size, created)
meta(k PK, v)   -- seq counter, schema version of the newest client
```

- Rows are **schema-agnostic JSON**: the server stores any entity/field, so a newer app syncs
  through an older server without loss (it just can't render the new fields).
- **Materialized view**: after accepted changes (debounced ~2 s) the server builds a normal
  `garage.db` from the store with the bundled Room schema (`schema/<v>.json` `createSql`),
  allocating integer ids and mapping `vehicleUuid` back to `vehicleId`, hard-linking blobs
  into `images/`, plus a `sync_ids(entity, id, uuid)` table for the edit pages. It is
  registered as a snapshot with source **"Sync"** and made current, so `GarageData` and every
  page work unchanged. Old "Sync" snapshots are pruned at once.
- **Coexistence with backups**: WebDAV/folder/upload ingest keeps working. Once sync is live
  (`sync_live` setting), an ingested backup is kept as history but **doesn't replace** the
  current view. The backup path stays the right choice for people who don't want sync.

### 7.1 Retention (owner decision, Dec 7, 2026)

- **Conflict log**: entries older than **30 days** are deleted (owner decision, Dec 12, 2026; was 7
  days). Files named by an unrestored entry count as in use, so a restore brings its photos back.
- **Files**: a file no live record references (photo/scan columns `imageUri*`, `*ImageUri*`, the
  pre-v39 `receiptUri`, and `attachments[].filename` of any table: service records and, from Garage
  v48, custom documents) and no unrestored conflict-log version
  references (so "Restore" brings a record back with its photos) is marked
  `files.unreferenced_since`; the
  mark is cleared when a record uses it again. After **7 days** unused, its index row is deleted,
  then its blob once no other file name shares the same SHA-256. The next sync snapshot no
  longer contains it.
- Runs at server start and every 6 hours (`SyncRetention`). Push receipts were already kept 7 days.
- The Sync page says how long unused files (7 days) and conflict entries (30 days) are kept and lists how many unused files are waiting.
- `GET /info` reports `retentionDays: 7` (unused files) and `conflictRetentionDays: 30` (additive fields). A phone that still has a deleted file
  uploads it again on its next sync if a record references it (`/files/missing` lists it).

## 8. Initial sync and bootstrapping

| Situation | What happens |
|---|---|
| Empty server, phone with data | Phone pushes everything (all rows + tombstones, not just the outbox). |
| Server has data, fresh phone | Phone pulls everything. |
| Server has data, phone has *different* data (never synced) | App asks: **"Replace this phone's data with the server's"** (default; a local backup ZIP is written first) or **"Merge"** (keeps both; may duplicate). |
| Second phone restored from a v40 backup of the first | UUIDs match; pull is mostly no-ops. |
| Phone with data meets a non-empty server, user picks **Merge** | App calls `POST /match` with its rows before the first push and reuses the server's uuid for each match (section 8.1); remaining duplicates can be removed on the server's Sync page. |
| Seed server from an existing backup ZIP | Server action "Use this backup as the sync data" for **schema ≥ 40** snapshots (they carry UUIDs, so the phone's first sync matches). For < 40 the action is hidden: update the app, back up again. |

### 8.1 Merge help: `/match` and the duplicate list

"Merge" keeps both datasets, so the same vehicle or fill-up can end up twice under two uuids.
The server owns one set of matching rules (`Dedupe.kt`) and offers them two ways:

- **Before pushing** (app): `POST /api/sync/v1/match` with the device's rows (`fields` as on the
  wire, children with `vehicleUuid`). Vehicles match by VIN (11+ characters, case-insensitive),
  else year + make + model + trim; records match only within the matched vehicle, by date (UTC
  day), odometer and amount (service: + category and task; fuel: gallons and cost; charging:
  kWh and cost; trips: start date and odometers; mods: title, date, cost; supplies: description,
  part number, date, cost; documents: title + reference; schedule rules: task; torque specs:
  component; notes: title + content). Each server record matches once. For batches, pass the
  vehicle matches from earlier calls as `vehicleMap {localUuid: serverUuid}`. The app then
  rewrites its local uuids to the server's (and the derived keys that depend on the vehicle uuid)
  and pushes only real differences. Tables keyed by vehicle or vehicle + name converge by
  themselves once the vehicle uuid matches.
- **After the fact** (server): the Sync page lists **possible duplicates** among live records with
  the same rules and offers "Keep one, remove N". For vehicles, the copies' records move to the
  kept vehicle first (vehicle-keyed records only when the kept vehicle has none), then the copy
  is deleted; all of it as `web` edits, so phones follow on their next sync. Every removed copy is
  written to the conflict log (and a copy's vehicle-keyed record that didn't move, as the
  overwritten version of the kept vehicle's), so a wrong guess is restorable for 30 days.

## 9. Multi-device, deletes and safety

- Any number of devices; each is a row in `devices` (named in the app settings, default the
  phone model). The web editor is device `web`.
- Deleting a vehicle tombstones its children on the originating device (cascade triggers).
  The web editor cascades tombstones on the server for the same result.
- An edit and a delete race by the same LWW rule; a deleted record that "wins" over an edit is
  logged and can be restored from the log.
- **Mass-delete guard** (as in `LubeLoggerRecordSync`): if a push would delete more than half
  of the server's rows (and at least 20), the app stops and asks for confirmation in sync
  settings. Covers "Delete all data" and a broken restore.
- **Server-side guard** (Dec 2026): the server applies the same rule, so an app without the
  check (or a broken one) can't wipe the store. Deletes of live records are added up per device
  over 15 minutes (a wipe split into 500-record batches counts as one) and compared with the live
  record count at the start of that window. When the total is ≥ 20 and more than half, the push
  is refused with **409** `{error: "mass_delete", deletes, liveRecords, minDeletes}` and nothing in
  that batch is applied. The app shows its confirmation; once the user confirms, it pushes again
  with `confirmDeletes: true`. The Sync page shows the refused attempt until a confirmed push or
  "Dismiss". Browser deletes (one record, or one vehicle with its records) are not guarded.

## 10. Schema and version drift

- Wire format = table + column names, so ordinary additive Room migrations need **no protocol
  change**. Renames/type changes need a server mapping (like `GarageData`'s tolerant reads).
- `apiVersion`/`minApiVersion` in `/info`: the app refuses to sync with an incompatible server
  and says which side to update. v1 is additive-only; a breaking change means `/api/sync/v2`
  served alongside v1 for at least two releases.
- Unknown entities/fields are stored by the server and ignored by apps that don't know them;
  absent fields are preserved on merge (section 5).
- CI (both repos): Garage's newest `app/schemas/*.json` must be vendored in `schema/` before a
  server release; the existing release rule (schema bump ⇒ server release) still applies.

## 11. Security

- App passwords only (revocable per device, never the admin password); Argon2id hashes as
  today, with a short in-memory cache of successful checks so a sync doesn't hash 10 times.
- Same rate limiter as login and `/dav/`; 401 makes the worker stop retrying (like
  `CloudBackupWorker`).
- TLS through the user's reverse proxy or Tailscale; the app warns before sending credentials
  over plain HTTP to a non-private address.
- Input limits: 500 records and 5 MB JSON per push, 50 MB per file, file names
  `[A-Za-z0-9._-]{1,200}`, SHA-256 verified; entity names `[a-z_]{1,64}`.
- Browser edits use the session + CSRF form protection that already exists.
- No outbound connections, no telemetry; the app keeps its no-tracking stance (only the
  user-configured URL is contacted).

## 12. UX

**App** — Settings › Data, Backup & Sync › **Vectura Garage Server sync** (new screen beside WebDAV):
server URL, username, app password (stored like the WebDAV password in `SecurePreferences`),
device name, **Test connection**, **Enable sync**, **Sync now**, status line in the style of
`LubeLoggerSyncStatus` (never synced / syncing / last success / failed with reason, clock-skew
warning), counts (pending changes, last pulled), and **Conflict log** (list from `/conflicts`:
record, which device won, when, the overwritten values). Scheduling: `GarageSyncWorker`
(Hilt, `CoroutineWorker`) as unique periodic work every 15 min with a network constraint, plus a
one-time run on **Sync now** and after app start. Failures that won't fix themselves (401,
incompatible server) stop retrying, as `CloudBackupWorker` does.

**Server** — a **Sync** page: on/off state, last change, record counts per entity, devices
(name, app/schema version, last push/pull, revoke = revoke its app password), the conflict log
with "restore this version" (writes the loser back as a new edit), and the "use this backup as
sync data" action. Phase 3: edit/add/delete forms for vehicles, service and fuel records first.

**Browser editing, all tables (owner decision, Dec 7, 2026; built Dec 2026).** Every synced table
has an edit form (`SyncForms.kt`), reached from the normal vehicle tabs while the dashboard shows
synced data: "Edit vehicle" in the header, add buttons per tab plus an "Add" bar on the overview
(so empty, hidden-when-empty tabs can be filled), and edit/delete icon buttons on each row, card
or table line. Details:

- Units as displayed (km/L converted back to miles/US gallons), dates as local days (the time of
  day is kept when only other fields change), choices by the app's enum names.
- **Saving never changes what you didn't change**: a field posted exactly as the form showed it
  keeps the stored value byte for byte (no rounding to the shown decimals, no unit round trip, no
  trimming or 500-character cut of text the app wrote, 0/1 checkboxes stay 0/1, the attachments
  and "Your specs" JSON stay as stored, unchanged spec lines keep their entries). Fields the form
  doesn't show are kept by the absent-field merge. `SyncRoundTripTest` saves every form unchanged
  with every column filled and checks this.
- Computed columns: fuel `pricePerGallon`, trip `calculatedDistance`, note `lastUpdated`, only
  recomputed when one of their inputs changed (cross-field checks likewise).
- Key tables: specs, parts and registration use the vehicle uuid (edit in place or create);
  skipped schedule items and recall states use `<vehicleUuid>/<taskName|campaignNumber>`, so
  their key field is read-only once saved (delete and add to change it).
- Photos and documents: `FILE` fields (vehicle photos, mod photos, registration/insurance/purchase
  scans, document scans) and the service `attachments` list accept JPG/PNG/WebP/GIF/PDF uploads
  (multipart, 50 MB each). Files are stored as blobs by SHA-256 under a new name
  `web-<uuid>.<ext>` and phones download them on their next pull like any synced file. Removed
  files fall under the 7-day retention.
- Deletes go through a confirmation page (works without JavaScript); deleting a vehicle lists how
  many records go with it. Every form carries the CSRF token; uploads are stored only after the
  CSRF field (first in the form) matched; "back" links must be local.
- Dashboard ids are stable (`local_ids` table in sync.db), so `/vehicles/3` keeps pointing at the
  same vehicle after edits, and a web edit rebuilds the dashboard before redirecting.

### 12.1 Scan to connect (Dec 2026)

Pairing a phone in one step. The server shows a QR code with this link (`ConnectLink.kt`, drawn by
`QrCode.kt`, no request leaves the server):

```
vecturagarage://connect?v=1&url=<base URL>&user=<username>&pass=<app password>
```

- `v`: payload version, `1`. The app refuses other versions ("update the app") and ignores
  unknown extra parameters, so later fields can be added within version 1.
- `url`: the server's base URL without a trailing slash; the sync API is `<url>/api/sync/v1`,
  WebDAV is `<url>/dav/`. It is `GARAGE_BASE_URL` when set, else the scheme, host and port the
  browser used (`X-Forwarded-*` from a reverse proxy count, as everywhere else), default ports
  left out. A loopback address (`localhost`, `127.x`, `::1`) is still encoded, with a warning
  that a phone can't reach it. The page prints the encoded address.
- `user`, `pass`: the signed-in username and a new app password.
- Values are percent-encoded (RFC 3986, space as `%20`). A typical link is about 110 bytes; the
  encoder takes up to 213 (version 10-M). A longer one shows the values to type in instead.

**Where (owner decision, Dec 12, 2026): only two places**, both creating a fresh app password
for the code because app passwords are never shown again (`ConnectPhonePage.kt`):

1. Right after first-run setup: finishing the recovery codes opens `/settings/connect?first=1`
   ("Connect your phone") with **Create QR code** (POST + CSRF, creates "Phone (QR)") and a
   "Skip, I'll do this later" link to the dashboard. Skipping creates no app password.
2. **Settings › Connect a phone** (`/settings/connect`, the private garage like the other settings
   pages): **Create QR code** (POST + CSRF) creates "Phone (QR code)". GET alone never creates one.

The new password waits in memory under a random key until the page shows it once
(`Cache-Control: no-store`); reloading or leaving the page hides it. The page says the code works
for one phone and how to revoke it. The Backups page's app-password reveal has no QR code; it
links to Settings › Connect a phone. The page also offers the link itself ("Open in Vectura
Garage") for a browser on the phone.

The app (Settings › Data, Backup & Sync › Vectura Garage Server sync › **Scan to connect**, or the
tapped link) parses the link (rejects other schemes and versions, non-http(s) URLs, URLs with
credentials, missing fields), shows a confirmation sheet (address, username, masked password,
the plain-HTTP warning for non-LAN hosts) and saves nothing before **Connect**. Connect writes the
same settings as manual entry, runs the normal connection test and offers to turn on sync, which
goes through the unchanged first-sync flow (Replace / Merge / Cancel). When WebDAV Cloud Sync is
not set up yet, its address (`<url>/dav/`) and the same app password are filled in, with backups
left off (an immediate upload would become a new dashboard snapshot before the user chose sync).

## 13. Testing

- **App JVM tests**: wire mapping (row ↔ JSON, `vehicleId` ↔ `vehicleUuid`, derived keys),
  the LWW/apply rules, file-reference extraction.
- **App instrumented tests** (emulator): `MIGRATION_39_40` with `MigrationTestHelper` (backfill,
  unique UUIDs, derived keys), and trigger behavior per table: insert / update / REPLACE /
  cascade delete / `applying` suppression.
- **Server tests** (Ktor test host): push/pull/cursor paging, idempotent replay, stale push,
  conflict logged, clock clamp, absent-field merge, file upload with bad hash rejected, auth,
  materialized snapshot renders the dashboard. `SyncRoundTripTest` is the loss regression test:
  every column of every table of the newest bundled schema (files and unknown future fields
  included) through push, snapshot, every edit form saved unchanged, a paged pull applied like the
  app does, and retention with the clock 8 days ahead, compared byte for byte.
- **End to end**: throwaway server container on another port + debug APK on the R340 emulator:
  edit on phone → visible on web; edit on web → visible on phone; conflicting edits → LWW and a
  conflict-log entry; delete vehicle → children gone on both sides.

## 14. Risks

| Risk | Mitigation |
|---|---|
| Trigger bugs silently stop syncing a table | Per-table trigger tests; generated from one table list |
| Mass deletion propagates ("Delete all data", bad restore) | 50% guard + confirmation; server keeps backup snapshots for rollback |
| Concurrent edits to different fields of one record lose one side | Logged with full loser record; one-click restore |
| Duplicates when merging two never-synced datasets | Default to "replace phone with server" and write a local backup first |
| Schema drift between app and server releases | Schema-agnostic store, absent-field merge, CI check, release rule |
| Large photo libraries on first sync | Content hashes, resumable per file, Wi-Fi-only option |
| Maintenance cost doubles (two sync engines: LubeLogger + Vectura Garage Server) | Shared patterns; both are opt-in; document that using both at once is supported but not recommended |

## 15. Milestones (small PRs)

| # | Repo | PR | Effort |
|---|---|---|---|
| 1 | Garage-Server | This design doc | done |
| 2 | Garage | `hermes/sync-foundation`: migration 39→40, entity columns, triggers, outbox/tombstones, migration + trigger tests | 1 day |
| 3 | Garage-Server | `hermes/sync-api`: `sync.db`, `/api/sync/v1`, LWW + conflict log, files, materialized snapshot, Sync page (status, devices, conflicts) | 1–2 days |
| 4 | Garage | `hermes/sync-client`: API client, engine, `GarageSyncWorker`, settings screen + conflict log | 1–2 days |
| 5 | Garage-Server | Browser editing for vehicles, service, fuel (phase 3 start) | 1 day |
| 6 | both | Initial-sync choice UI, mass-delete confirmation, "restore loser", seed from v40 backup, file GC | 1–2 days |
| 7 | both | Hardening from real use; release notes; SETUP.md section | ongoing |

Honest total: about 1–2 weeks of agent work plus owner testing on a real phone, then ongoing
upkeep with each schema change.

## 16. Open questions for the owner

1. **Initial merge default**: when a phone with its own data meets a non-empty server, is
   "replace phone data with server data (after a local backup)" the right default?
2. **Sync interval**: 15 minutes plus "Sync now" and app start, or also immediately after each
   edit (more battery/network, feels more live)?
3. **LubeLogger fields**: sync them between devices (proposed, avoids duplicate uploads) or keep
   them per device?
4. **WebDAV backup to the same server** once sync is on: keep it (history/rollback, proposed) or
   turn it off automatically?
5. **Deleted photos**: decided Dec 7, 2026: files no record references are deleted after 7 days
   (section 7.1).
6. **Conflict log retention**: decided Dec 7, 2026: 7 days; changed Dec 12, 2026 to 30 days (section 7.1).
7. **Wi-Fi-only** option for photo upload/download: wanted?
8. **Multiple households** on one server: no longer out of scope. Approved design (private
   garage per account plus household garages, one sync store per garage):
   [MULTI-USER-DESIGN.md](MULTI-USER-DESIGN.md).
