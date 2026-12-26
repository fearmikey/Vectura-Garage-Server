package com.fearmikey.garageserver

import kotlinx.html.FlowContent
import kotlinx.html.FormMethod
import kotlinx.html.HTML
import kotlinx.html.InputType
import kotlinx.html.a
import kotlinx.html.button
import kotlinx.html.checkBoxInput
import kotlinx.html.code
import kotlinx.html.details
import kotlinx.html.div
import kotlinx.html.form
import kotlinx.html.h1
import kotlinx.html.h2
import kotlinx.html.h3
import kotlinx.html.hiddenInput
import kotlinx.html.input
import kotlinx.html.label
import kotlinx.html.li
import kotlinx.html.nav
import kotlinx.html.option
import kotlinx.html.p
import kotlinx.html.section
import kotlinx.html.select
import kotlinx.html.span
import kotlinx.html.strong
import kotlinx.html.summary
import kotlinx.html.textInput
import kotlinx.html.ul
import kotlinx.html.unsafe

/*
 * Pages of Settings › People (People.kt): the People page, the invite form, a link shown once, the
 * confirmation page for account actions, Settings › Audit, and the public /invite pages. Plain
 * forms, no inline script or style; app.js only adds the Copy button.
 */

enum class InviteKind { ACCOUNT, LINK }

/** What the admin typed into the invite form, kept after an error. */
data class InviteForm(
    val username: String = "", val displayName: String = "", val days: String = People.EXPIRY_DEFAULT_DAYS.toString(),
    val admin: Boolean = false, val household: String = "", val role: String = Role.VIEWER.wire, val note: String = "",
)

private fun FlowContent.hero(title: String, intro: String) = section("hero compact") {
    div("hero-text") { h1 { +title }; p { +intro } }
}

private fun roleWord(r: Role) = r.wire.replaceFirstChar { it.uppercase() }

/** Settings › People. */
fun HTML.peoplePage(s: UserSession, units: Units, d: PeopleData, message: String?, isError: Boolean) = settingsSubpage(s, "people") {
    hero("People", if (s.isAdmin) "The accounts on this server, invite links for new people, and the garages you are in." else "The garages you are in and what changed in them.")
    message?.let { if (isError) errorBanner(it) else messageBanner(it) }
    if (d.invitations.isNotEmpty()) invitationsCard(s, units, d.invitations)
    if (d.accounts != null) accountsCard(s, units, d.accounts, d.invites.orEmpty(), d.trash.orEmpty())
    garagesCard(d.garages)
    d.households?.let { householdsCard(s, units, it, d.trashedHouseholds.orEmpty()) }
    activityCard(s, units, d.activity)
}

