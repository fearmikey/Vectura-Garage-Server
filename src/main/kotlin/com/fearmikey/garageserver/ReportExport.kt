package com.fearmikey.garageserver

import io.ktor.http.Parameters
import java.awt.Color
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Locale
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam

/*
 * The service report's export options, ported from the Garage app's seller report screen
 * (ui/maintenance/export/MaintenanceExportScreen.kt and MaintenanceExportViewModel.kt, strings in
 * strings_export.xml): the four "Included sections" switches with the app's defaults, the
 * per-campaign Open / Serviced checklist, and the summary preview. Pure functions, so the options
 * page (ReportExportPage.kt) and the PDF (ServiceReport.kt) read the same choices.
 */

/** One campaign the report can show, with the status saved in Vectura Garage (null when none is saved). */
data class ReportRecall(
    val campaignNumber: String,
    /** NHTSA's component, or null for a campaign known only from what Garage saved. */
    val component: String?,
    val summary: String,
    /** OPEN, SERVICED or DOES_NOT_AFFECT from recall_campaign_states; null when nothing is saved. */
    val savedState: String?,
    /** True when NHTSA listed it in this lookup. */
    val fromNhtsa: Boolean,
)

/** Where the report's recall list came from. */
enum class RecallSource {
    /** NHTSA answered (online lookups on): the app's list, so the app's "verified" banner applies. */
    NHTSA,
    /** Only the statuses saved in Vectura Garage: lookups off, NHTSA unreachable, or no year/make/model. */
    SAVED,
}

data class RecallSet(
    val recalls: List<ReportRecall>,
    val source: RecallSource,
    /** Why the list is only the saved statuses (null when NHTSA answered). */
    val note: String? = null,
) {
    /** The app's initial checklist: every campaign whose saved state is OPEN, or that has none. */
    val defaultOpen: Set<String> get() = recalls.filter { (it.savedState ?: "OPEN") == "OPEN" }.map { it.campaignNumber }.toSet()
    val verified: Boolean get() = source == RecallSource.NHTSA
    /** Campaigns NHTSA listed (the app's "campaigns checked"). */
    val checkedCount: Int get() = recalls.count { it.fromNhtsa }
}

/** What the person chose on the options page (or the app's defaults). */
data class ReportChoices(
    val options: ServiceReport.Options,
    /** Campaign numbers marked "Open / Unaddressed" for this report. */
    val open: Set<String>,
)

object ReportExport {
    /** Marks a submitted options form: unchecked boxes send nothing, so their absence then means off. */
    const val FORM_MARKER = "opts"
    const val ALL = "all"

    /**
     * The saved statuses merged onto NHTSA's list like the app's MaintenanceExportViewModel.fetchRecalls
     * (open first), plus saved campaigns NHTSA didn't list. Without an NHTSA answer the list is the
     * saved statuses alone; no lookup ever happens here.
     */
    fun recallSet(saved: Map<String, String>, lookup: RecallLookup): RecallSet {
        val clean = saved.filterValues { it in Nhtsa.RECALL_STATES }
        fun savedOnly(note: String?) = RecallSet(
            clean.entries.sortedWith(compareBy({ it.value != "OPEN" }, { it.key })).map { ReportRecall(it.key, null, "", it.value, false) },
            RecallSource.SAVED, note,
        )
        return when (lookup) {
            is RecallLookup.Found -> {
                val (merged, others) = Nhtsa.merge(lookup.recalls, clean)
                val listed = merged.map { ReportRecall(it.recall.campaignNumber, it.recall.component, it.recall.summary, clean[it.recall.campaignNumber], true) }
                val extra = others.entries.sortedWith(compareBy({ it.value != "OPEN" }, { it.key })).map { ReportRecall(it.key, null, "", it.value, false) }
                RecallSet(listed + extra, RecallSource.NHTSA)
            }
            RecallLookup.Off, RecallLookup.NotLoaded -> savedOnly(OFF_NOTE)
            RecallLookup.MissingInfo -> savedOnly("Add this vehicle's year, make and model to check NHTSA. The list below is the statuses saved in Vectura Garage.")
            is RecallLookup.Failed -> savedOnly("${lookup.message} The list below is the statuses saved in Vectura Garage.")
        }
    }

    const val OFF_NOTE = "Online lookups are off, so this list is the statuses saved in Vectura Garage, not checked against NHTSA. Turn on Settings › Server › Online lookups for the app's NHTSA verification."

    /**
     * The choices in [q]. A submitted form (with [FORM_MARKER]) reads each box; the plain link keeps
     * the old query (`?fuel=1`, `mods=0` ...) and the app's defaults: mods, parts and recalls on, fuel
     * off, and the campaigns saved as open checked. "All Serviced" / "All Open" set every campaign.
     */
    fun choices(q: Parameters, recalls: RecallSet): ReportChoices {
        val all = recalls.recalls.map { it.campaignNumber }
        if (q[FORM_MARKER] == null) {
            val o = ServiceReport.Options(includeMods = q["mods"] != "0", includeParts = q["parts"] != "0", includeRecalls = q["recalls"] != "0", includeFuel = q["fuel"] == "1")
            return ReportChoices(o, recalls.defaultOpen)
        }
        val o = ServiceReport.Options(includeMods = q["mods"] == "1", includeParts = q["parts"] == "1", includeRecalls = q["recalls"] == "1", includeFuel = q["fuel"] == "1")
        val open = when (q[ALL]) {
            "serviced" -> emptySet()
            "open" -> all.toSet()
            else -> q.getAll("open").orEmpty().toSet().intersect(all.toSet())
        }
        return ReportChoices(o, open)
    }

