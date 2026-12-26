# Vectura Garage Server: Settings › People (design)

Status: **approved by the owner** (Dec 25, 2026: every recommended answer in section 15 accepted). Being
built in the order of section 14: PR 1 (accounts) is `People.kt` / `PeoplePages.kt`, PR 2 (delete and trash) adds
`Trash.kt`, PR 3 (SSO on invites and placement) extends `OidcRoutes.kt`, PR 4 (households and members) is
`Households.kt` (create, switcher, garage settings, settings scope split) and `Members.kt` (`/g/{gid}/people`,
invitations, the orphaned-household rescue). Deleting a household (section 7.1, approved in chat on Dec 26, 2026) reuses `Trash.kt`.
Building it was approved in chat as feature 2 of the persona-testing batch, design first; PR 4 was approved in
chat on Dec 25, 2026.

Where PR 4 settled something this page left open: owner actions on pages every member can open (garage
settings and members) answer **403** to viewers and editors (section 12's table), not the 404 of
MULTI-USER section 9.2, which applies to owner-only pages members never see.

This page is the user-facing half of [MULTI-USER-DESIGN.md](MULTI-USER-DESIGN.md) (approved Dec 9,
2026). Everything decided there still holds: roles **owner / editor / viewer** (section 4.1), a
private garage per account that is never shared (decision 1), household garages with members
(decisions 3-4), invite links instead of admin-set passwords (section 5.1), disable and delete with a
7-day trash (section 5.2, decision 7), the admin can't open garages they aren't in (section 5.3,
decision 6), app passwords bound to one user and one garage (section 8, decision 8). This document
fills in what that design left open for the page itself: who sees which part, the exact flows, the
single sign-on interplay that came later with [OIDC.md](OIDC.md), phones of removed members, the
protections and the tests. Where it adds a rule, the rule says why.

## 1. What exists today

Read from the code on `main` (Dec 24, 2026):

| Piece | State |
|---|---|
| `server.db` tables (`InstanceStore.kt`, `InstanceSchema.ensure`) | `users` (with `is_admin`, `status`, `display_name`, `created`, `last_login`, `sessions_valid_after`), `garages`, `memberships` (with `status`, `notify`, `invited_by`), `app_passwords` (bound to `user_id` + `garage_id`), `invites` (all columns of section 6.2, **never written yet**), `user_identities` (SSO), `audit` |
| Garage access (`GarageAccess.kt`) | `call.auth()`, `call.admin()` (404 for non-admins), `call.garage(role)` (404 without an active membership), `RouteClass` on every route (`RouteClassTest`) |
| Creating accounts | Only `/setup` (first account, admin) and SSO first sign-in when the provider has **Create accounts for new users** on (`OidcRoutes.kt`: `createSsoAccount`, member account with its own private garage, no password) |
| Account changes | Own password, two-step, recovery codes, SSO link/unlink (Settings › Sign-in & security). `garage-server reset-password <username>` from the shell. Nothing for an admin in the browser |
| Garages | Private garages only. No household creation, no member list, no switcher |
| App passwords | `SyncAuth` re-checks user active + membership ≥ editor + garage active on **every** request; `checkAppPassword` refuses disabled users |
| Audit | Written (`account_created`, `admin_granted`, `app_password_created`, `password_reset`, `sso_*`, `garage_data_erased` …), no page shows it, no pruning |
| Protections | `activeAdminCount()`; the SSO admin group never removes the last active admin |

So the People page is mostly **pages and flows on tables that already exist**. Households are the
one real prerequisite for the "members" half (section 13).

## 2. Who manages people

Two separate powers, on purpose. Mixing them would let the admin reach data through membership.

| Action | Server admin | Garage owner | Editor / viewer |
|---|---|---|---|
| See the account list (username, display name, admin, status, created, last sign-in, sign-in methods, garages count, disk use) | yes | no | no |
| Create an account / make an invite link for a new person | yes | no (decision 18.4; open question 1) | no |
| Disable / enable an account, make a reset link, turn off someone's two-step | yes (not on themselves, section 9) | no | no |
| Delete an account | yes (typed confirmation) | no | own account only, from Sign-in & security |
| Grant / remove server admin | yes (last-admin rule) | no | no |
| Add an existing account to a household, with a role | only to households **they own** | yes, their household | no |
| Change a member's role, remove a member, disconnect a member's phones for that garage | only in households they own | yes | no |
| Leave a household | yes, unless last owner | yes, unless last owner | yes |
| See a household's members | only as a member | yes | yes (read-only) |
| Rescue a household with no active owner | promote an **existing** member to owner (section 9.3) | n/a | n/a |

Why the admin can't add people (or themself) to a household they don't own: adding yourself is
reading the data, which section 5.3 rules out. The admin's power is over **accounts**, the owner's
over **a garage**. On a family server the admin will usually also be a household owner, and then
both halves show for them.

## 3. Where it lives

- **Settings › People** (`/settings/people`, route class `user`): a new row in `SettingsMenu.PAGES`
  between "Sign-in & security" and "Connect a phone", icon `users`. Everyone sees the row; the page
  shows only the parts the person may use:
  1. **Accounts** card (admins): the account list, **Create account**, **Invite link**, open invites.
  2. **Your garages** card (everyone): each garage with my role and member count; for households
     a **Members** link. "New household garage" button (decision 18.3: any account).
  3. **Invitations for you** (everyone, when there are any): Accept / Decline.
  4. **Recent activity** (admins: last 20 audit entries with a link to the full list; others: the
     membership entries of their garages).
- **Garage members** (`/g/{gid}/people`): the member list of one household. GET is
  `garage:viewer` (members see who else is in), every POST is `garage:owner`. Being under
  `/g/{gid}/` means the membership check comes from `call.garage(role)` as for every garage page; no
  form ever carries a garage id (MULTI-USER section 6.4).
- **Admin pages** under `/settings/people/accounts/{uid}/…` and `/settings/people/invites/…`,
  route class `admin` (`call.admin()`, 404 for everyone else).
- **Audit** (`/settings/audit`, `admin`): filterable list, 90 days (MULTI-USER section 14.4).
- **Public:** `/invite` (route class `secret-link`).

## 4. Creating accounts

The admin never types or sees someone else's password, and there are no default passwords (AGENTS.md
"Never add default credentials"). Both ways below are one code path: an **invite** row. A `users` row
exists only after the person has picked a password or signed in with SSO, so there are no half-made
accounts with no way in.