private fun FlowContent.accountsCard(s: UserSession, units: Units, accounts: List<AccountRow>, invites: List<InviteRow>, trash: List<Trash.Entry>) = section("card") {
    attributes["id"] = "people"
    div("card-head") {
        h2 { icon("users"); +"Accounts" }
        div("card-actions") {
            a("${People.PATH}/invites/new?kind=account", classes = "btn tonal sm") { attributes["id"] = "create-account"; icon("plus", "icon sm"); +"Create account" }
            a("${People.PATH}/invites/new?kind=link", classes = "btn outlined sm") { attributes["id"] = "invite-link"; icon("link", "icon sm"); +"Invite link" }
        }
    }
    p("muted small") { +"You manage accounts, not what is in them: nobody, admins included, can open a garage they aren't a member of." }
    ul("rows people-list") {
        for (row in accounts) {
            val acct = row.info
            val self = acct.id == s.userId
            li("person") {
                attributes["id"] = "account-${acct.username}"
                div("row-main") {
                    span("person-name") {
                        strong { +acct.username }
                        acct.displayName?.takeIf { it.isNotBlank() && it != acct.username }?.let { span("muted") { +it } }
                        if (self) span("pill neutral") { +"You" }
                        if (acct.isAdmin) span("pill ok") { icon("shield", "icon sm"); +"Admin" }
                        if (!acct.active) span("pill bad") { +"Disabled" }
                    }
                    span("muted") {
                        +listOfNotNull(
                            row.signIn + if (row.totpOn) " · two-step on" else "",
                            acct.lastLoginMs?.let { "last sign-in ${units.date(it)}" } ?: "never signed in",
                            if (acct.garages == 1) "1 garage" else "${acct.garages} garages",
                            row.diskBytes?.let { humanSize(it) },
                        ).joinToString(" · ")
                    }
                }
                if (!self) accountMenu(s, acct, row.totpOn)
            }
        }
    }
    h3("sub-head") { +"Open invites" }
    if (invites.isEmpty()) {
        p("muted small") { +"None. A new link is shown once, right after you make it; here it is listed until it is used, expires or you revoke it." }
    } else {
        ul("rows invite-list") {
            for (i in invites) li {
                attributes["id"] = "invite-${i.invite.id}"
                div("row-main") {
                    span("person-name") {
                        strong { +(i.invite.username?.let { "For $it" } ?: "Open link") }
                        if (i.invite.isAdmin) span("pill bad") { icon("alert", "icon sm"); +"Creates a server admin" }
                    }
                    span("muted") {
                        +listOfNotNull(
                            "expires ${units.date(i.invite.expiresMs)}",
                            i.household?.let { "adds to $it (${i.invite.garageRole?.wire ?: "viewer"})" },
                            "by ${i.createdBy}",
                            i.invite.note,
                        ).joinToString(" · ")
                    }
                }
                form(action = "${People.PATH}/invites/${i.invite.id}/revoke", method = FormMethod.post, classes = "inline") {
                    hiddenInput(name = "csrf") { value = s.csrf }
                    button(classes = "btn text danger sm") { attributes["aria-label"] = "Revoke the invite ${i.invite.username?.let { "for $it" } ?: "link"}"; +"Revoke" }
                }
            }
        }
    }
    if (trash.isNotEmpty()) {
        h3("sub-head") { +"Deleted accounts" }
        ul("rows trash-list") {
            for (e in trash) li {
                attributes["id"] = "deleted-${e.account.username}"
                div("row-main") {
                    strong { +e.account.username }
                    span("muted") { +"Deleted ${units.date(e.deletedMs)} · purged for good on ${units.date(e.purgeAtMs)} · ${if (e.account.garages.size == 1) "1 garage" else "${e.account.garages.size} garages"} in the trash" }
                }
                form(action = "${People.PATH}/trash/${e.folder}/restore", method = FormMethod.post, classes = "inline") {
                    hiddenInput(name = "csrf") { value = s.csrf }
                    button(classes = "btn outlined sm") { attributes["aria-label"] = "Restore ${e.account.username}"; icon("history", "icon sm"); +"Restore" }
                }
            }
        }
    }
    p("muted small") {
        +"Whoever runs the server can still read its data folder from the host; this page keeps people out of each other's garages in the browser. "
        a("/settings/audit") { +"Audit log" }
    }
}

/** The ⋮ menu of one account row: a <details> list of plain links and forms (works without JavaScript). */
private fun FlowContent.accountMenu(s: UserSession, acct: InstanceStore.AccountInfo, totpOn: Boolean) = details("row-menu") {
    summary("icon-btn state") { attributes["aria-label"] = "Actions for ${acct.username}"; attributes["title"] = "Actions"; icon("more") }
    div("menu-panel") {
        val base = "${People.PATH}/accounts/${acct.id}"
        if (acct.active) postItem(s, "$base/reset-link", "key", "Make reset link")
        if (totpOn) a("$base/two-step-off", classes = "btn text") { icon("shield", "icon sm"); +"Turn off two-step" }
        if (acct.isAdmin) a("$base/admin-off", classes = "btn text") { icon("user", "icon sm"); +"Remove admin" }
        else a("$base/admin-on", classes = "btn text") { icon("shield", "icon sm"); +"Make admin" }
        if (acct.active) a("$base/disable", classes = "btn text danger") { icon("alert", "icon sm"); +"Disable" }
        else postItem(s, "$base/enable", "check", "Enable")
        a("$base/delete", classes = "btn text danger") { icon("trash", "icon sm"); +"Delete" }
    }
}