    /** The query string for [c] (the options page's links back to itself and the PDF). */
    fun query(c: ReportChoices): String = buildList {
        add("$FORM_MARKER=1")
        if (c.options.includeMods) add("mods=1")
        if (c.options.includeParts) add("parts=1")
        if (c.options.includeRecalls) add("recalls=1")
        if (c.options.includeFuel) add("fuel=1")
        for (n in c.open.sorted()) add("open=${enc(n)}")
    }.joinToString("&")

    /** The app's "Safety Recall Status:" line in the summary preview (export_clear_serviced, export_clear, export_open_total). */
    fun statusLine(recalls: RecallSet, open: Set<String>): String {
        val openCount = recalls.recalls.count { it.campaignNumber in open }
        return when {
            openCount == 0 && recalls.recalls.isNotEmpty() -> "Clear (0 Open / ${recalls.recalls.size} Serviced)"
            openCount == 0 -> "Clear (0 Open)"
            else -> "$openCount Open / ${recalls.recalls.size} Total"
        }
    }

    /** The summary preview rows (label to value), as the app's "REPORT SUMMARY PREVIEW" card lists them. */
    fun preview(data: ServiceReport.Data, c: ReportChoices, recalls: RecallSet, units: Units): List<Pair<String, String>> = buildList {
        val maint = data.service.sumOf { it.cost }
        val mods = data.mods.sumOf { (it["cost"] as? Number)?.toDouble() ?: 0.0 }
        val modCost = if (c.options.includeMods) mods else 0.0
        add("Total Care Investment:" to units.money(maint + modCost))
        add("Service Records:" to "${data.service.size} logged")
        if (c.options.includeMods && data.mods.isNotEmpty()) {
            val n = data.mods.size
            add("Upgrades & Modifications:" to "$n item${if (n == 1) "" else "s"} (${units.money(mods)})")
        }
        if (c.options.includeRecalls) add("Safety Recall Status:" to statusLine(recalls, c.open))
    }

    /** The app's chip for a saved status (strings recalls_state_*). */
    fun savedLabel(state: String?): String = when (state) {
        "SERVICED" -> "Serviced / Completed"
        "DOES_NOT_AFFECT" -> "Does Not Affect Vehicle"
        "OPEN" -> "Open"
        else -> "No status saved"
    }

    /** Saved statuses for [vehicleId] (campaign -> state), as the Recalls tab reads them. */
    fun savedStates(d: GarageData, vehicleId: Long): Map<String, String> =
        d.rows("recall_campaign_states", vehicleId, "ORDER BY campaignNumber").mapNotNull { r ->
            val n = (r["campaignNumber"] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            n to ((r["state"] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: "OPEN")
        }.toMap()
}

/**
 * The vehicle photo for the report's overview card, like the app's (which draws the cover photo
 * scaled into a 130 x 88 pt frame). Decoded and re-encoded as a small RGB JPEG so a 4000 px phone
 * photo doesn't make a multi-megabyte PDF; anything ImageIO can't read is left out, as the app does.
 */
object ReportPhoto {
    /** Pixels for the 130 x 88 pt frame at about 3x. */
    const val MAX_W = 390
    const val MAX_H = 264

    fun load(bytes: ByteArray?): PdfWriter.Jpeg? {
        bytes ?: return null
        System.setProperty("java.awt.headless", "true")
        return runCatching {
            val src = ImageIO.read(ByteArrayInputStream(bytes)) ?: return null
            val scale = minOf(1.0, MAX_W.toDouble() / src.width, MAX_H.toDouble() / src.height)
            val w = maxOf(1, (src.width * scale).toInt())
            val h = maxOf(1, (src.height * scale).toInt())
            val dst = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
            val g = dst.createGraphics()
            try {
                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
                g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
                g.color = Color.WHITE
                g.fillRect(0, 0, w, h)
                g.drawImage(src, 0, 0, w, h, null)
            } finally {
                g.dispose()
            }
            val out = ByteArrayOutputStream()
            val writer = ImageIO.getImageWritersByFormatName("jpg").next()
            try {
                ImageIO.createImageOutputStream(out).use { ios ->
                    writer.output = ios
                    val param = writer.defaultWriteParam.apply { compressionMode = ImageWriteParam.MODE_EXPLICIT; compressionQuality = 0.85f }
                    writer.write(null, IIOImage(dst, null, null), param)
                }
            } finally {
                writer.dispose()
            }
            PdfWriter.Jpeg(out.toByteArray(), w, h)
        }.getOrNull()
    }

    internal fun extOk(name: String) = name.substringAfterLast('.', "").lowercase(Locale.US) in setOf("jpg", "jpeg", "png", "gif", "bmp")
}
