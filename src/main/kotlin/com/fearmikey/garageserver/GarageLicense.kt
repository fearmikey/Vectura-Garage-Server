package com.fearmikey.garageserver

import io.ktor.http.Parameters
import io.ktor.server.html.respondHtml
import io.ktor.server.request.receiveParameters
import io.ktor.server.response.respondRedirect
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.html.ButtonType
import kotlinx.html.FlowContent
import kotlinx.html.FormMethod
import kotlinx.html.HTML
import kotlinx.html.InputType
import kotlinx.html.a
import kotlinx.html.button
import kotlinx.html.div
import kotlinx.html.fieldSet
import kotlinx.html.form
import kotlinx.html.h1
import kotlinx.html.h2
import kotlinx.html.hiddenInput
import kotlinx.html.input
import kotlinx.html.label
import kotlinx.html.p
import kotlinx.html.section
import kotlinx.html.span
import kotlinx.html.strong
import kotlinx.html.textArea
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/*
 * The garage's own driver's license (issue #54): saved once on the dashboard, in the garage's
 * state.db (Store), never in sync.db, so it isn't an app record and never reaches phones. It can
 * be copied into a new vehicle's Driver's license fields (the "Use my driver's license" box on the
 * Add vehicle form), which then sync like any browser edit. Its expiration shows in Coming up and
 * in reminder notifications as "Driver's license (garage)".
 */

data class GarageLicense(
    val number: String,
    val state: String,
    /** Expiration (epoch ms, noon in the instance zone like other form dates), or null. */
    val expirationMs: Long?,
    val notes: String,
    val updatedAt: Long = 0,
) {
    val isEmpty: Boolean get() = number.isBlank() && state.isBlank() && expirationMs == null && notes.isBlank()

    /** The expiration as a Coming up / reminder date, labeled apart from a vehicle's own license. */
    fun expiration(): Expiration? = expirationMs?.takeIf { it > 0 }?.let { Expiration(LABEL, it, number) }

    /** The four Driver's license fields of a vehicle's registration & insurance record. */
    fun vehicleFields(): Map<String, JsonElement> = mapOf(
        "driversLicenseNumber" to text(number),
        "driversLicenseState" to text(state),
        "driversLicenseExpiration" to (expirationMs?.let(::JsonPrimitive) ?: JsonNull),
        "driversLicenseNotes" to text(notes),
    )

    private fun text(s: String): JsonElement = s.takeIf { it.isNotBlank() }?.let(::JsonPrimitive) ?: JsonNull

    companion object {
        const val LABEL = "Driver's license (garage)"
        /** The Add vehicle form's "Use my driver's license" checkbox. */
        const val USE_PARAM = "use_garage_license"
        val VEHICLE_COLUMNS = listOf("driversLicenseNumber", "driversLicenseState", "driversLicenseExpiration", "driversLicenseNotes")

        private fun normNumber(s: String?) = s.orEmpty().filter { it.isLetterOrDigit() }.uppercase()

        /**
         * True when [e], a vehicle's driver's license date, is a copy of the garage license: the same
         * number (ignoring case, spaces and dashes) and the same calendar day. Coming up and reminders
         * then list it once, as the garage license.
         */
        fun isCopy(e: Expiration, l: GarageLicense?, zone: ZoneId): Boolean {
            val ms = l?.expirationMs ?: return false
            if (e.label != "Driver's license") return false
            return normNumber(e.ref) == normNumber(l.number) &&
                Instant.ofEpochMilli(e.dateMs).atZone(zone).toLocalDate() == Instant.ofEpochMilli(ms).atZone(zone).toLocalDate()
        }

        /** The edit form's fields as a license; a message when something is wrong. [old] keeps the time of day of an unchanged date. */
        fun parse(p: Parameters, zone: ZoneId, old: GarageLicense?, now: Long = System.currentTimeMillis()): Pair<GarageLicense?, String?> {
            val number = p["number"].orEmpty().trim().take(100)
            val state = p["state"].orEmpty().trim().take(100)
            val notes = p["notes"].orEmpty().replace("\r\n", "\n").trim().take(5_000)
            val rawDate = p["expiration"].orEmpty().trim()
            val expiration = if (rawDate.isEmpty()) null else {
                val d = runCatching { LocalDate.parse(rawDate) }.getOrNull() ?: return null to "Expires: pick a date."
                val oldMs = old?.expirationMs
                if (oldMs != null && Instant.ofEpochMilli(oldMs).atZone(zone).toLocalDate() == d) oldMs
                else d.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
            }
            return GarageLicense(number, state, expiration, notes, now) to null
        }

        fun dateValue(ms: Long?, zone: ZoneId): String = ms?.takeIf { it > 0 }?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate().toString() }.orEmpty()
    }
}