private fun FlowContent.postItem(s: UserSession, action: String, iconName: String, label: String) =
    form(action = action, method = FormMethod.post, classes = "menu-form") {
        hiddenInput(name = "csrf") { value = s.csrf }
        button(classes = "btn text") { icon(iconName, "icon sm"); +label }
    }

private fun FlowContent.garagesCard(garages: List<InstanceStore.MyGarage>) = section("card") {
    attributes["id"] = "your-garages"
    div("card-head") {
        h2 { icon("car"); +"Your garages" }
        div("card-actions") {
            a("/garages/new", classes = "btn tonal sm") { attributes["id"] = "new-household"; icon("plus", "icon sm"); +"New household garage" }
        }
    }
    ul("rows") {
        for (g in Households.ordered(garages)) li {
            attributes["id"] = "garage-${g.id}"
            div("row-main") {
                strong { +g.name }
                span("muted") { +"${Households.kindWord(g)} · you: ${g.role.wire}" }
            }
            div("row-actions") {
                if (g.kind == InstanceStore.HOUSEHOLD) a(Members.path(g.id), classes = "btn text sm") { attributes["aria-label"] = "Members of ${g.name}"; +"Members" }
                a(Households.settingsPath(g.id), classes = "btn text sm") { attributes["aria-label"] = "Settings of ${g.name}"; +"Settings" }
                a("/g/${g.id}/", classes = "btn outlined sm") { attributes["aria-label"] = "Open ${g.name}"; +"Open" }
            }
        }
    }
    p("muted small") { +"Your private garage is yours alone. A household garage is shared: everyone in it sees its vehicles, and owners and editors can change them." }
}

/** Invitations for you (section 5.1): Accept / Decline, plain forms. Nothing shows in my garages before I accept. */
private fun FlowContent.invitationsCard(s: UserSession, units: Units, invitations: List<InstanceStore.Invitation>) = section("card") {
    attributes["id"] = "invitations"
    div("card-head") { h2 { icon("mail"); +"Invitations for you" } }
    ul("rows") {
        for (inv in invitations) li {
            attributes["id"] = "invitation-${inv.garageId}"
            div("row-main") {
                strong { +inv.garageName }
                span("muted") { +listOfNotNull("as ${inv.role.wire}", inv.invitedBy?.let { "from $it" }, units.date(inv.sinceMs)).joinToString(" · ") }
            }
            div("row-actions") {
                form(action = "/garages/invitations/${inv.garageId}/accept", method = FormMethod.post, classes = "inline") {
                    hiddenInput(name = "csrf") { value = s.csrf }
                    button(classes = "btn filled sm") { attributes["aria-label"] = "Accept the invitation to ${inv.garageName}"; icon("check", "icon sm"); +"Accept" }
                }
                form(action = "/garages/invitations/${inv.garageId}/decline", method = FormMethod.post, classes = "inline") {
                    hiddenInput(name = "csrf") { value = s.csrf }
                    button(classes = "btn text sm") { attributes["aria-label"] = "Decline the invitation to ${inv.garageName}"; +"Decline" }
                }
            }
        }
    }
    p("muted small") { +"Accepting adds the garage to your garage switcher. Members of a household see its vehicles; what you may change depends on your role." }
}

