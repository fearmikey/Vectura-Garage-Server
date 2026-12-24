# Inspection certificates, "Inspection done" and inspection history (design)

Status: **approved by the owner** (Dec 23, 2026: "Accept all recs"). Server part built in `Inspections.kt`;
the app part follows in Vectura Garage. Part of #53 (Vectura Garage Server), requested by @ipanmeri. Section 11
records the decisions (every recommended answer); section 12 notes what the build settled.

## 1. The request

From #53 (Italy, where a passed inspection, the *revisione*, gives you an A4 certificate instead of a sticker):

1. **PDF certificates on Documents › Inspection**, syncing to the Android app, the way an insurance
   certificate PDF can be added to Insurance today.
2. **An "Inspection done" button** that sets the last inspection date to today and moves the expiration
   forward by the vehicle's interval. The interval comes from the existing dates (expiration year minus
   last inspection year). In Italy a new car's first inspection is due after 4 years, then every 2 years.
3. **A history of past inspections** under the current one.

## 2. Goals and non-goals

Goals:

- Attach one or more files (PDF or photo) to an inspection, on the server and in the app, both ways.
- One action (web and app) that records a passed inspection and rolls the dates forward. It always
  shows the new dates before saving, and nothing changes without that confirmation.
- A list of past inspections with date, result, odometer, cost and certificate.
- Works in a mixed fleet: a phone on an older app version and the server don't lose or mangle each
  other's data.
- Keep reminders right: one renewal reminder per vehicle for inspection, as today.

Non-goals (for now):

- Country rule tables (Italy, Germany, US states). The interval is inferred and can be edited (section 6).
- Emissions/smog tests. They have the same shape, so the code should leave room for them, but
  they're not built in the first PRs (question 8).
- OCR of certificates.

## 3. What exists today

### App (Vectura Garage, DB v48 on master)