/** GET/POST /g/{gid}/license: the garage's driver's license form (garage:editor, like other garage edits). */
fun Route.garageLicenseRoutes() {
    routeClass(RouteClass.GARAGE_EDITOR) {
        get("/license") {
            val g = call.garage(Role.EDITOR) ?: return@get
            call.respondHtml { garageLicensePage(g.session, g.ctx.state.driversLicense(), g.units(), null, null) }
        }

        post("/license") {
            val g = call.garage(Role.EDITOR) ?: return@post
            val s = g.session
            val p = call.receiveParameters()
            if (!call.checkCsrf(s, p["csrf"])) return@post
            val store = g.ctx.state
            val units = g.units()
            val old = store.driversLicense()
            val (license, error) = GarageLicense.parse(p, units.zone, old)
            if (error != null || license == null) {
                return@post call.respondHtml(io.ktor.http.HttpStatusCode.BadRequest) { garageLicensePage(s, old, units, error, p) }
            }
            store.putDriversLicense(license)
            store.addActivity(if (license.isEmpty) "drivers_license_removed" else "drivers_license_saved", s.userId, null)
            val msg = if (license.isEmpty) "Driver's license removed." else "Driver's license saved."
            call.respondRedirect(s.g("/?msg=") + enc(msg) + "#drivers-license")
        }
    }
}

fun HTML.garageLicensePage(s: UserSession, l: GarageLicense?, units: Units, error: String?, posted: Parameters?) = page("Driver's license", s, Nav.VEHICLES) {
    a(garageHref("/"), classes = "crumb state") { icon("arrow-left", "icon sm"); +"Back" }
    section("hero compact") {
        div("hero-text") {
            h1 { +(if (l == null) "Add your driver's license" else "Edit your driver's license") }
            p { +"Saved for this garage on the server only. You can copy it into a new vehicle when you add one; existing vehicles keep their own." }
        }
    }
    errorBanner(error)
    section("card") {
        form(action = garageHref("/license"), method = FormMethod.post, classes = "stack edit-form") {
            hiddenInput(name = "csrf") { value = s.csrf }
            fieldSet("form-group") {
                div("form-grid") {
                    fun shown(name: String, stored: String) = posted?.get(name) ?: stored
                    label("field") {
                        span("field-label") { +"Number" }
                        input(InputType.text, name = "number") { value = shown("number", l?.number.orEmpty()); attributes["maxlength"] = "100"; attributes["autocomplete"] = "off" }
                    }
                    label("field") {
                        span("field-label") { +"State" }
                        input(InputType.text, name = "state") { value = shown("state", l?.state.orEmpty()); attributes["maxlength"] = "100" }
                    }
                    label("field") {
                        span("field-label") { +"Expires" }
                        input(InputType.date, name = "expiration") { value = shown("expiration", GarageLicense.dateValue(l?.expirationMs, units.zone)) }
                    }
                    label("field wide") {
                        span("field-label") { +"Notes" }
                        textArea(rows = "3") { name = "notes"; attributes["maxlength"] = "5000"; +shown("notes", l?.notes.orEmpty()) }
                    }
                }
            }
            p("muted small") { +"To remove it, clear every field and save." }
            div("form-actions") {
                button(classes = "btn filled") { type = ButtonType.submit; icon("check", "icon sm"); +"Save" }
                a(garageHref("/"), classes = "btn outlined") { +"Cancel" }
            }
        }
    }
}

/** The dashboard's Driver's license card: the license, or an empty state with Add for editors (hidden for viewers when empty). */
internal fun FlowContent.garageLicenseCard(l: GarageLicense?, units: Units, editable: Boolean) {
    if (l == null && !editable) return
    h2("section-title") { attributes["id"] = "drivers-license"; +"Driver's license" }
    section("card doc license-card") {
        if (l == null) {
            emptyState("user", "No driver's license saved", "Save yours once here, then copy it into vehicles you add.", compact = true)
            div("form-actions") { a(garageHref("/license"), classes = "btn tonal sm") { icon("plus", "icon sm"); +"Add driver's license" } }
            return@section
        }
        div("card-head") {
            h2 { icon("user"); +" Your driver's license" }
            if (editable) a(garageHref("/license"), classes = "btn outlined sm") { icon("edit", "icon sm"); +"Edit" }
        }
        facts(listOf("Number" to l.number, "State" to l.state, dateFact("Expires", l.expirationMs, units), "Notes" to l.notes))
        p("muted small") { strong { +"Server only: " }; +"not synced to phones. Copy it into a new vehicle with \u201cUse my driver's license\u201d on the Add vehicle form." }
    }
}