/** Admins: every household with members, disk use and whether it still has an active owner (section 9.3). */
private fun FlowContent.householdsCard(s: UserSession, units: Units, households: List<Pair<InstanceStore.HouseholdInfo, Long>>, trashed: List<Trash.HouseholdEntry>) = section("card") {
    attributes["id"] = "households"
    div("card-head") { h2 { icon("users"); +"Households" } }
    if (households.isEmpty() && trashed.isEmpty()) {
        p("muted small") { +"None yet. Anyone can make one from New household garage." }
        return@section
    }
    if (households.isEmpty()) p("muted small") { +"None right now." }
    ul("rows") {
        for ((h, bytes) in households) li {
            attributes["id"] = "household-${h.id}"
            div("row-main") {
                span("person-name") {
                    strong { +h.name }
                    if (h.activeOwners == 0) span("pill bad") { icon("alert", "icon sm"); +"No active owner" }
                }
                span("muted") { +"${if (h.members == 1) "1 member" else "${h.members} members"} · ${humanSize(bytes)}" }
            }
            if (h.activeOwners == 0) a("${People.PATH}/households/${h.id}/owner", classes = "btn outlined sm") { attributes["aria-label"] = "Make an owner of ${h.name}"; +"Make owner…" }
        }
    }
    // Deleted by an owner (section 7.1): restoring brings back the folder and the members; the admin doesn't join.
    if (trashed.isNotEmpty()) {
        h3("sub-head") { +"Deleted households" }
        ul("rows trash-list") {
            for (e in trashed) li {
                attributes["id"] = "deleted-household-${e.garageId}"
                div("row-main") {
                    strong { +e.name }
                    span("muted") {
                        +listOfNotNull(
                            "Deleted ${units.date(e.deletedMs)}" + (e.deletedBy.takeIf { it.isNotEmpty() }?.let { " by $it" } ?: ""),
                            "purged for good on ${units.date(e.purgeAtMs)}",
                            if (e.members.size == 1) "1 member" else "${e.members.size} members",
                        ).joinToString(" · ")
                    }
                }
                form(action = "${People.PATH}/trash/${e.folder}/restore", method = FormMethod.post, classes = "inline") {
                    hiddenInput(name = "csrf") { value = s.csrf }
                    button(classes = "btn outlined sm") { attributes["aria-label"] = "Restore ${e.name}"; icon("history", "icon sm"); +"Restore" }
                }
            }
        }
    }
    p("muted small") { +"You see names, member counts and disk use only. Owners add and remove their members; you can't add anyone, yourself included, to a household you aren't in. Restoring a deleted household brings back its own members; it doesn't add you." }
}

private fun FlowContent.activityCard(s: UserSession, units: Units, entries: List<InstanceStore.AuditEntry>) = section("card") {
    attributes["id"] = "recent-activity"
    div("card-head") {
        h2 { icon("history"); +"Recent activity" }
        if (s.isAdmin) a("/settings/audit", classes = "btn text sm") { +"Full audit log" }
    }
    if (entries.isEmpty()) {
        p("muted small") { +"Nothing yet." }
        return@section
    }
    auditList(units, entries)
}

private fun FlowContent.auditList(units: Units, entries: List<InstanceStore.AuditEntry>) = ul("rows audit-list") {
    for (e in entries) li {
        div("row-main") {
            strong { +People.actionLabel(e.action) }
            span("muted") {
                +listOfNotNull(
                    units.dateTime(e.at),
                    e.actorName?.let { "by $it" },
                    e.target?.takeIf { it != e.actorName }?.let { "for $it" },
                    e.detail,
                ).joinToString(" · ")
            }
        }
    }
}