| Piece | Where | Notes |
|---|---|---|
| Inspection fields | `VehicleRegistrationInsurance`: `inspectionDate`, `inspectionExpiration`, `inspectionResult`, `inspectionNotes` (plus `inspectionSticker*`, `emissions*`) | 1:1 table per vehicle, sync key `<vehicleUuid>` (derived). **No file slot for inspection.** Registration (2 files), insurance (1), purchase (1) have single-file `*ImageUri` columns that already take a PDF (issue #84, `allowPdf = true`). |
| Inspection card | `ui/vehicle/RegistrationInsuranceScreen.kt` `InspectionCard`; editor `EditRegistrationInsuranceScreen.kt` (Inspection tab) | Shows expires / last inspected / result / notes with an expiration chip. |
| Reminder | `data/schedule/DocumentExpirationEngine.kt` | One "State Vehicle Inspection Renewal" reminder from `inspectionExpiration`. Custom documents with an `expiration` remind too. |
| Custom documents | `CustomDocument` (`custom_documents`) | v48 (issue #126): `category` (REGISTRATION, INSURANCE, TAX, FINE, ROADSIDE, OTHER; stored by name, unknown names read back as OTHER), `date`, and an **`attachments` JSON list** that replaced the single `imageUri` (MIGRATION_47_48 moved an existing file into the list). Synced with LubeLogger **tax records**. |
| Timeline records | `MaintenanceRecord` (`maintenance_records`) | `date`, `mileage` (required), `cost`, `description`, `notes`, `category` (includes `INSPECTION`), `taskName`, `attachments` (same JSON list since v39). Synced with LubeLogger service records, attachments included. Special records are already recognized by a fixed English `taskName` (`"Odometer Check-in"`, `"OBD2 Scan"`). |
| Sync | `SyncSchema`, wire = table + column names, JSON columns travel as their stored string | Additive columns need no protocol change. A new table or column needs a Room migration, a new `schemas/<v>.json` and a server schema copy. |

### Server (Vectura Garage Server, `main`)

| Piece | Where | Notes |
|---|---|---|
| Documents tab | `Sections.kt` `documentsTab` | Inspection is a `group("Inspection", ...)` card with facts only, no files. Registration, insurance and purchase show their `*ImageUri` files through `imageStrip`. |
| Edit form | `SyncForms.kt` `EditForm("vehicle_registration_insurance", ...)` | Inspection section has `inspectionDate`, `inspectionResult`, `inspectionExpiration`, `inspectionNotes`, sticker fields; no `file(...)` field. `FieldKind.ATTACHMENTS` exists for service records (`mergeAttachments`, upload + remove). |
| Expirations | `GarageData.kt` | `Expiration("Inspection", inspectionExpiration)` feeds the dashboard and reminders. |
| In-flight: app schema v48 | branch `hermes/schema-48-custom-documents` (not merged yet) | Adds `CustomDocuments.kt`: `custom_documents.attachments` replaces `imageUri`, with a legacy rule (a v47 record's `imageUri` is its one attachment), `attachmentList()` in `Sections.kt` (photo thumbnails + PDF chips), `EditField.legacyFile`, the `customDocumentAttachments` `/info` feature and the category labels. **Every option below reuses its attachment rendering and ATTACHMENTS editing.** |

### Sibling work that touches the same numbers

- App issue #113 (GPS fuel tracking): phase 1-2 bump the app DB to **v49**. Any app schema change for #53
  would be **v50** and has to wait for that PR to merge (one DB version per merged PR).
- App issue #137 is changing the Timeline odometer dialog. #53 doesn't touch it.

## 4. Options

Two questions decide the design: **where the certificate files live** and **where the history lives**.

### Option A: new columns and a history table

- Add `inspectionAttachments` (JSON list) to `vehicle_registration_insurance`, and a new table
  `inspection_records` (`uuid`, `vehicleId`, `date`, `expiration`, `result`, `mileage`, `cost`, `notes`,
  `attachments`).
- App: DB v50 (after #113's v49), Room migration + test, `SyncSchema` entry, backup/restore, editor and card,
  history list. LubeLogger has no matching record type, so the history wouldn't sync there.
- Server: vendor `schema/50.json`, raise `SchemaSupport.MAX_KNOWN`, new entity in sync/materializer/edit
  forms, a new `/info` feature so the app knows the server understands the table, fixture tests.
- Mixed fleet: a v49 phone ignores the new table and column; the server keeps them.
- **Effort: large** (about 2 PRs per repo, plus a server release in lockstep with the app). The most
  "correct" model, but it duplicates what timeline records already do.

### Option B: certificates as custom documents (category INSPECTION)

- Add `INSPECTION` to `CustomDocumentCategory` (stored by name, so **no schema change**). Each passed
  inspection becomes a custom document: title "Inspection", `date` = inspection date, `referenceNumber` =
  certificate number, `cost` = fee, `attachments` = the PDF (v48 list, reused as is).
- History = custom documents with category INSPECTION, newest first, shown under the Inspection card
  (and hidden from the generic document list so they don't show twice).
- "Inspection done" = create that document + update `inspectionDate`/`inspectionExpiration` on the section.
- Problems:
  - **Duplicate reminders.** A custom document's `expiration` creates its own renewal reminder. History
    documents must leave `expiration` empty, or every reminder engine (app, server, and every *older* app
    in a mixed fleet) needs a special case for INSPECTION. Older apps can't get the special case.
  - Older apps show these as "Other" documents in the main list (harmless, but cluttered).
  - LubeLogger: they sync as **tax records**, which is the wrong bucket for an inspection.
  - No odometer field, though Italian certificates print the odometer reading.
- **Effort: medium** (app: enum value, card + history + done dialog; server: category label, card + history
  + done form). No schema bump.

### Option C (recommended): history = timeline inspection records carrying the certificate

- Each passed inspection is a **timeline record** (`maintenance_records`) with `category = INSPECTION`
  and a fixed English `taskName = "Vehicle Inspection"` (translated only for display, the same pattern as
  `"Odometer Check-in"`). It holds `date`, `mileage` (odometer at the inspection), `cost` (the fee),
  `description` (result, e.g. "Passed"), `notes` (station, remarks) and **`attachments` (the certificate
  PDF or photos)**.
- The section fields stay the single source of the *current* state and of the reminder:
  `inspectionDate`, `inspectionExpiration`, `inspectionResult`.
- **Documents › Inspection card** shows the current dates as today, plus the newest inspection record's
  attachments as "Certificate" (PDF chips / thumbnails, reusing the v48 `attachmentList()` on the server),
  plus a **History** list of earlier inspection records (date, result, odometer, cost, files).
- **"Inspection done"** writes one inspection record and updates the section's date, expiration and result
  in one transaction (app) or one sync edit batch (server).
- Why this fits:
  - **No schema change in either repo**, so no DB bump and no lockstep release. Phones on the current app
    sync, show and keep these records already (as Inspection timeline entries with attachments).
  - Attachments already sync both ways with their files (blobs), and to LubeLogger as service record
    documents.
  - The fee lands in Expenses and cost of ownership, and the odometer reading joins the timeline (with the
    #118 order checks), which is right for an inspection.
  - Reminders don't change: timeline records don't remind; the section's expiration still does.
- Costs:
  - Timeline records need a mileage. "Inspection done" prefills the latest known odometer (and can offer
    "Read from OBD" from #113 phase 4 once that merges); back-filling an old certificate asks for it.
  - The Documents card reads timeline records (one extra query on both sides).
  - The schedule must not treat "Vehicle Inspection" as a service task: check that no schedule template
    or custom rule matches that name (none does on master; a test pins it).
- **Effort: medium**, a bit less than B (no new category on the wire, no reminder special case).

### Comparison

| | A: new table + column | B: custom documents | C: timeline records |
|---|---|---|---|
| App DB bump | yes, v50 after #113's v49 | no | no |
| Server schema/feature work | vendor 50.json, new entity, `/info` feature | category label | none |
| Files | new JSON column | v48 custom document attachments | maintenance record attachments (same JSON format, same server ATTACHMENTS editing) |
| History | dedicated table | category filter | `taskName` filter |
| Reminders | unchanged | duplicate risk on older apps | unchanged |
| Odometer + fee | yes | fee only | yes (fee counts in Expenses) |
| LubeLogger | not synced | tax records (wrong bucket) | service records with documents |
| Older phones in the fleet | ignore it | see "Other" documents | see Inspection timeline entries |
| Effort (both repos) | large | medium | medium |

## 5. Recommended design (option C) in detail

### 5.1 Data

- Inspection record = `maintenance_records` row: `category = "INSPECTION"`, `taskName = "Vehicle Inspection"`,
  `date` (local midnight of the inspection day, as the date pickers store it), `mileage` (canonical miles,
  like every record), `cost`, `description` = result text (default "Passed"; free text, since results vary by
  country), `notes`, `attachments`.
- A shared constant in each repo (`InspectionRecords.TASK_NAME`), never translated in storage.
- **Current certificate** = attachments of the newest inspection record by date. If the newest record has no
  file, the card says "No certificate attached" with an attach action that edits that record.
- **Back-filling** (the user already has `inspectionDate` but no record): "Attach certificate" on the card
  creates the inspection record for `inspectionDate` with the result from the section, asking only for the
  odometer and the file.
- The section's `inspectionResult` mirrors the newest record's result, so older apps and the existing card
  stay right.

### 5.2 Sync impact

- **App:** none on the wire. No `SyncSchema` change, no migration, no new `schemas/*.json`. A DB bump is not
  needed; if the owner prefers option A, the bump would be v50 and follow #113's v49 (Child A owns v49).
- **Server:** none on the wire. No vendored schema, no `/info` feature (old phones already understand
  everything that's written). The server-side "Inspection done" writes a `maintenance_records` row and an
  update of `vehicle_registration_insurance` through the existing sync edit path, with every non-null column
  filled (`notNullColumns`).
- **Mixed fleet:** a phone on the current release sees the record as an Inspection timeline entry with its
  PDF; when it later updates, the same record moves into the Documents history. Nothing to migrate.
- **Backups:** the ZIP already holds timeline records and their files.

### 5.3 Reusing the schema-48 server work

The server PR for app schema v48 (branch `hermes/schema-48-custom-documents`) adds `attachmentList()` (photo
thumbnails, PDF chips that open `/files/<name>`) and the ATTACHMENTS editing with removal. The Inspection
card's certificate and the history rows use `attachmentList()` as is, and the "Inspection done" form uses the
same multipart upload as service record attachments. So #53's server PR goes **after** that PR.

## 6. The interval rule

Pure function in each repo (`InspectionInterval.next(...)`), unit-tested with the cases below.

1. **Interval (years):**
   1. If there are at least two inspection records: the gap in years between the two newest
      (rounded to whole years, accepted if 1..10).
   2. Else if the section has both dates: `year(inspectionExpiration) - year(inspectionDate)`, accepted if 1..10.
   3. Else: **2 years** (the default; question 4).
   - Example, Italy, new car: before the first inspection there's no `inspectionDate`, only an expiration 4
     years after registration. Rule 1.3 gives 2, which is right for every later inspection. The first-4-years
     interval is never inferred, because it only applies before the first inspection, when the expiration is
     already entered.
   - Example, last 2024-05-10, expires 2026-05-31: interval 2.
   - If a user had entered the registration date as "last inspection" (exp - last = 4), the dialog shows the
     4-year result and they change it once; after that, rule 1.1 takes over.
2. **New expiration** = inspection date (default today) + interval years. If the old expiration was the
   **last day of a month** (Italy and Germany count to the end of the month), the new one is also the last day
   of its month. Otherwise same day and month (Feb 29 becomes Feb 28).
3. **Never silent:** the dialog shows "Next due: <date> (every N years)" with chips 1 / 2 / 3 / 4 years and a
   date field. The user can change both before saving.
4. Rolling from the **inspection date**, not the old expiration, matches Italy and Germany (counted from the
   inspection month) and most US states. Inspecting early therefore moves the due date earlier; the dialog
   makes that visible (question 3).

## 7. UI

### App (Vectura Garage)

- **Documents › Inspection card:** current fields as today; a "Certificate" row with PDF chips / thumbnails
  (existing `ViewPdfChip`, photo viewer); **"Inspection done"** button; a **History** section listing earlier
  inspections (date, result, odometer, cost, file chips). Tapping a row opens the timeline record editor.
- **"Inspection done" dialog** (bottom sheet): date (today), result ("Passed"), odometer (prefilled with the
  latest reading; "Read from OBD" once #113 phase 4 is merged and an adapter is saved), cost, notes, attach
  PDF/photo (same picker as the custom documents: `OpenDocument` for PDFs and images, copied into app storage),
  and the computed next due date with the interval chips. Save writes the record and the section in one Room
  transaction, then refreshes widgets and reminders.
- Editing the section by hand (Edit › Inspection tab) stays as is.
- Timeline: the record shows as an Inspection entry named "Vehicle inspection" (translated), with its files.
- Strings in all 13 locales (`TranslationCompletenessTest`).

### Web (Vectura Garage Server)

- **Documents tab, Inspection card:** facts as today, a Certificate line through `attachmentList()`, an
  **"Inspection done"** button for editors, and a **History** list below (date, result, odometer, cost, files).
  Viewers see everything without the buttons.
- **"Inspection done" page** (`/vehicles/<id>/inspection/done`, its own route class entry, CSRF token,
  `call.garage(EDITOR)`): the same fields as the app, the upload field (multipart, PDF or image), and the
  computed next due date with a select for 1 / 2 / 3 / 4 years. No JavaScript needed; `app.js` may update
  the shown due date live.
- Service record pages already show the record and allow editing its attachments.

## 8. Testing

- App: JVM tests for `InspectionInterval` (all cases in section 6, month-end, Feb 29), the "done" use case
  (record + section in one transaction, odometer order check), the history query (only `taskName =
  "Vehicle Inspection"`, OBD scans excluded), and a schedule test that the task name matches no rule. Emulator:
  done → card, history, timeline entry, PDF opens; sync round trip with a local server build.
- Server: unit tests for the interval rule and the done handler (rows written, required columns, CSRF,
  viewer refused), route class test, `documentsTab` rendering with and without a certificate, and a sync
  test that a phone pull returns the new record with its file.

## 9. Build plan and merge order

1. Server: `hermes/schema-48-custom-documents` (in flight) merges first; #53 reuses its attachment rendering.
2. App: #113 PRs (v49 by Child A, phases 2-4) merge in their own order; #53 is independent of them under
   option C (no DB bump), apart from the optional "Read from OBD" button, which goes in once #113 phase 4 merges.
3. Server PR for #53 (card, history, done page). It writes only existing columns, so it can ship before the
   app PR; phones on the current release already show the records.
4. App PR for #53 (card, history, done dialog). No server release needed for it.
5. With option A instead: server PR with `schema/50.json` + feature flag first, then the app PR with v50,
   released together.

## 10. Risks

- `taskName` as an identifier: a user who renames the record's task in the editor drops it from the history.
  The record editors (app and web) should keep the task name read-only for inspection records.
- Two phones marking the same inspection done offline create two records; the existing duplicate checks
  (app `SyncMerge.sameRecord` and server `Dedupe`: same day, mileage, cost and task name) already catch that shape
  when the values match.
- Records with a missing or 0 mileage (back-filled without a reading) would confuse odometer stats; the dialog
  requires a reading, and the #118 order check warns.

## 11. Decisions (owner accepted every recommendation, Dec 23, 2026)

1. **Data model:** option C (timeline inspection records with attachments, no schema change), B (custom
   documents with category INSPECTION) or A (new table + column, app DB v50)? Recommended: **C**.
2. **Task name:** fixed English `"Vehicle Inspection"`, translated for display only? Recommended: **yes**.
3. **Roll forward from** the inspection date (inspecting early moves the next due date earlier) or from the
   old expiration? Recommended: **from the inspection date**, with month-end kept when the old expiration was a
   month end, and the result shown before saving.
4. **Default interval** when nothing can be inferred: 2 years (Italy's and Germany's regular interval) or 1
   year (many US states)? Recommended: **2 years**, editable with 1 / 2 / 3 / 4 chips.
5. **Country presets** (Italy 4 then 2, Germany 3 then 2, ...): skip for now and rely on inference + editing?
   Recommended: **skip**.
6. **Odometer required** on an inspection record (timeline records need one): prefill the latest reading and
   require it? Recommended: **yes**, with "Read from OBD" once #113 phase 4 is merged.
7. **Result text:** free text with "Passed" as the default (results differ by country: *Regolare*, *mit
   geringen Mängeln*...)? Recommended: **free text, default "Passed"**. A "failed" result still writes the record
   but does not roll the expiration forward.
8. **Emissions/smog tests:** same "done" action and history for the Emissions section later, using
   `taskName = "Emissions Test"`? Recommended: **yes, as a follow-up PR** after inspection is in use.
9. **Show history records in the Timeline too** (they are timeline records) or hide them there? Recommended:
   **show them** (they carry odometer and cost, like any service).
10. **Order:** server PR first, then the app PR, both after the server's schema-48 PR? Recommended: **yes**.

**Decided:** the owner accepted all recommended answers above (1 C, 2 yes, 3 from the inspection date, 4 two years,
5 skip presets, 6 odometer required, 7 free text default "Passed", 8 emissions as a follow-up, 9 show in Timeline,
10 server PR first, both after the schema-48 server PR).

## 12. Details settled while building

- **Failed inspections:** the outcome is an explicit Passed / Failed choice next to the free-text result (text
  can't be matched across languages). Failed writes only the record; the registration's date, expiration and
  result keep describing the inspection that is still valid. A "Passed" left in the result box with Failed picked
  is stored as "Failed".
- **Re-tests and failed inspections:** rule 1.1 only counts records up to the registration's last inspection date (a
  later record is a failed inspection that didn't move the dates), and a gap that rounds to 0 years (a re-test weeks
  after a failed inspection) is skipped, so the gap is taken to the next older record.
- **Current certificate:** the record dated on the registration's last inspection day (the newest record when no
  date is saved). The history lists the other records, so a failed inspection shows there.
- **No JavaScript:** the page carries the due date it showed; if the posted date or interval gives another one,
  nothing is saved and the page comes back with the new date to check (uploaded files ride along). A due date
  typed by hand always wins.