| | **Create account** (admin) | **Invite link** (admin) |
|---|---|---|
| Admin fills in | username (reserved, must be free and valid), optional display name, admin yes/no, optional household + role, note | optional note, admin yes/no, optional household + role |
| Invitee picks | password (or SSO, section 6) | username + password (or SSO) |
| Expiry | 7 days default, 1 to 30 (MULTI-USER section 5.1) | same |
| Use | single use | single use |
| Typical case | "Make an account for Dana" | "Send this to my brother; he picks his name" |

Link handling:

- Token: `Passwords.token(24)` (192 bits), URL `<base>/invite?token=…`, built with
  `ConnectLink.baseUrl` like the reset and phone-connect links. Only its SHA-256 goes into
  `invites.token_hash` (high-entropy token, so a plain hash is enough, as for the reset token);
  lookup is by hash, so there is no string comparison to time.
- Shown **once**, on the page right after creating it: the link, a Copy button (`app.js`, works
  without it as selectable text) and a QR code (`QrCode.kt`). Leaving the page loses it; the list
  then shows only "Invite for dana, expires Jan 2" with **Revoke**. A lost link means revoke and make
  a new one.
- Optional **Email it** when the server has SMTP set up (`Mailer.kt`): sends the link to an address
  the admin types, not stored (open question 3).
- `/invite?token=…` (GET) checks the token and shows the form; POST carries the token in a hidden
  field. Used, expired, revoked and unknown tokens all show "This invite link is no longer valid"
  (no detail). The pages send `Referrer-Policy: no-referrer` and `Cache-Control: no-store`, and
  `/invite` is filtered out of `CallLogging` like `/login/oidc/` already is, so the token doesn't
  leak into other sites or logs.