/** Create account / Invite link. */
fun HTML.inviteFormPage(s: UserSession, kind: InviteKind, households: List<InstanceStore.MyGarage>, f: InviteForm, error: String?) = settingsSubpage(s, "people") {
    if (kind == InviteKind.ACCOUNT) {
        hero("Create account", "Pick the username; the person chooses their own password with a one-time link you give them.")
    } else {
        hero("Invite link", "A one-time link for someone new: they pick their username and password.")
    }
    errorBanner(error)
    section("card") {
        attributes["id"] = "invite-form"
        form(action = "${People.PATH}/invites", method = FormMethod.post, classes = "stack") {
            hiddenInput(name = "csrf") { value = s.csrf }
            hiddenInput(name = "kind") { value = if (kind == InviteKind.ACCOUNT) "account" else "link" }
            div("form-grid") {
                if (kind == InviteKind.ACCOUNT) {
                    label("field") {
                        span { +"Username" }
                        textInput(name = "username") {
                            required = true; value = f.username; attributes["autocomplete"] = "off"; attributes["autocapitalize"] = "none"; attributes["spellcheck"] = "false"
                            attributes["pattern"] = "[A-Za-z0-9._\\-]{3,32}"; attributes["maxlength"] = "32"
                        }
                        span("hint") { +"3 to 32 letters, digits, dots, dashes or underscores. Reserved for this link until it is used, expires or you revoke it." }
                    }
                    label("field") {
                        span { +"Display name (optional)" }
                        textInput(name = "display_name") { value = f.displayName; attributes["maxlength"] = "80" }
                    }
                }
                label("field") {
                    span { +"Link expires after (days)" }
                    input(InputType.number, name = "days") { required = true; min = "1"; max = "30"; step = "1"; value = f.days }
                    span("hint") { +"1 to 30 days. The link works once." }
                }
                label("field") {
                    span { +"Note (optional, only admins see it)" }
                    textInput(name = "note") { value = f.note; attributes["maxlength"] = "200"; placeholder = "e.g. my brother" }
                }
                if (households.isNotEmpty()) {
                    label("field") {
                        span { +"Also add to household" }
                        select {
                            name = "household"
                            option { value = ""; selected = f.household.isEmpty(); +"No household" }
                            for (h in households) option { value = h.id.toString(); selected = f.household == h.id.toString(); +h.name }
                        }
                        span("hint") { +"Only households you own." }
                    }
                    label("field") {
                        span { +"Role in the household" }
                        select {
                            name = "role"
                            for (r in listOf(Role.VIEWER, Role.EDITOR, Role.OWNER)) option { value = r.wire; selected = f.role == r.wire; +roleWord(r) }
                        }
                    }
                }
            }
            label("check-field") {
                checkBoxInput(name = "admin") { checked = f.admin }
                span {
                    strong { +"Make this person a server admin" }
                    span("hint block") { +"Admins manage accounts and server settings. They still can't open other people's garages." }
                }
            }
            div("form-actions") {
                button(classes = "btn filled") { icon("link", "icon sm"); +"Create link" }
                a(People.PATH, classes = "btn text") { +"Cancel" }
            }
        }
    }
}

/** The invite or reset link right after it was made: shown once, with Copy (app.js) and a QR code. */
fun HTML.shownLinkPage(s: UserSession, link: People.ShownLink?) = settingsSubpage(s, "people") {
    if (link == null) {
        hero("Link already shown", "Links are shown once, on the page right after they are made.")
        section("card") {
            p { +"If you didn't copy it, revoke the invite (or make a new reset link) and make another one." }
            div("form-actions") { a(People.PATH, classes = "btn tonal") { +"Back to People" } }
        }
        return@settingsSubpage
    }
    val invite = link.kind == People.ShownLink.Kind.INVITE
    if (invite) hero("Invite link ready", "Send this link to ${link.forName ?: "the person you are inviting"}. It works once.")
    else hero("Reset link for ${link.forName}", "It lets ${link.forName} choose a new password. It works once, for 30 minutes, and signs them out everywhere.")
    section("card") {
        attributes["id"] = "shown-link"
        div("banner warn") { attributes["role"] = "status"; icon("alert"); span { +"Copy it now: it is shown only on this page." } }
        if (invite && link.isAdmin) div("banner error") { icon("alert"); span { +"This link creates a server admin." } }
        div("connect-qr") {
            runCatching { QrCode.encode(link.url).toSvg(if (invite) "QR code of the invite link" else "QR code of the reset link") }.getOrNull()?.let { svg -> div("qr") { unsafe { raw(svg) } } }
            div("connect-qr-text") {
                p { code("secret link-text") { attributes["id"] = "shown-link-url"; +link.url } }
                button(classes = "btn tonal sm copy-btn") {
                    attributes["type"] = "button"; attributes["hidden"] = ""; attributes["data-copy"] = "shown-link-url"
                    icon("copy", "icon sm"); +"Copy"
                }
                if (invite) {
                    p("muted small") {
                        +listOfNotNull(
                            link.forName?.let { "Username: $it." },
                            link.household?.let { "Adds them to $it." },
                            "They choose their own password and then see their recovery codes.",
                        ).joinToString(" ")
                    }
                } else {
                    p("muted small") { +"Their app passwords keep working. Give the link only to ${link.forName}: whoever opens it can set the password." }
                }
            }
        }
        div("form-actions") { a(People.PATH, classes = "btn filled") { +"Done" } }
    }
}

