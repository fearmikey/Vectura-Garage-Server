# Changelog

All notable changes to Vectura Garage Server are recorded here. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/) and the project uses
[Semantic Versioning](https://semver.org/).

## [Unreleased]

### Added

- **One phone, several garages: server side** (#105, [design](docs/MULTI-USER-DESIGN.md#15-phase-2-household-vehicles-on-members-phones); `/info` feature `garages`).
  An app password can now cover your private garage and every household you are in: tick "Also sync my household garages" under
  Settings › Connect a phone or on your Backups page. It needs a version of Vectura Garage that can show several garages; older versions
  keep syncing your private garage with it. App passwords you already have don't change. Household viewers can sync that household but
  not change it. Removing a member, or disconnecting their phones, stops the household on their phones without touching their own garage.
- **Receipts on fill-ups** (Garage DB v54, `fuel_records.attachments` and `lubeLoggerFileLocations`; `/info` feature `fuelAttachments`;
  Vectura Garage discussion #191). Photos and PDFs attached to a fill-up in the app show under it on the fuel tab, and the fill-up form can
  add and remove them, as on service records. They are in backups and go along when a vehicle is moved or copied. Phones on an older app keep
  syncing and never remove a receipt. Bundles schema 54 (MAX_KNOWN 54).
- **Tire pressure check** (Garage DB v53, `maintenance_records.tirePressureFront` and `tirePressureRear`; `/info` feature `measuredTirePressure`;
  Vectura Garage discussion #188). The schedule has a monthly "Tire Pressure Check" for every vehicle, as in the app. It never alerts
  until it has been logged once, and it is hidden on a vehicle that has its own tire pressure interval. The service form has optional
  front and rear pressures for it, with the pressures from Part numbers as targets. They show on the Service tab and in the service report PDF
  in your units, and the service CSV has `tire_pressure_front` and `tire_pressure_rear` columns. Phones on an older app keep syncing and never
  remove a reading. Bundles schema 53 (MAX_KNOWN 53).
- **A second fuel tank** (Garage DB v52, `vehicles.hasSecondTank`, `tank1Fuel`, `tank2Fuel` and `fuel_records.tank`; `/info` feature
  `secondFuelTank`; Vectura Garage discussion #185). For a car that runs on two fuels, such as gasoline and LPG, turned on in the app
  or under Edit vehicle. The fuel tab, the vehicle page and the dashboard then show economy per tank instead of one mixed figure, the
  trend chart has a tank choice, and the fuel tab has the cost of both fuels per mile or km. The fill-up form has a tank choice, and the fuel
  log CSV a `tank` column. Nothing records which fuel you were driving on, so a tank's figures look better than they are when you
  use both between fill-ups; the page says so. Vehicles with one tank don't change. Bundles schema 52 (MAX_KNOWN 52).

### Changed

- **Your own specs under Manufacturing**: the app can now add specs to its Manufacturing group (Vectura Garage#198). The Specs tab and the
  specs form show them under "Manufacturing" instead of "Other specs".

### Fixed

- **No date alerts for tasks that were never logged**: with a reminder window as long as a task's interval, a task without any record counted as due
  soon. It now shows "Never logged" and doesn't alert, as in the app.

## [1.7.0] - 2026-12-29

### Added

- **Create the first account without the logs**: set `GARAGE_ADMIN_USER` and `GARAGE_ADMIN_PASSWORD` (at least 12 characters) before the first start, then sign in. The first sign-in shows your recovery codes and Connect your phone, as the setup link does. They only count while the server has no account, so existing installs don't change and editing them later never changes a password. The setup link in the log still works. The setup page now explains both ways, and says why if the username or password couldn't be used.
- **The install forms ask for it**: the TrueNAS, Unraid, ZimaOS/CasaOS and Home Assistant packages have admin username and password fields. On Umbrel, sign in with the username and password Umbrel shows for the app; they are unique to your Umbrel. Home Assistant has the fields right away; the app stores get them when each store takes the updated package.

## [1.6.0] - 2026-12-29

### Added

- **Move or copy a vehicle to another garage** (#93, [design](docs/MULTI-USER-DESIGN.md#43-moving-and-copying-a-vehicle)): the ⋮ menu on a vehicle page has "Move to garage…" and "Copy to garage…", for owners of the garage it is in. You can pick any other garage you own or edit, such as a household. A confirmation page lists what goes along: every record, photo and document. A moved vehicle also leaves the phones that sync the old garage; it shows up on a phone only if that phone syncs the new one. The page warns when the two garages use different currencies (amounts are not converted). A garage that shows an uploaded backup can only be copied from: delete the original in the app to finish a move. LubeLogger links are not copied.
- **Assigned to** (#93): in a household garage, owners and editors can note who drives each vehicle ("Assigned to…" in the ⋮ menu on the vehicle page). Everyone in the household sees the name on the vehicle card and page. It is only a label: it doesn't change who can see or edit a vehicle, and it isn't sent to phones or put in backups. For separate access, use separate households.
- **Battery voltage tables are kept in sync** (Garage DB v51, `vehicles.batteryVoltageTable`; `/info` feature `batteryVoltageTable`;
  Vectura Garage issue #168). The app can estimate the battery % from the voltage for vehicles that only show their voltage, with a
  table you set up per vehicle. The server stores the table, sends it to your other phones and puts it in backups. Editing the
  vehicle or its specs here never changes it, and phones on the older app never remove it. You set it up and use it in the app.
  Bundles schema 51 (MAX_KNOWN 51).

### Changed

- **Vectura Garage Server is in the TrueNAS app catalog** (Community train). The README's TrueNAS steps now install it from
  **Apps › Discover Apps**. Existing custom-app installs keep working (#13).

## [1.5.0] - 2026-12-28

### Added

- **Fuel economy in km/L**: with Metric units, Settings › General › Units has a Fuel economy choice, L/100 km (the default) or km/L. It applies to every economy figure: vehicle cards, the vehicle page, the fuel log and the trend charts, where a higher km/L counts as better. The choice syncs with the Vectura Garage app versions that have the same setting; older apps ignore it and keep syncing everything else.
- **Spec groups from the app:** the Specs tab shows "Your specs" in the groups and subgroups set in Vectura Garage, in the app's order, including groups you made yourself and the new Electrical system group. The edit form lists each group's specs under a `[Group › Subgroup]` line, so the same name in two subgroups (say "Gear 1 speed", locked and unlocked) stays apart, and changing a value keeps its group and subgroup. Groups are made, renamed and deleted in the app (Vectura Garage #168).

## [1.4.2] - 2026-12-26

### Fixed

- The Docker images for 1.4.0 and 1.4.1 were never published, so installing or updating the Home Assistant add-on failed with `ghcr.io/fearmikey/garage-server:1.4.1: not found`. The arm64 half of the release build ran out of time; it now builds in a few minutes.

## [1.4.1] - 2026-12-26

### Added

- **Delete a household** ([design](docs/PEOPLE-DESIGN.md#71-delete-a-household)): an owner can delete a household garage from its garage settings (Danger zone) after typing its name. The confirmation lists everyone who will lose access. Members lose access at once, every phone syncing that garage stops (its app passwords are revoked for all members), and each member sees who deleted it in their activity. The garage goes to the same 7-day trash as a deleted account's garages: a server admin can restore it, with its members and their roles, from Settings › People › Households until then (phones need a new app password); after that it is deleted for good. A private garage can never be deleted this way.

### Fixed

- The only member of a household was stuck with it (the last owner can't leave). Leaving now points to Delete instead.

## [1.4.0] - 2026-12-25

### Added

- **Household garages** ([design](docs/PEOPLE-DESIGN.md)): anyone can make a garage to share with family from **New household garage** (Settings › People › Your garages, or the garage switcher) and becomes its owner. A **garage switcher** in the top bar lists your private garage and your households and opens each one; it works without JavaScript and on phones.
- **Garage settings** (`/g/<garage>/settings`, from the switcher): the household's name, its currency and mileage reimbursement rate, the tabs hidden for new vehicles and its custom tasks. Every member can open it; owners change the garage's settings, editors its custom tasks, viewers only read.
- **Household members** (`/g/<garage>/people`, from the switcher or Settings › People): owners add people who already have an account by their exact username, as owner, editor or viewer (viewer by default). The person sees the invitation under Settings › People (with a mark on the switcher and the Settings menu) and accepts or declines; nothing appears in their garages before that. Owners change roles, remove members, take back invitations and **disconnect a member's phones** without removing them; anyone can **leave**. Removing someone, making them a viewer or disconnecting their phones stops their phones syncing that garage at once (their app passwords for it are deleted); their own garage's phones keep working, and they see who removed them in their activity. A household always keeps an active owner: the last one can't leave, be demoted or be removed. Wrong usernames are limited to 10 an hour per owner, so the form can't be used to list accounts. Every change is in the audit log and in the household's Recent changes.
- **Households for admins**: Settings › People lists every household with its member count and disk use (never what is in it). When a household's last owner is disabled, an admin can make one of its existing members an owner; they can't add anyone else, themselves included.

### Changed

- **Settings that belong to a garage moved to its garage settings page**: currency, mileage reimbursement rate, tabs hidden for new vehicles and custom tasks. Everything that is yours stays under Settings (units, theme, dashboard, reminder windows, which costs count, date and time) and now applies to every garage you open. Settings › Vehicles & reminders is now **Reminders & costs**, with a link to each garage's settings. Nothing changes for phones: a phone still syncs its garage's currency, rate and tabs and its person's own settings.

## [1.3.0] - 2026-12-25

### Added

- **Settings › People: accounts for the people on your server** ([design](docs/PEOPLE-DESIGN.md)). Admins see every account (sign-in methods, two-step, last sign-in, number of garages and disk use, never what is inside them) and can **Create account** (pick the username) or make an **Invite link** (the person picks one): a one-time link, valid 1 to 30 days (7 by default), shown once with a Copy button and a QR code. The person chooses their own password, gets recovery codes and their own private garage. Open invites are listed with Revoke. From each account's ⋮ menu an admin can make a one-time reset link, turn off two-step sign-in (for a lost phone), make or remove an admin, and disable or enable the account: a disabled account can't sign in, is signed out everywhere, its phones stop syncing and its notifications stop, and enabling it brings everything back. The last active admin can't be disabled or demoted, and the admin's own row has none of these actions. Everyone sees the garages they are in and recent activity about their account.
- **Delete an account, with a 7-day trash**: admins delete an account from its ⋮ menu after typing the username, and anyone can delete their own account under Settings › Sign-in & security with their password. The private garage (and any household where the person was the only member) goes to the trash for 7 days, then is purged; it is never given to another account. Their app passwords, sign-in, recovery codes, notifications and personal settings are deleted; records they added in a household stay. An admin can **Restore** the account from Settings › People within the 7 days (it comes back without a password: make a reset link). Deleting is refused for the last active admin and for the last owner of a household that still has other members. When a single sign-on provider creates accounts, **Block this sign-in from making a new account** (on by default) keeps the deleted person's provider account from getting a fresh account.
- **Single sign-on on invite links**: an invite link shows **Continue with <provider>** next to the password form (only the provider buttons with SSO only on). The new account gets the invite's username and household and is linked to that provider account, even when the provider doesn't create accounts by itself. A provider account that already has an account here gets no second one, and the invite stays unused. Providers that create accounts can also **add new accounts to** a household the admin owns, as viewer or editor.
- **Settings › Audit** (admins): who created, disabled or changed accounts, invites, admins, sign-in and app passwords, newest first, filtered by group or username, 50 per page. Entries are kept 90 days; used, expired and revoked invites are deleted after 30.
- `garage-server list-users` and `garage-server make-admin <username>` (break-glass when no working admin is left; it also enables a disabled account).
- **Shop / garage on service records** (Garage DB v50, `maintenance_records.shop`; `/info` feature
  `maintenanceShop`; Vectura Garage discussion #131). The shop or garage that did a job shows on the
  Service tab (and the tab's search finds it), in the service CSV's new `shop` column and on the service
  report PDF. The service form has a Shop / garage box that suggests the shops used before. Phones on the
  older app keep syncing: their edits never remove a shop, and they simply don't show it. Bundles schema
  50 (MAX_KNOWN 50).

## [1.2.0] - 2026-12-25

### Added

- Store packages updated to the current TrueNAS, Unraid, ZimaOS/CasaOS and Umbrel rules, and `packaging/set-store-version.sh` to point them at a release. The TrueNAS app defaults to port 30693, because another catalog app took 30659.
- **Fleet costs report**: a page for every vehicle in the garage, opened from **Fleet costs** on the dashboard. Pick a year or All time to see what each vehicle cost, split into fuel & charging, service & repairs, mods, documents, insurance & registration (also broken down by type), other recurring costs and tolls & parking, with the total, the miles driven and the cost per mile (or km), plus fleet totals. Each column says what it includes. The numbers are the same as each vehicle's Expenses tab for that period. Registration fees, insurance premiums and document costs have no date, so they count only in All time, and a year view shows how much was left out. Download it as a PDF or CSV.
- **Inspection certificates, "Inspection done" and inspection history** ([#53](https://github.com/fearmikey/Vectura-Garage-Server/issues/53)). The Inspection card on a vehicle's Documents tab shows the current certificate (PDF or photo) and a history of earlier inspections with their date, result, odometer, cost and files. Editors get an **Inspection done** button: it records the inspection (date, odometer, cost, result, notes, certificate) and moves the next due date forward from the inspection date by the vehicle's interval (from the gap between the last two inspections, else from the saved dates, else 2 years; pick 1-4 years or type a date), keeping an end-of-month due date at the end of the month. The new dates are shown before saving, also without JavaScript. A failed inspection is recorded without moving the due date. **Add past inspection** adds an older one (or a certificate for the saved inspection) without changing the dates. Each inspection is a service record (category Inspection, task "Vehicle Inspection"), so it is on the Service tab, counts in Expenses, syncs to phones on the current app with its files, and needs no schema change; the record editor keeps its task name so it stays in the history.
- **Download a backup** ([#57](https://github.com/fearmikey/Vectura-Garage-Server/issues/57)): garage owners can download the data the garage shows now from the Backups page as a dated `garage-backup-<date>.zip` (garage.db, appearance.json and images/, the layout the app exports). Restore it in Vectura Garage or upload it again; for a synced garage it includes the edits made in the browser.
- **Erase all data in a garage** ([#57](https://github.com/fearmikey/Vectura-Garage-Server/issues/57)): a Danger zone at the bottom of the Backups page lets the garage owner delete every backup, the backup history, synced records, photos and files, and the activity list, after typing the garage name to confirm. The garage, its members and roles, and its settings stay. Every app password for the garage is revoked (for all members), so phones syncing with it are disconnected and must be paired again with Connect a phone.
- **Single sign-on (OpenID Connect)** for the web pages, off by default: add Authentik, Keycloak, Authelia, Pocket ID or another OIDC provider under Settings › Server › Single sign-on (several allowed), or one with the `GARAGE_OIDC_*` variables. The sign-in page gets "Sign in with ..." buttons. Existing accounts link their provider account under Settings › Sign-in & security (accounts are never matched by email or username); optionally the first sign-in of someone new creates a member account, and members of an admin group become admins. An optional **SSO only** switch hides the password form; `garage-server sso-only off` and reset links are the way back in. Phones keep using app passwords, so Connect a phone, sync and WebDAV work as before. Single sign-on skips this server's two-step sign-in (the provider does MFA). Setup guide: `docs/OIDC.md`.
- `garage-server reset-password <username>` makes a reset link for a given account (without a username it still picks the first account).
- Garage driver's license (#54): save your license once on the dashboard (server only, not synced to
  phones); its expiration shows in Coming up and reminders as "Driver's license (garage)". The Add
  vehicle form has a "Use my driver's license" box that copies it into the new vehicle, and a
  vehicle's Driver's license card has a Clear button. Existing vehicles are not changed.
- **Custom documents with several attachments, a category and a date** (Garage DB v48; `/info` feature
  `customDocumentAttachments`; Vectura Garage issue #126). Your own documents on the Documents tab
  show their category, date and every attached photo and PDF, and the document form has Category,
  Date and an attachments list (add several files, remove one). Documents from backups or phones on an
  older app still show their single photo, and while every phone that syncs is still on the older app
  the form keeps the single photo field. Phones on the old and new app can sync the same garage: no
  field is dropped, attached files are never cleaned up while a document names them, and a document
  saved with a photo on an old phone shows that photo on new phones. Bundles schema 48 (MAX_KNOWN 48).
- **GPS-estimated odometer readings** (Garage DB v49; `/info` feature `fuelOdometerSource`; Vectura
  Garage issue #113). A fill-up the app saved without an odometer, estimated from recorded GPS trips,
  shows as "≈ 10,312 mi" with "GPS estimate" on the fuel tab (also on phones), on the vehicle's
  odometer chip when it is the latest reading, and as "~10,312 mi" in the service report PDF; the fuel
  CSV gets an `odometer_source` column. Typing the real reading in the browser's fill-up form corrects
  it; saving the form without changing the odometer keeps the estimate. Economy figures include
  estimated readings, as in the app. Phones on the older app can keep syncing: they never erase the
  estimate flag. Bundles schema 49 (MAX_KNOWN 49).

### Changed

- The dashboard's **Fleet overview** (vehicles, total spent, what's coming up, last service) now shows by default in the browser. Turn it off under Settings › General › Dashboard. The app's own default is unchanged, and a phone where it was never changed doesn't turn it off.
- **Sign-in usernames ignore case and spaces**: "Mike " or "MIKE" signs in as `mike` (phone keyboards capitalize the first letter), on the sign-in page, account recovery and `reset-password <username>`. The username fields no longer autocapitalize or autocorrect, and a sign-in or setup error keeps what you typed. Two accounts that differ only by case (possible before) keep working with their exact spelling.
- **Cost figures agree and say what they count**: a vehicle card's spent amount, the fleet total and the Expenses tab's All Time total are now the same number (fuel, service, documents, registration, insurance, recurring payments, plus mods/purchase price when those switches are on), labeled "all time". The Overview's cost per mile uses the same basis as Expenses (running costs over the miles your logged odometer readings cover, not the whole odometer). Every tile names its period, the average economy says it covers all fill-ups, and the fuel chart's average says how many readings it covers. The report options page says the report's total care investment is service (and mods).
- **Schedule**: tasks never done show "Never logged" instead of "On track", without a made-up due date.
- **Expenses**: document costs are listed by type or title ("Document: Extended warranty") instead of one "Documents" bucket, and a tiny share shows "<1%" instead of "0%".
- **CSV exports** are spreadsheet-ready: whole-number odometers, money with two decimals, readable category names, and a `currency` column at the end. A record without a cost is an empty cell in the CSV and blank in the PDF report, like the "–" on the pages.
- **First-run setup**: skipping "Connect your phone" no longer leaves an unused app password; it is created when you tap Create QR code. Opening `/setup` without the link's token says to open the setup link from the server log instead of showing a form that can only fail.
- **Recovery codes** show one code per cell with the number set apart; the first set no longer says "Earlier codes no longer work".
- **Time zone**: while none is chosen, Settings › Server preselects your browser's time zone and offers to save it in one click (with JavaScript); the list shows each zone's UTC offset.
- **Read-only explained**: vehicle pages showing an uploaded backup say they are read-only and that editing in the browser needs Vectura Garage Server sync in the app (with a link to Connect a phone); the Sync page no longer suggests edits work without a phone syncing.
- Result messages after saving a card (two-step sign-in, ntfy test, Check now, the erase confirmation) appear inside that card instead of at the top of the page, out of view.
- Uploading a backup says what arrived ("3 vehicles, 64 fill-ups and 12 service records") instead of the app's database version. Downloaded backups are dated (`garage-backup-2026-12-23.zip`); WebDAV keeps `garage-backup.zip`.
- A URL that doesn't exist shows a small "Page not found" page with a link home instead of an empty response. On a phone-width screen the "Get the app" card hides its QR code (the F-Droid button stays). The leftover "Units, currency and colors" pointer card is gone from Backups.

### Fixed

- **Currency symbol after the amount for PLN, CZK, HUF, SEK, NOK and DKK** (Vectura Garage issue #150):
  "138.00 zł" and "6.50 zł/L" instead of "zł138.00", like the app. The PDF reports, whose fonts have
  no zł or Kč, print the code on the same side ("138.00 PLN"). Other currencies and the CSV exports are
  unchanged.
- **Only Business, Medical and Charity trips are deductible**, as in Vectura Garage (app PR #148). Personal,
  Commute and Other trips show no amount on the Trips tab, say "Not deductible" and no longer count toward
  "Not yet reimbursed". Each trip keeps its stored rate, so switching it back to Business restores its amount.
  A category value the app doesn't know counts as Other, like in the app.
- **A service record's mileage of 0 means "not recorded"**, as in Vectura Garage (app PR #147). The schedule
  uses such a record for the date only, so an oil change logged without a mileage no longer shows overdue from
  "last done at 0 mi"; the service list shows no "0 mi", the service report PDF prints "—" and the CSV cell
  stays empty. In the edit form the odometer of a service record may be left blank (stored as 0, like the
  app), shows blank when it was never recorded, and saving it unchanged keeps the record exactly as it was.
  A 0 is never taken as an odometer reading (no "lower than the latest reading" notice for it).
- **Mods tab cards line up.** Cards in a row are now the same height whether a mod has extra photos, a long
  description or a product link. Every card has a cover of the same shape (mods without a photo get a
  placeholder), titles stop after two lines and descriptions after three with a **More** link that shows the
  rest. Extra photos show as one row of small thumbnails, with a **+N** tile that opens the others. The
  Product page link and the edit and delete buttons sit along the bottom of each card. Phones get one card
  per row.

## [1.1.0] - 2026-12-16

### Added

- **Home Assistant add-on** ([#49](https://github.com/fearmikey/Vectura-Garage-Server/issues/49)): add this repository's URL under Settings › Add-ons › Add-on Store › Repositories and install Vectura Garage Server like any add-on (amd64 and aarch64). It runs the same image (`ghcr.io/fearmikey/garage-server`, the add-on version picks the server release), on port 8080 with the server's own login, with Base URL and Secure cookies options, Home Assistant's time zone, and its data in Home Assistant backups (taken with the add-on stopped). Files: `repository.yaml`, `packaging/homeassistant/`; the add-on version must equal the server version (`packaging/homeassistant/set-version.sh`, checked by the new Home Assistant add-on workflow). No Ingress yet.
- **Supplies used on service records** ([#46](https://github.com/fearmikey/Vectura-Garage-Server/issues/46)): the service record form (add and edit) lists the vehicle's supplies with a quantity box each. Saving takes that many out of stock (never below 0; a notice says when there wasn't enough) as a normal supply edit that phones get on their next sync, and adds a "Used: 1x Oil filter kit (PN 123)" line per supply to the record's notes, all in one transaction. Stock isn't restored when the record is edited or deleted, and the picker starts at 0 each time, so nothing is counted twice.
- **Fill-up notes** (Garage DB v46, `fuel_records.notes`; `/info` feature `fuelNotes`; Vectura Garage
  issue #103). Notes written on a fill-up in the app show under its date on the fuel tab (line breaks
  kept, text escaped), and the fuel form has a Notes box. Bundles schema 46 (MAX_KNOWN 46).
- **Mod part numbers** (Garage DB v47, `modification_records.partNumber`; `/info` feature `modPartNumber`;
  issue #45). A mod's part number shows on the Mods tab, leads the description column of the service
  report, is the last column of the mods CSV, and the mod form has a Part number box. Bundles schema 47
  (MAX_KNOWN 47).

### Fixed

- **Fuel grades:** the fuel tab showed the stored name of a preset grade (`PREMIUM`, `MIDGRADE`)
  instead of its label; it now shows Premium, Mid-grade and so on, also for grades imported as text
  in another letter case. The fill-up form offers E85 like the app does.
- **Version shown:** the page footer and the sync API's `serverVersion` said 0.2.0 on the 1.0.0
  image. The version now comes from `version` in `build.gradle.kts`, so it can't fall
  behind a release again; a test keeps it equal to the TrueNAS `app_version` (#43).

## [1.0.0] - 2026-12-13

### Added

- **Scan to connect** (Vectura Garage): a QR code that Vectura Garage scans (Settings › Data, Backup & Sync › Vectura Garage Server sync › Scan to connect) to fill in the server address, username and a new app password in one step. It appears right after first-run setup ("Connect your phone", with "Skip, I'll do this later") and in the new **Settings › Connect a phone** page (**Create QR code**). Each code creates its own app password (revocable under app passwords) and is shown only once (`Cache-Control: no-store`). On the phone itself, "Open in Vectura Garage" does the same. The code uses `GARAGE_BASE_URL`, else the address the page was opened with (reverse-proxy headers count), prints the encoded address and warns when it is `localhost`. Link format: `docs/SYNC-DESIGN.md` section 12.1. The WebDAV address on Backups now also honors `X-Forwarded-Proto`/`-Host` behind a reverse proxy.
- **Dark by default:** the web pages start in dark mode while no theme has been chosen. A theme picked in Settings › Appearance or changed on a phone still syncs and wins; a phone's never-changed "System" theme no longer switches the server to System on its first settings sync.
- **Get the app** (Vectura Garage): until a phone is paired with the garage (no sync device and no used app password), the dashboard shows a "Get the Vectura Garage app" card with a QR code for its F-Droid page (drawn by the server, nothing is fetched) and links to F-Droid and the GitHub APK. Every page's footer links to the Android app, **Report an issue** (GitHub issues) and **Buy me a coffee**.
- **Faster photos.** Pages now ask for photos at the size they show them (`/files/<name>?w=480`):
  the server makes a smaller copy once (160 to 1600 px, never larger than the photo, turned upright
  from the phone's EXIF orientation, without the photo's metadata such as its GPS position) and keeps
  it in `garages/<id>/cache/thumbs/` (256 MB per garage at most, copies of pruned photos are removed
  with the 6-hourly cleanup). Photos get a strong ETag and answer 304 when unchanged; links carry a
  content version so the browser can keep them. Cards, the vehicle header, service, mod and document
  thumbnails and the edit forms use `srcset`/`sizes`, width/height and lazy loading below the fold.
  Opening a photo still shows the original. With 3000-4000 px phone photos the dashboard's images
  went from 1.5 MB to 66 KB.
- The fuel graph on dashboard vehicle cards is redesigned so it answers "how is this vehicle doing
  on fuel?" at a glance: the latest economy in your units with how it compares to the vehicle's
  average ("3% better than average", green or red, lower is better for L/100 km), the last 10
  fill-ups with the average as a dashed line, low/high labels and the latest point marked, a
  "Last 10 fill-ups" caption, and the date and value of each point on hover or long-press (no
  JavaScript). Unusual readings are left out like on the fuel tab. The graph links to the fuel tab;
  electric vehicles show energy use (kWh/100 mi or km) from charging and link to the Charging tab;
  vehicles with fewer than 3 readings get a short line saying what's needed. Screen readers get a
  one-sentence summary (`CardTrend.kt`).
- **Missed fill-ups** (Garage DB v45, `fuel_records.missedFuelUp`; `/info` feature `missedFuelUp`).
  A fill-up marked "missed a fill-up before this one" no longer produces a 50+ mpg spike: its
  segment is left out of the economy values, averages, best/worst, the dashboard card graph and
  the trend charts, and it starts the next segment when it filled the tank. The fuel tab shows a
  "Missed fill-up" badge, and an unusually high value gets a one-tap **Mark as missed fill-up**
  (synced vehicles). The fuel form has the checkbox too. Bundles schema 45 (MAX_KNOWN 45).
- **Service report export options** (parity with the Garage app's seller report): the Service tab
  and the dashboard now open `GET /g/<gid>/vehicles/{id}/report`, the app's "Seller Report
  Generator" without JavaScript: summary preview, the four "Included sections" switches with the
  app's defaults (mods, parts & fluids, safety recalls on; fuel & charging off), and the "Select
  Open / Active Campaigns" checklist with All Serviced / All Open, pre-ticked from the status saved
  in Garage. The PDF lists the ticked campaigns with NHTSA's component and summary, and with none
  open prints the app's "verified via NHTSA" banner when online lookups are on (the Recalls tab's
  cached lookup; nothing is sent when they're off, and the banner then says the status comes from
  Garage instead). The overview card shows the vehicle's cover photo like the app (shrunk to a
  small JPEG). Per-vehicle CSVs (`?vehicle=<id>`) and new charging and mods CSVs. Old
  `report.pdf?fuel=1` links keep working.
- NAS app store packages beyond TrueNAS, with the submission steps in `packaging/STORES.md`: an Unraid
  Community Applications template (`packaging/unraid/garage-server.xml`, runs as `99:100` with a
  read-only root filesystem, Base URL required) with its `ca_profile.xml` and a drafted support thread;
  a ZimaOS/CasaOS App Store app (`packaging/casaos/GarageServer/`, a one-shot init container gives
  `/data` to the ZimaOS user; passes the store's `validate_compose.py`); and an Umbrel community app
  store (`packaging/umbrel/`, behind the Umbrel login except the phone's WebDAV and sync paths). The
  README has an Install section with every platform.
- TrueNAS catalog prep (issue #13): the draft catalog app in `packaging/truenas/garage-server/` now
  follows the current truenas/apps guidelines (library 2.3.23, default port 30659, host network
  declared as a risk, generated `item.yaml`/README warnings, data storage description) and renders
  with their `ci.py` for both test files. `packaging/truenas/assets/` has the catalog icon (SVG and
  256 px PNG, the app's launcher icon) and three 1280 px screenshots with demo data, and
  `packaging/truenas/SUBMISSION.md` drafts the claim issue and the catalog PR. The README lists
  `GARAGE_DATA_DIR` and which env var names and paths are frozen.
- **Online lookups (NHTSA)**, off by default (Settings › Server). When on, the Recalls tab lists
  NHTSA's recall campaigns for the vehicle's year, make and model like the Garage app (campaign,
  component, summary, consequence, remedy, report date, park-it warnings), merged with the status
  saved in Garage; the status (Open, Serviced / Completed, Does Not Affect Vehicle) is set with the
  sync edit form, so it reaches phones, and "Check VIN on NHTSA.gov" links the saved VIN. The
  vehicle form gets a **Decode VIN** button (no JavaScript) that fills in year, make, model, trim,
  type, drivetrain and specs the way the app maps NHTSA's vPIC fields, for you to check before
  saving. Only the year/make/model or the VIN is sent; answers are cached for 24 hours, and the
  pages still work when NHTSA can't be reached. Recall status labels now use the app's wording.
- Garage's built-in maintenance schedule. The app's schedule engine (rules, custom-rule override,
  ignored tasks, deferred records, motorcycle/4WD/EV matching) is ported to the server
  (`MaintenanceSchedule.kt`, with the app's engine tests) and fed from the snapshot like the app's
  Schedule screen (`ScheduleData.kt`). The Schedule tab now lists every task with its interval,
  last done, next due and status (due soon / overdue with the Settings › Reminders windows), then
  the custom intervals and the deferred and ignored tasks; it is shown for every vehicle. The
  dashboard's "Coming up" list, the vehicle card badge and the vehicle page's attention chips
  include overdue and due-soon service, and due-service notifications include built-in tasks
  (still once per status).
- Expenses time filter and cost per distance: the Expenses tab has the app's Cost of Ownership
  periods (All Time, This Year, Last Year, 12 Months, 6 Months) as `?range=` links. Every dated cost
  is filtered, recurring cost payments by their own date, and the purchase price counts only when
  "Include purchase price" is on and its date is in the period (an undated one: All Time only, as in
  the app). A **Cost per mile/km** tile divides the running costs by the distance the odometer moved
  in the period (service, fuel and charging readings), in the server's units.
- Parts estimator: with nothing saved in the parts cheat sheet, the Parts tab shows the app's
  estimated parts and fluids (port of `PartsEstimator`: oil, filters, plugs, tires, wipers by make,
  model, year and engine; motorcycles and EVs too) with the app's owner's manual notice. The Parts
  tab is now always listed unless hidden in Garage.
- PDF service report: `GET /vehicles/{id}/report.pdf` (signed in) downloads the app's "Vehicle
  Service & History Book" (cover, vehicle overview, care investment summary, recalls marked open,
  parts & fluids, mods, service history; `?fuel=1` adds the fuel & charging log). Links on the
  Service tab and next to the dashboard's CSV exports. Written by a small built-in PDF 1.4 writer
  (Helvetica, WinAnsi), no new dependencies.
- Recurring costs from the Garage app (issue #79): Garage DB v43's `recurring_costs` table syncs
  (feature `recurringCosts` in `/api/sync/v1/info`). The Documents tab lists them (amount, interval,
  per year, paid so far) with add/edit/delete forms, and every payment made so far counts in the
  Expenses tab (by payment date, so it lands in the By year table) and in the dashboard totals,
  following the app's schedule (counted from the first payment: Jan 31 -> Feb 28/29, Mar 31...). The
  first-sync merge matches them by name, category, first payment day and amount. Schemas 43 and 44
  are bundled (`SchemaSupport.MAX_KNOWN` = 44; 44 is data only).
- Account recovery and two-step sign-in. Setup now shows 10 one-time **recovery codes** (download
  as .txt); Settings › Recovery codes shows how many are left and creates new ones. **Forgot
  password?** on the sign-in page sets a new password with a recovery code. The new
  `garage-server reset-password` command (e.g. `docker exec garage-server /app/bin/garage-server
  reset-password`) prints a one-time reset link valid for 30 minutes. Optional **two-step sign-in**
  with an authenticator app (TOTP, QR code in Settings); a recovery code works instead of the
  authenticator code. Password resets and recoveries sign out every session. App passwords
  (WebDAV, sync) are not affected.
- TrueNAS packaging (issue #13): a Docker `HEALTHCHECK` on `/healthz`, an "Installing on TrueNAS"
  README section (custom app until the catalog app exists), and a draft TrueNAS community catalog
  app in `packaging/truenas/garage-server/`. A new CI workflow runs the image as `568:568` with a
  read-only root filesystem and test-deploys the draft app with the truenas/apps CI script.
- **Notifications** (Settings › Notifications, all off by default): a message when a custom service
  interval is due soon or overdue or a document is expiring or expired, matching the dashboard and
  the Settings › Reminders windows. Checked at startup, after each new backup or sync and every 6
  hours (adjustable); one message per check with only what is new (once per item and status).
  Channels: browser Web Push (VAPID + RFC 8291 encryption on JDK crypto, service worker `/sw.js`,
  subscribe per browser, clicks open the vehicle), ntfy, Gotify, a signed JSON webhook and SMTP
  email (new reusable `Mailer`: STARTTLS/TLS, AUTH PLAIN/LOGIN). Each has Save & send test and its
  last result; saved secrets are never shown again. A web app manifest makes the site installable
  (iOS delivers Web Push only to Home Screen apps). The no-outbound-connections rule now allows
  exactly these admin-configured targets.
- Custom tasks from the Garage app (issue #75): Garage DB v42's `custom_tasks` table syncs (feature
  `customTasks` in `/api/sync/v1/info`). Settings has a **Custom tasks** card to add, rename and
  delete them, and the service record form suggests them for its Task field. Schemas 41 and 42 are
  bundled (`SchemaSupport.MAX_KNOWN` = 42).
- Fuel trend chart redesigned after the Garage app's: points evenly spaced by fill-up instead of
  by date (months of fill-ups no longer bunch up), a smooth accent line with a soft gradient, the
  3-fill average in tertiary, a dashed average, hollow error-colored unusual readings, a headline
  with the latest value and its change, Economy / Cost per distance / Price per volume, and range
  chips Last 10 / 6 mo / 1 yr / All (`?metric=` and `?range=` links, so they work without
  JavaScript). Hovering, tapping or dragging over the chart, or the arrow keys, show a tooltip card
  with the date, value, distance and cost and a crosshair.
- A **Settings** page (`/settings`, new navigation entry) organized like the Garage app's settings:
  units (imperial, metric or the app's UK mixed: miles, liters, UK mpg) and currency (the app's currency list instead of a free-text symbol), appearance (theme
  system/light/dark, accent override), dashboard (fleet overview, fuel trend line on vehicle cards,
  default vehicle listed first), vehicles (tabs hidden by default for new vehicles), reminders
  (service due-soon distance and days, document expiring-soon window), costs (include mods, include
  purchase price, mileage reimbursement rate for new trips) and server & account (time zone, date
  format, change the sign-in password, app passwords). Defaults are the app's.
- Settings sync with the app: `GET`/`PUT /api/sync/v1/settings` (feature `settings`), per-key last
  writer wins with server-time `updatedAt`; unknown keys are ignored and invalid values rejected.
  Settings that sync are marked "Synced with the Garage app".
- Due-soon and expiring-soon now follow the reminder windows like the app: the schedule shows
  "Due soon", and user-named documents and the driver's license count as expiring dates.
- The web pages follow the Garage app's accent color: its palette, or the phone's wallpaper
  colors (Material You). Newer apps send their colors through sync (`PUT /api/sync/v1/appearance`,
  feature `appearance`) and as `appearance.json` in backups; `/theme.css` (generated, cached by
  content hash, CSP `style-src 'self'`) overrides the Material tokens. "Backups & settings ›
  Display › Accent color" picks one of the app's six palettes instead. Garage Blue until the app
  sends its colors.
- A bit of color: tonal primary/secondary/tertiary containers on stat tiles and section icons, an
  accent-tinted top bar and dashboard header, chart dots and cost meters in tertiary, and each
  vehicle's own color (set in the app) on its card and page header. Buttons stay calm.
- Two-way sync with the Garage app (`/api/sync/v1`, app-password auth): a writable sync store
  (`/data/sync.db`) beside the read-only backups, last-edit-wins per record with a conflict log
  you can restore from, photos and attachments by SHA-256, and a **Sync** page with devices and
  conflicts. The dashboard is built from the synced data once a phone syncs.
- Server-side mass-delete guard: a push that would delete at least 20 records and more than half
  of them (added up per device over 15 minutes) is refused with 409 unless the app sends
  `confirmDeletes`; the Sync page shows the refused attempt.
- Merge help for a phone's first sync: `POST /api/sync/v1/match` tells the app which of its
  records already exist on the server, and the Sync page lists possible duplicates with
  "Keep one, remove N" (duplicate vehicles hand their records to the one kept).
- Sync retention: conflict log entries older than 7 days, and synced photos/documents that no
  record has used for 7 days, are deleted at startup and every 6 hours; the Sync page says so and
  shows how many unused files are waiting. `GET /api/sync/v1/info` reports `retentionDays`.
- Browser editing of vehicles, service records and fill-ups (`/sync/edit`); edits reach phones on
  their next sync.
- Browser editing of everything the app syncs, from the vehicle tabs: charging, schedule
  intervals and skipped items, specs (including your own specs), part numbers, torque specs,
  supplies, mods with photos, registration/insurance/inspection/emissions/purchase/license with
  scans, documents with scans, recall status, notes and trips, plus photo and receipt uploads for
  vehicles and service records. Add buttons on each tab and an "Add" bar on the overview; deletes
  ask for confirmation first. Vehicle ids stay stable across edits.
- Proof of concept: read-only web dashboard for Garage backups (vehicles, service history with
  attachments, fuel log with economy chart, charging log, expiration dates, CSV export).
- Backups in by built-in WebDAV target (app passwords), watched folder and manual upload;
  validation, snapshot history with rollback.
- First-start setup link, Argon2id passwords, signed session cookies, CSRF protection, login
  rate limiting, strict security headers, no outbound connections.
- Docker image (non-root, read-only root filesystem) and sample docker-compose.yml.
- Branded, colorful UI matching the Garage app (logo, indigo/cyan/violet theme, light and
  dark mode, mobile layout): dashboard with totals and upcoming dates, vehicle pages with
  tabs, service search and category filters, year grouping, color-coded dates, onboarding steps.
- Show/hide (eye) button on the sign-in and setup password fields.
- All of the app's vehicle tabs: schedule, expenses, specs, parts, mods, documents, recalls,
  notes and trips; tabs hidden in the app stay hidden.
- Readable fuel economy chart: gridlines and dates, trend line, hover details, unusual
  fill-ups marked and left out of best/average/worst.
- Upload progress bar for manual backups (bytes sent, then "checking and importing"); the form still works without JavaScript.
- Backup status card on Backups & settings (when the last backup arrived, how, database version,
  size, backups kept) and a "Last backup 3 hours ago" chip on the dashboard; the card is the place
  for sync details later.

### Changed

- **New icon:** the web pages, browser tab, Home Screen/installed app and the NAS app store listings (TrueNAS, Unraid, CasaOS, Umbrel) use the Vectura Garage app's new icon, a gauge with a wrench for a needle. Installed web apps get a 512 px and a maskable icon, and notifications a monochrome badge.
- **Repository links:** links to the project now point to the renamed repositories fearmikey/Vectura-Garage and fearmikey/Vectura-Garage-Server (app download, Report an issue, store listings, README, image source label). The old addresses still redirect.
- **Conflict log kept for 30 days** (was 7): the losing version of a concurrent edit stays restorable on the Sync page for 30 days, and the photos and documents it names are kept as long. Files no record or conflict entry uses are still deleted after 7 days. `/api/sync/v1/info` adds `conflictRetentionDays: 30`.
- **New Name: Vectura Garage Server.** Page titles, the header, the sign-in and setup pages, the
  installed web app (short name "Vectura"), notifications and emails, the PDF report, the TrueNAS
  catalog text, the README and docs now say Vectura Garage Server, and the app is called Vectura
  Garage. The default accent is now labeled "Vectura Blue". Nothing to do when upgrading:
  `GARAGE_*` settings, the Docker image, the data folder, API paths and headers stay the same.
  Authenticator apps keep showing the old name for codes set up before the update.
- **Garages foundation (multi-user step 1).** The data now lives in garages: `/data/garages/1/`
  holds what was in `/data` (`sync.db`, `snapshots/`, `blobs/`, `latest-backup.zip`) plus a
  `state.db` with the garage's settings and backup history; `server.db` keeps the account, app
  passwords and server settings. The first start of this version **upgrades an existing install
  once**: it makes a full backup in `/data/backup-before-accounts/` (hard links, so it takes almost
  no space; `MANIFEST.txt` lists every file with its SHA-256, `README.txt` says how to restore),
  then moves the files by renaming them, checks row counts and file hashes and only then removes the
  old tables. A crash in between resumes where it stopped. Nothing else changes for you: one account,
  one garage, same sign-in, same recovery codes and two-step sign-in, same notification channels,
  and the phone keeps its URL, username and app password for WebDAV and sync.
- Pages moved under `/g/1/…` (`/g/1/vehicles/3`, `/g/1/status`, `/g/1/sync`); the old URLs
  (bookmarks, links in notifications sent before) redirect there. Notification links point at the
  new URLs.
- **Going back to the previous version:** stop the server and run
  `garage-server accounts-rollback` first (it turns garage 1 back into the old layout from the
  current data, so nothing synced since the upgrade is lost), then start the older image. Starting
  an older image on upgraded data without it shows an empty server, and a phone syncing with it
  would start over.
- **Settings is split into pages** so it is no longer one long scroll. `/settings` lists the
  categories with a one-line summary of their current values (e.g. "Miles · USD · Dark",
  "Two-step on · 8 recovery codes left"): General (units, currency, appearance, dashboard),
  Vehicles & reminders (tab defaults, reminder windows, custom tasks, costs), Notifications,
  Sign-in & security (password, two-step sign-in, recovery codes) and Server (time zone, date
  format, links to app passwords and backups). Each page has a "Settings ›" breadcrumb, and wide
  screens show all pages in a side list. Saving a card returns to its page. Links to the old
  anchors (`/settings#reminders`) now point to the new pages, and app.js forwards old bookmarks.
- "Backups & settings" is now "Backups"; its Display card moved to Settings. The old `units` and
  `currency` settings are migrated (`$` → USD, `€` → EUR, `£` → GBP, ...; unknown → USD).
- Following the app's defaults, the dashboard's totals row (fleet overview) is off until turned on,
  and mods and the purchase price are only counted in costs when their options are on.
- The Sync pages (status, devices, conflict log, browser editing) use the main Material You page
  shell: the same top bar and phone navigation bar (now Vehicles · Sync · Backups), status card,
  tonal/outlined buttons, two-column forms that stack on phones, and readable conflict diffs.
- UI restyled to match the app's Material You look: Material 3 color tokens from the app's
  Garage Blue palette (light and dark), tonal surface containers, one primary accent, and a
  filled / tonal / outlined / text button hierarchy with hover and focus state layers. The
  gradients and multi-color tiles, tags and cost bars are gone; status colors (expired, due
  soon, ok) remain.
- Navigation: a bottom navigation bar with labels on phones, `aria-current` on the active page
  and tab, vehicle tabs in one scrollable row with an underline indicator.
- Vehicle page: dates that need attention appear under the vehicle name; the overview shows dates
  before the fuel chart; empty tiles (such as fuel with no fill-ups) are left out.
- Fuel economy chart: a narrow drawing is used in half-width cards and on phones (CSS container
  query), so axis labels stay readable; its accessible name summarizes the data.
- Empty states with an icon and a hint; visible keyboard focus rings and a skip link; phone tables
  hide secondary columns explicitly instead of always hiding the second column.

### Fixed

- **Vectura Garage 1.6.1 fixes on the web:**
  - Switching Settings › Units between miles and kilometers now converts the mileage reimbursement
    rate in the same save (0.725 per mile becomes 0.4505 per km, 4 decimals, and back), so phones no
    longer get "0.725/km". UK and imperial (both miles) and currency changes keep the rate; a phone's
    own units + rate change syncs as it is.
  - Fuel economy skips a huge odometer jump between two full tanks (over 1,000 mi and over 3x the
    vehicle's typical tank, or 2,500 mi with nothing to compare) like a missed fill-up: old imported
    fill-ups next to new ones no longer show one 40,000-mile "tank" on the fuel tab, chart or card.
  - Changing or clearing a vehicle's VIN in the browser drops the specs decoded from the old VIN
    (Your specs and the fuel type stay); Decode VIN for the new VIN replaces them, and a decode with
    no trim or drivetrain clears the old vehicle's instead of keeping it.
  - "Expires in N days" counts calendar days in the server's time zone (it could say a day less in
    the evening), on vehicle pages, Coming up and in notifications.
  - The dashboard card of an electric vehicle without charging sessions says "No charging sessions
    yet" instead of asking for fill-ups.
  - Displacement shows one decimal ("3.0 L" instead of "2.998832712"; cc for motorcycles) on the
    Specs tab, the Decode VIN preview and the service report.
  - Saving a VIN that isn't 17 characters or that another vehicle already has, or an odometer reading
    lower than the vehicle's latest one, now shows a notice after saving (saving still works, as in
    the app).
- **"Get the app" card can be closed:** a **Not now** button hides it for you (saved per person). The footer still links to the Android app.
- **Blank settings count as unset:** an empty or whitespace-only `GARAGE_*` environment variable now falls back to its default instead of being used as-is. NAS app templates (Unraid, CasaOS) pass every variable, often empty; an empty `GARAGE_BASE_URL` used to give a setup link with no address.
- **Sync data integrity** (audit of every way data could be lost between the app and the server):
  - A phone pulling in pages could get records before their vehicle (a vehicle edited after its
    records sorts after them), skip them and never ask again: a new phone could miss fill-ups,
    services and the rest. `/changes` now sends each page's vehicles along when they only come in
    a later page.
  - Saving a browser edit form without touching a field changed it anyway: numbers rounded to the
    shown decimals or through a km/L round trip, text longer than 500 characters cut, leading and
    trailing spaces dropped, 0/1 checkboxes turned into true/false, "Your specs" entries with a
    colon in the label split wrong, the price per gallon, trip distance and note date recomputed.
    Fields posted as shown now keep the stored value exactly; computed columns and cross-field
    checks only run when their inputs change.
  - Retention could delete a photo the conflict log's overwritten version still used, so
    "Restore" brought the record back without it. Files of a restorable version now count as used.
  - Deleting a vehicle in the browser left a record a phone had stamped slightly in the future
    (clock skew) alive as an invisible orphan; each record's delete is now stamped after its edit.
  - "Keep one, remove N" deleted the copies for good. Every removed copy (and a copy's specs,
    part numbers or registration the kept vehicle already had) is now in the conflict log, so
    "Restore" brings it back for 7 days.
  - A skipped schedule item (or recall status) whose name has a space, such as "Oil change",
    couldn't be edited or deleted in the browser (404): its key was put in the link with "+" for
    the space. Record keys in edit links are now encoded as path segments.
  - New `SyncRoundTripTest`: one record per table of the newest bundled schema with every column
    filled (files and future fields included) goes through push, the snapshot, every edit form
    saved unchanged, a paged pull and retention 8 days later, and must come back byte for byte.
- Fuel chart dots showed a question-mark cursor and only a late native tooltip (or none); the
  chart now shows its own tooltip card right away.
- On phones, the hidden "Actions" heading of the edit buttons in the fuel and charging tables
  widened the whole page past the screen; the table now scrolls on its own.