- Redeeming: username rules and password rules from `/setup` (`[A-Za-z0-9._-]{3,32}`, unique
  case-insensitively, 12+ characters), then the same transaction as `createAccount` (user, private
  garage, owner membership) plus `used_by`/`used_at` on the invite and, when the invite named a
  household, an **active** membership with that role (the household owner chose it, so no second
  accept). Then the person signs in and is shown their recovery codes, as after setup.
- Two people opening the same link: the second POST finds `used_at` set inside the transaction and
  gets the "no longer valid" page.
- Open invites per admin are capped at 20, so a script can't fill the table.
- An invite with "admin" set shows a red "This link creates a server admin" line on the admin's page.

Self-registration (`/signup`, decision 18.5) is not part of this page; it stays off and can come
later on the same invite code path.

## 5. Households: adding, changing, removing members

Needs household garages (MULTI-USER build plan PR 4). On `/g/{gid}/people`:

### 5.1 Add an existing account

- Owner types an **exact username** and picks a role (default **viewer**). No list of all accounts
  is shown to owners, so members can't browse who is on the server (MULTI-USER section 14.5).
- That writes a membership with `status = 'invited'`, `invited_by` = the owner. The person sees it
  under **Invitations for you** (and a badge on the Settings row) and accepts or declines. Nothing
  shows in their garages before they accept (decision 18.4).
- Unknown username: "No account with that username." Wrong guesses are rate-limited per owner
  (10 misses an hour), which stops enumeration but still tells a typo apart (open question 4).
- Already a member or already invited: says so, changes nothing.
- An owner can revoke a pending invitation; declining or revoking deletes the row.

### 5.2 Change role

- Select per member (owner / editor / viewer) with a Save button per row; works without JS.
- Demoting to **viewer** also revokes that person's app passwords bound to this garage, because
  viewers can't sync (`SyncAuth` already refuses them, but a row that silently stops working is
  confusing). The confirmation says "2 phones of Dana will be disconnected from this garage".
- The last active owner can't be demoted (section 9).

### 5.3 Remove a member / leave

- Remove (owner) and Leave (anyone) delete the membership row and, in the same transaction:
  - that person's app passwords bound to this garage (`DELETE FROM app_passwords WHERE user_id=? AND garage_id=?`), then `SyncAuth.clear()`;
  - their `notified_alerts` rows for the garage.
- Their browser sessions stay (they still have their private garage); the next request to
  `/g/{gid}/…` is 404 because `call.garage()` reads the membership on every request.
- Records they wrote stay: they are household data. The Sync page keeps their device rows for
  history, labeled with the device name.
- Phase 2 phones (MULTI-USER section 15.4) drop that garage's vehicles locally on the next sync;
  today's phones can only be bound to one garage, so their sync just stops with "wrong password".
- A member removed with phones still connected gets a line under Invitations/activity: "You were
  removed from Smith household by alex; 1 phone was disconnected."

### 5.4 Phones of a member

The member row shows "2 phones, last sync Dec 22" (count of that member's app passwords for this
garage and the newest `last_used`). The owner can **Disconnect phones** for a member without removing
them (lost phone, member asked). Each person still manages their own app passwords on the Backups
page; the owner never sees the labels' secrets, only label and dates.

## 6. Single sign-on

Builds on OIDC.md: identities are (issuer, subject), never matched by email or username.

### 6.1 Accepting an invite with SSO

- `/invite` shows "Continue with <provider>" for every enabled provider, next to (or, with **SSO
  only** on, instead of) the password form.
- The button starts the normal flow (`SsoService.start`) with the invite id in the pending sign-in
  (`SsoPending` gains `inviteId`, in memory, 10 minutes). The invite is **checked again and consumed
  only in the callback**, after the ID token is verified.