/** The confirmation page for disable, make/remove admin and turn off two-step. */
fun HTML.accountConfirmPage(s: UserSession, target: User, displayName: String?, action: String) = settingsSubpage(s, "people") {
    val who = target.username + (displayName?.takeIf { it.isNotBlank() && it != target.username }?.let { " ($it)" } ?: "")
    val (tTitle, tText, btnText, danger) = when (action) {
        "disable" -> Quad(
            "Disable $who?",
            "${target.username} can't sign in any more (password, single sign-on, recovery codes or reset links) and is signed out everywhere. Their phones stop syncing and their notifications stop. Their garage, memberships and app passwords stay, so Enable brings everything back.",
            "Disable", true,
        )
        "admin-on" -> Quad("Make $who a server admin?", "Admins manage accounts (create, disable, reset links, two-step) and the server settings. They still can't open other people's garages.", "Make admin", false)
        "admin-off" -> Quad("Remove admin from $who?", "${target.username} keeps the account and their garages, but no longer sees the Accounts card, Settings › Server or the audit log.", "Remove admin", true)
        else -> Quad(
            "Turn off two-step sign-in for $who?",
            "For when ${target.username} lost the authenticator app. Their recovery codes are deleted too and they are signed out everywhere. After signing in with their password they can set two-step sign-in up again.",
            "Turn off two-step", true,
        )
    }
    hero(tTitle, tText)
    section("card") {
        attributes["id"] = "confirm"
        form(action = "${People.PATH}/accounts/${target.id}/$action", method = FormMethod.post, classes = "stack") {
            hiddenInput(name = "csrf") { value = s.csrf }
            div("form-actions") {
                button(classes = if (danger) "btn filled danger-fill" else "btn filled") { +btnText }
                a(People.PATH, classes = "btn text") { +"Cancel" }
            }
        }
    }
}

private data class Quad(val a: String, val b: String, val c: String, val d: Boolean)

/** Settings › Audit: newest first, filter by group and username, 50 per page, plain links. */
fun HTML.auditPage(s: UserSession, units: Units, rows: List<InstanceStore.AuditEntry>, group: String?, user: String?, page: Int, more: Boolean) = settingsSubpage(s, "people") {
    hero("Audit log", "Who changed accounts, members, sign-in and phones on this server, newest first. Kept for 90 days. No passwords, tokens or garage contents are recorded.")
    section("card") {
        attributes["id"] = "audit"
        form(action = "/settings/audit", method = FormMethod.get, classes = "inline-form audit-filter") {
            label("field") {
                span { +"Show" }
                select {
                    name = "group"
                    option { value = ""; selected = group == null; +"Everything" }
                    for ((id, g) in People.AUDIT_GROUPS) option { value = id; selected = group == id; +g.first }
                }
            }
            label("field") {
                span { +"Username" }
                textInput(name = "user") { value = user.orEmpty(); attributes["autocapitalize"] = "none"; attributes["spellcheck"] = "false" }
            }
            button(classes = "btn tonal") { icon("search", "icon sm"); +"Filter" }
        }
        if (rows.isEmpty()) p("muted") { +"No entries." } else auditList(units, rows)
        fun link(p: Int) = "/settings/audit?" + listOfNotNull(group?.let { "group=${enc(it)}" }, user?.let { "user=${enc(it)}" }, "page=$p").joinToString("&")
        nav("pager") {
            attributes["aria-label"] = "Audit log pages"
            if (page > 1) a(link(page - 1), classes = "btn outlined sm") { +"Newer" }
            span("muted small") { +"Page $page" }
            if (more) a(link(page + 1), classes = "btn outlined sm") { +"Older" }
        }
    }
}

// ------------------------------------------------------------------------ public /invite

/** /invite with a valid token: pick a username (unless the invite reserved one) and a password. */
fun HTML.invitePage(token: String, inv: InstanceStore.Invite, error: String?, username: String?, ssoOnly: Boolean, sso: List<Pair<String, String>> = emptyList()) = page("Join", null, Nav.NONE, "auth") {
    authCard("You're invited", if (inv.username != null) "Choose how you'll sign in to your account on this Vectura Garage Server." else "Create your account on this Vectura Garage Server.") {
        errorBanner(error)
        // Single sign-on (section 6.1): plain links; the invite is used only once the provider confirms who you are.
        if (sso.isNotEmpty()) {
            div("auth-sso") {
                for ((id, name) in sso) a("/invite/sso/${encSeg(id)}?token=${enc(token)}", classes = if (ssoOnly) "btn filled block" else "btn tonal block") { icon("user", "icon sm"); +"Continue with $name" }
            }
            if (!ssoOnly) p("auth-or muted small") { span { +"or choose a password" } }
        }
        if (ssoOnly) {
            if (sso.isEmpty()) p("muted") { +"This server signs in with single sign-on only, so this link can't create a password account. Ask the person who sent it." }
            else p("muted small") { +"This server signs in with single sign-on only." }
            return@authCard
        }
        form(action = "/invite", method = FormMethod.post, classes = "stack") {
            hiddenInput(name = "token") { value = token }
            if (inv.username != null) {
                label("field") {
                    span { +"Username" }
                    input(InputType.text, name = "username") { value = inv.username; readonly = true; attributes["autocomplete"] = "username" }
                    span("hint") { +"Chosen for you. Case doesn't matter when you sign in." }
                }
            } else {
                label("field") { span { +"Username" }; usernameInput(username, autofocus = true, hint = "e.g. dana"); span("hint") { +"3 to 32 letters, digits, dots, dashes or underscores. Case doesn't matter when you sign in." } }
            }
            label("field") { span { +"Password" }; passwordInput("password", "new-password", minLength = 12, autofocus = inv.username != null); span("hint") { +"At least 12 characters." } }
            label("field") { span { +"Repeat password" }; passwordInput("password2", "new-password") }
            button(classes = "btn filled block") { +"Create account" }
        }
        p("muted small auth-links") { +"Already have an account here? "; a("/login") { +"Sign in" } }
    }
}

/** Used, expired, revoked and unknown invite links all get this page (no detail), or a rate-limit message. */
fun HTML.inviteInvalidPage(error: String?) = page("Invite", null, Nav.NONE, "auth") {
    authCard("This invite link is no longer valid", "Invite links work once and expire. Ask the person who sent it for a new one.") {
        errorBanner(error)
        p("auth-links") { a("/login") { +"Sign in" } }
    }
}