- Callback with an invite:
  - identity not linked yet → new account: reserved username from the invite, else
    `Oidc.usernameFor(...)`; no password; identity linked; household membership applied. This works
    even when the provider's **Create accounts for new users** is off: the invite is the admin's
    permission for this one person.
  - identity already linked to an account → no second account. "This <provider> account already
    has an account here (dana). Sign in with it; ask the household owner to add you." The invite
    stays unused.
- The admin group rule (OIDC.md) still runs on that first sign-in.

### 6.2 Where auto-created accounts land

Today an auto-created account gets only its private garage. New per-provider settings (stored in
the provider JSON next to `auto_create`, so no schema change):

- **Also add new accounts to** a household, chosen from the households **the configuring admin
  owns** (same rule as section 2), and **with role**: viewer (default) or editor. Never owner.
- The membership is active at once (the owner set it up) and audit-logged as
  `member_added` with detail `single sign-on (<provider>)`.
- The private garage is still created: every account has one (decision 18.1).
- If that household is deleted or the admin stops owning it, the setting is ignored with a warning
  on the provider card.

### 6.3 Deleted accounts and auto-create

Deleting an account deletes its identities, so with auto-create on the same person could sign in
again and get a fresh account. The delete page therefore has **Block this sign-in from making a new
account** (checked by default when any provider auto-creates). It keeps the identity's (issuer,
subject) in a new `blocked_identities` table; the callback refuses those with the usual failure page
(open question 7). Disabling is the normal way to keep someone out; delete is for good.

## 7. Disable, enable, delete

As MULTI-USER section 5.2, made concrete:

| | Disable | Delete |
|---|---|---|
| Who | admin (not their own account; not the last active admin) | admin (typed username), or the person on Sign-in & security (password or a fresh SSO sign-in) |
| Sign-in (password, SSO, recovery, reset link) | refused, same message as a wrong password (already true: `resolve` and SSO check `active`) | account gone |
| Browser sessions | signed out (`sessions_valid_after = now`), so re-enabling doesn't revive old cookies | gone |
| App passwords / phones | refused (`checkAppPassword` checks active); kept, so re-enable reconnects the phones | deleted |
| Notifications | stop | targets and subscriptions deleted |
| Private garage | kept as is | moved to `/data/trash/garage-<id>-<ms>/`, purged after 7 days; admin can **Restore account** within that time |
| Households | memberships kept; other members keep working | memberships removed; **blocked** while the person is the last owner of a household with other members ("Make someone else an owner of Smith household first") |
| Households where they are the only member | kept | go to the trash with the private garage |
| Records they wrote in households | stay | stay, shown as written by "deleted user" where a name is shown |
| SSO identities | kept | deleted (or blocked, section 6.3) |
| Audit | entries kept | entries kept, username frozen as text in `actor_name` |
| Reversible | yes, Enable | within 7 days, Restore |