/** Delete an account: the admin's page (typed username, block single sign-on) or Sign-in & security's (password + typed username). */
fun HTML.deleteAccountPage(s: UserSession, d: DeleteSummary, self: Boolean, error: String?) {
    val name = d.target.username
    val body: FlowContent.() -> Unit = {
        hero(if (self) "Delete your account?" else "Delete $name?", if (self) "This can be undone only by an admin, within 7 days." else "An admin can restore the account within 7 days; after that it is gone for good.")
        errorBanner(error)
        val plan = d.plan
        section("card") {
            attributes["id"] = "delete-account"
            when (plan) {
                is InstanceStore.DeletePlan.Ok -> {
                    ul("delete-facts") {
                        for (g in plan.garagesToTrash) li {
                            strong { +(if (g.kind == "private") (if (self) "Your private garage" else "$name's private garage") else g.name) }
                            +" (${humanSize(d.diskBytes[g.id] ?: 0)} on disk) goes to the trash for 7 days, then is deleted for good. It is never given to another account."
                        }
                        for (g in plan.leaves) li { +(if (self) "You leave " else "$name leaves "); strong { +g.name }; +". Records ${if (self) "you" else "they"} added there stay." }
                        if (d.appPasswords > 0) li { +"${if (d.appPasswords == 1) "1 phone stops" else "${d.appPasswords} phones stop"} syncing (app passwords deleted)." }
                        li { +"Sign-in, recovery codes, two-step sign-in, notifications and personal settings are deleted. The audit log keeps entries with the username as text." }
                    }
                    p("muted small") {
                        +"To keep a car, ${if (self) "download your backup" else "$name can download a backup"} first (Backups › Download backup). "
                        if (!self) +"Restoring brings the account back without a password: you make a reset link afterward."
                    }
                    if (self && !d.hasPassword) {
                        p { +"Your account signs in with single sign-on only, so it can't confirm with a password here. Ask an admin to delete it." }
                        div("form-actions") { a(SettingsMenu.cardUrl("password"), classes = "btn text") { +"Back" } }
                        return@section
                    }
                    form(action = if (self) "/settings/delete-account" else "${People.PATH}/accounts/${d.target.id}/delete", method = FormMethod.post, classes = "stack") {
                        hiddenInput(name = "csrf") { value = s.csrf }
                        div("form-grid") {
                            if (self) {
                                input(InputType.text, name = "username") { attributes["hidden"] = ""; attributes["autocomplete"] = "username"; value = name; readonly = true; attributes["tabindex"] = "-1"; attributes["aria-hidden"] = "true" }
                                label("field") { span { +"Current password" }; passwordInput("password", "current-password") }
                            }
                            label("field") {
                                span { +"Type ${if (self) "your username" else "the username"} to confirm: "; code { +name } }
                                textInput(name = "confirm") { required = true; attributes["autocomplete"] = "off"; attributes["autocapitalize"] = "none"; attributes["spellcheck"] = "false" }
                            }
                        }
                        if (!self && d.identities.isNotEmpty()) label("check-field") {
                            checkBoxInput(name = "block") { checked = d.blockDefault }
                            span {
                                strong { +"Block this sign-in from making a new account" }
                                span("hint block") { +"$name signs in with ${d.identities.joinToString(", ")}. With account creation on, that sign-in would otherwise get a fresh account next time. To keep someone out for a while, Disable is the normal way." }
                            }
                        }
                        div("form-actions") {
                            button(classes = "btn filled danger-fill") { icon("trash", "icon sm"); +(if (self) "Delete my account" else "Delete $name") }
                            a(if (self) SettingsMenu.cardUrl("password") else People.PATH, classes = "btn text") { +"Cancel" }
                        }
                    }
                }
                else -> {
                    p { +planMessage(plan, name, self) }
                    div("form-actions") { a(if (self) SettingsMenu.cardUrl("password") else People.PATH, classes = "btn tonal") { +"Back" } }
                }
            }
        }
    }
    if (self) settingsSubpage(s, "security", body) else settingsSubpage(s, "people", body)
}