**Data ownership.** A private garage belongs to its person: nobody else gets it, not even on
delete. To keep a car, the person moves it into a household before leaving (MULTI-USER section 4.3,
build plan PR 5), or downloads their backup (Backups › Download, issue #57). The delete page lists
what goes ("3 vehicles, 412 records, 1.2 GB of files in Dana's garage") using counts the admin may
see (numbers, not contents). Handing a private garage to another account was considered and rejected:
insurance cards and addresses would reach someone the person never chose (open question 6).

Restore within 7 days: moves the directory back, recreates the user row from a small
`account.json` written into the trash folder at delete time (username, display name, created, admin
flag); no password, no identities, no app passwords. The admin makes a reset link afterwards. The
purge runs with `SyncRetention`'s daily loop.

**Reset link and two-step.** "Make reset link" calls the same `createResetToken` as
`garage-server reset-password <username>` (one hour, single use, shown once, audit-logged; the person
sees it in their activity). "Turn off two-step" clears that user's TOTP and recovery codes and signs
them out everywhere. Neither shows anything of the person's data.

### 7.1 Delete a household

Added after PR 4 (approved by the owner in chat, Dec 26, 2026): the PR #82 report flagged that the only member of a
household was stuck with it, since the last owner can't leave (section 9.2). An owner can now delete a household
garage, and it goes to the same 7-day trash as a deleted account's garages.

| | Delete a household |
|---|---|
| Who | any active **owner** of that household (`garage:owner`: 404 for non-members, admins included; 403 for viewers and editors). Never a private garage: it belongs to its person (section 7, data ownership), by the route and by `InstanceStore.deleteHousehold` |
| Where | Garage settings (`/g/<gid>/settings`) › Danger zone › **Delete <name>…** → `/g/<gid>/delete`, a confirmation page that lists every other member (role, phones) and needs the household name typed (same rule as Erase all data: spaces and curly apostrophes don't count) |
| Members | lose access at once: the garage is marked `deleted`, so `call.garage()`, the switcher and Settings › People stop showing it. Their member rows stay, unused, so a restore brings everyone back with their roles; pending invitations are deleted |
| Phones | every app password bound to the garage is deleted, for all members, then `SyncAuth.clear()`: phones get 401 at once. A restore doesn't bring them back (new app password) |
| Notifications | its sent-alert marks are deleted. (Today's notifications cover only the private garage, so nothing else runs for a household.) |
| Data | the folder moves to `/data/trash/garage-<id>-<ms>/` with a `household.json` (name, who deleted it, members' usernames and roles; no secrets) and is purged after 7 days by the daily loop; the `garages` row stays as `purged`, so the id is never reused, and the member rows go |
| Restore | an **admin**, from Settings › People › Households › Deleted households, as for accounts (section 7: restoring is an admin action). The admin doesn't join the household (decision 10). Refused when nobody who was in it still has an account |
| Activity | one `household_deleted` audit row (target: the household's name); each other member gets a `member_removed` row ("Smith household was deleted; 1 phone disconnected") that shows in their own activity; `app_passwords_revoked` with the count. Restore writes `household_restored` and a `member_added` row per member; the purge `household_purged` |

The owner who deleted it can't restore it unless they are an admin: the trash design keeps restoring with the
admin, and the confirmation page says so. A self-restore by the deleting owner would be a small follow-up if wanted.
Deleting an **account** still refuses the last owner of a household with other members (section 9.2); that owner can
delete the household first, or hand it over.

## 8. Audit log

New actions (no secrets, no tokens, no record contents; `ip` as today):

`invite_created` (target: reserved username or "open", detail: expiry, admin flag, household+role),
`invite_revoked`, `invite_used` (by whom, password or SSO provider), `account_created` (detail
`invite` / `single sign-on (<id>)` / `setup`), `account_disabled`, `account_enabled`,
`account_deleted`, `account_restored`, `account_purged`, `reset_link_created`,
`two_step_disabled_by_admin`, `admin_granted` / `admin_revoked` (exists), `household_created`,
`member_invited`, `member_accepted`, `member_declined`, `member_invite_revoked`, `member_added`
(SSO placement or invite), `member_role_changed` (old → new), `member_removed`, `member_left`,
`app_passwords_revoked` (count, reason: removed / demoted / owner disconnected / account deleted / household deleted),
`identity_blocked`, `household_deleted`, `household_restored`, `household_purged` (section 7.1).

- Settings › Audit (admins): newest first, filter by action group (accounts, members, sign-in,
  phones) and by username, 50 per page, plain links (no JS).
- Members see entries about their own account and membership changes of garages they are in.
- Kept 90 days: the daily retention loop deletes older rows (MULTI-USER section 14.4; nothing prunes
  today).

## 9. Protections

### 9.1 Last admin

The last **active** admin can't be disabled, deleted or demoted, in the browser or by the SSO admin
group (already true for the group). The check runs inside the same `synchronized` transaction as the
change (`activeAdminCount()` counted there), so two admins demoting each other at once can't both
succeed. Shell break-glass stays: `garage-server make-admin <username>` (MULTI-USER section 8,
added with this work).

### 9.2 Last owner

Every household keeps at least one active owner: the last one can't leave, be demoted or be
removed, and their account can't be deleted while other members remain. Same transaction rule.
The last owner (or the only member) can delete the household instead (section 7.1).
A private garage keeps exactly its one owner; none of the member actions apply to it (the page shows
"Private garages can't have other members. Move a vehicle into a household to share it.").

### 9.3 Orphaned household

A household can lose its last active owner only by that owner's account being **disabled**
(deletion is blocked). Then:

- Members keep their access with their roles; nobody can change members.
- The admin's household list shows "No active owner" with **Make owner…**, which offers only
  **existing active members** of that household. The admin can't pick themself unless already a
  member. Audit-logged.

### 9.4 Self-actions

On the Accounts card the admin's own row has no Disable/Delete/Remove-admin buttons. Their own
account is deleted from Sign-in & security like anyone's, with the last-admin rule.

## 10. UI

Same Material look as the other Settings pages (`.card`, `.btn filled|tonal|outlined`),
no inline script or style, every action a plain form.

**Desktop (≥ 820 px)**

```
Settings › People
┌ Accounts ─────────────────────────────────────── [Create account] [Invite link] ┐
│ alex   Alex R.   Admin   Active    Password + Authentik   last sign-in Dec 24   ⋮ │
│ dana   Dana R.           Active    Password               last sign-in Dec 20   ⋮ │
│ sam              Disabled          Authentik              last sign-in Nov 2    ⋮ │
│ Open invites: "for jamie" · expires Dec 31 · Smith household (viewer)  [Revoke]  │
└───────────────────────────────────────────────────────────────────────────────────┘
┌ Your garages ─────────────────────────────────────── [New household garage] ┐
│ alex's garage     Private    you: owner                                      │
│ Smith household   3 members  you: owner                        [Members]     │
└──────────────────────────────────────────────────────────────────────────────┘
┌ Recent activity ─────────────────────────────── [Full audit log] ┐
```

The ⋮ on each account row is a `<details>` menu: Make reset link, Turn off two-step (only when on),
Make admin / Remove admin, Disable / Enable, Delete. Destructive ones go to a confirmation page.

`/g/{gid}/people`:

```
Smith household › People
┌ Members ──────────────────────────────────────────────────────────┐
│ alex (you)   Owner                                                │
│ dana         [Editor ▾] [Save]   2 phones · last sync Dec 22  ⋮   │   ⋮ = Disconnect phones, Remove
│ jamie        Viewer   Invited Dec 23                    [Revoke]  │
│ Add someone: [username______] [Viewer ▾] [Add]                    │
└───────────────────────────────────────────────────────────────────┘
[Leave this garage]
```

**Phone (390 px):** the tables become one card per person (name and status on the first line,
role and phones on the second, the ⋮ menu at the right); the add form stacks; buttons are full width.
Checked at 1280/820/390 in light and dark, as the other pages.

**Texts** say what happens in user terms: "Dana will lose access to Smith household. Her 2 phones
stop syncing this garage. Records she added stay."

## 11. Security

- **CSRF:** every signed-in POST carries the session's CSRF token, as today. `/invite` has no
  session yet: like `/setup` and `/reset`, the invite token in the hidden field is the secret that
  makes a cross-site POST useless.
- **Rate limits** (`RateLimiter`): `/invite` token failures per IP (as `/reset`), invite POST
  per IP, add-member misses per owner (section 5.1), invite creation capped per admin (section 4),
  reset-link creation 10 per hour per admin.
- **Tokens:** invite and reset tokens stored as SHA-256 only; shown once; `no-store`,
  `no-referrer`; never logged. Expired and used rows are deleted by the daily loop after 30 days
  (kept that long so the audit detail resolves).
- **Authorization:** member POSTs under `/g/{gid}/` through `call.garage(OWNER)`; admin routes through
  `call.admin()` (404); target user ids in admin forms are looked up and re-checked (exists, not self
  for disable/delete); a membership POST for a user id outside that garage is 404.
- **Enumeration:** owners can't list accounts; misses rate-limited. `/invite` answers the same for
  every invalid token.
- **Session effects:** disable and "turn off two-step" call `signOutEverywhere(userId)`; removal
  needs no session change (per-request membership check); `SyncAuth.clear()` after any app password
  revocation.
- **Privacy:** the admin sees counts and disk use, never names of vehicles or records (section 7's
  delete summary is numbers only).
- **No new outbound connections** (email uses the admin's SMTP, already allowed) and no new
  dependencies.

## 12. Tests

Ktor `testApplication` tests, extending the MULTI-USER 9.2 fixture: **A** admin + owner of household
**H**, **B** editor of H, **C** viewer of H, **D** disabled, **E** admin not in H, **F** account with
no household; private garages PA…PF.

| Action | anon | F (no role) | C viewer | B editor | A owner | E admin, not member | D disabled |
|---|---|---|---|---|---|---|---|
| GET `/settings/people` | 302 login | 200, no Accounts card | 200 | 200 | 200 + Accounts | 200 + Accounts | 302 |
| GET `/g/H/people` | 302 | 404 | 200 read-only | 200 read-only | 200 | 404 | 302 |
| POST add member / change role / remove (valid CSRF) | 302 | 404 | 403 | 403 | 303 | 404 | 302 |
| same without CSRF | 302 | 404 | 403 | 403 | 403 | 404 | 302 |
| POST create invite / disable / delete account | 302 | 404 | 404 | 404 | 303 | 303 | 302 |
| Invite carrying household H made by E | n/a | n/a | n/a | n/a | n/a | 400 "only households you own" | n/a |
| GET `/settings/audit` | 302 | 404 | 404 | 404 | 200 | 200 | 302 |

Plus focused tests:

1. Invite: create → redeem → account + private garage + household membership; second redeem,
   expired, revoked, unknown token → same "no longer valid" page; only the hash in `server.db`
   (grep the DB file for the token); rate limit after 5 bad tokens.
2. Create account with reserved username: username taken in the meantime → refused at redeem.
3. SSO invite: new identity → account with reserved username, invite used; identity already linked
   → no new account, invite unused; works with auto-create off; works with SSO only on.
4. SSO placement: auto-created account lands in H as viewer; setting pointing at a household the
   admin no longer owns is ignored.
5. Blocked identity: deleted with "block" → callback refused; without → new account.
6. Remove member B: B's app passwords for H deleted, sync with them → 401 at once (no 2-minute
   cache), B's app password for PB still works, B's next `/g/H/` request → 404.
7. Demote B to viewer: H app passwords revoked; PB untouched.
8. Disable D: sessions refused, app passwords refused, re-enable → app passwords work again, old
   cookie still refused.
9. Delete: private garage dir in `trash/`, `account.json` written; restore within 7 days brings
   back the dir and user row; purge after 7 days (clock injected); delete blocked when last owner
   of H with members.
10. Last admin: disable/delete/demote the only active admin → refused; two admins demoting each
    other concurrently → exactly one succeeds.
11. Last owner: leave, demote, remove → refused; orphaned household → admin "Make owner" lists
    only members, can't add self.
12. Audit: every action in section 8 writes exactly one row; no token, password or record text
    in any row; rows older than 90 days pruned.
13. Pages: no inline script/style (CSP test), every page renders without JS, `RouteClassTest`
    covers the new routes.

Browser checks on an installDist: the pages at 1280/820/390, light and dark; an invite redeemed in
a second browser profile; a phone (emulator) connected for B stops syncing after removal.

## 13. Migration and schema

- **No layout migration** and no `layout_version` bump: `invites`, `memberships.status`/`invited_by`,
  `audit` and `users.status` already exist (created by `InstanceSchema.ensure` on every start).
- **Additive, in `server.db` only:** `blocked_identities(issuer TEXT, subject TEXT, blocked_at
  INTEGER, PRIMARY KEY(issuer, subject))` created by `ensure` (only if open question 7 is accepted).
- New values: `users.status = 'disabled'` (the column already allows any text; `active` checks
  exist); provider JSON keys `new_account_garage`, `new_account_role`.
- **No sync schema change, no app change**, nothing in the Vectura Garage Room database.
- New directory `/data/trash/` (created on first delete).

## 14. Build plan

Each PR ships on its own, with tests and screenshots. Estimates are agent work.

| # | PR | Content | Effort |
|---|---|---|---|
| 0 | This doc | — | done |
| 1 | Accounts | Settings › People page with the Accounts card; Create account / Invite link; `/invite` with password; open invites + revoke; disable / enable; reset link; turn off two-step; make/remove admin; last-admin and self rules; `make-admin` and `list-users` commands; audit actions + Settings › Audit + 90-day pruning | 3 to 4 days |
| 2 | Delete and trash | Delete (admin and self), trash, restore, purge, blocked identities, delete summary counts | 1.5 to 2 days |
| 3 | SSO on invites and placement | "Continue with <provider>" on `/invite`, `inviteId` in the pending sign-in, provider "Also add new accounts to", tests with `FakeIdp` | 1 to 1.5 days |
| 4 | Households and members | = MULTI-USER PR 4 (household create, switcher, garage settings page, settings scope split) plus `/g/{gid}/people`: add by username with accept/decline, roles, remove, leave, disconnect phones, last-owner and orphan rules, the section 12 matrix | 4 to 5 days |
| 5 | Optional | Email an invite link through SMTP | 0.5 day |
| 6 | Delete a household (after 4) | Section 7.1: owner deletes a household to the 7-day trash (typed name, members listed), app passwords revoked, admin restore, purge; the only member is no longer stuck | 1 day |

PR 1 to 3 are useful without households (a family where everyone has their own garage). PR 4 is the
big one and also delivers MULTI-USER PR 4; the invite form's "household + role" fields appear once it
lands.

## 15. Decisions (owner accepted every recommended answer, Dec 25, 2026)

1. **Can household owners make invite links for new people?** Recommended: **no, admin only**
   (decision 18.4 stands); owners add existing accounts. Alternative: a server setting "Owners may
   invite new people" (off by default) whose invites can only carry that owner's household.
2. **Invite expiry:** default **7 days**, admin may pick 1 to 30 (recommended, as MULTI-USER 5.1).
3. **Email invite links** when SMTP is set up: **yes, as PR 5**, address typed each time and not
   stored (recommended). Or links by copy/QR only.
4. **Unknown username when an owner adds someone:** say "No account with that username", with
   misses rate-limited per owner (recommended). Or a neutral "If that account exists, it was invited"
   (hides existence but hides typos too).
5. **Default role** when adding a member or placing SSO accounts: **viewer** (recommended), owner
   raises it.
6. **Private garage on delete:** trash for 7 days, then purged; **never handed to another account**
   (recommended). The person moves cars to a household or downloads a backup first.
7. **Block a deleted person's SSO identity from auto-creating a new account:** **yes, checkbox on
   by default when a provider auto-creates** (recommended; adds the `blocked_identities` table). Or
   no block (disable instead of delete when you want someone kept out).
8. **Demoting a member to viewer revokes their app passwords for that garage:** **yes** (recommended),
   since viewers can't sync anyway. Or keep them and let sync fail.
9. **Owners can disconnect a member's phones** for their garage without removing them: **yes**
   (recommended).
10. **Admin and households they don't own:** names, member counts, disk use and "Make owner" from
    existing members only when no active owner is left; **never add people or themself**
    (recommended).
11. **SSO auto-created accounts placed in a household:** only households the configuring admin
    owns, role viewer or editor, never owner (recommended).
12. **An invite redeemed by an SSO identity that already has an account:** refuse and keep the invite
    unused (recommended). Or apply the invite's household membership to the existing account.
13. **Audit retention:** 90 days (recommended, as MULTI-USER 14.4), or keep forever.
14. **Admin's own row:** no disable/delete/remove-admin buttons on the People page; self-delete only
    from Sign-in & security (recommended).
15. **Build order:** PR 1 → 2 → 3 now (no households needed), PR 4 after (recommended). Or wait and
    build everything with households.

**Decided:** the owner accepted all recommended answers above.
