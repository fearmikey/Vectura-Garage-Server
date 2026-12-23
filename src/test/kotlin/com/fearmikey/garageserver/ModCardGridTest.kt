package com.fearmikey.garageserver

import kotlinx.html.div
import kotlinx.html.stream.createHTML
import java.io.File
import java.nio.file.Files
import java.sql.DriverManager
import java.time.ZoneId
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Mods tab cards: one aligned grid whatever the photos, description length or product link. */
class ModCardGridTest {
    private val dir = Files.createTempDirectory("garage-mod-grid-test").toFile()
    private val units = Units(metric = false, currency = "$", zone = ZoneId.of("UTC"))

    @AfterTest
    fun cleanup() { dir.deleteRecursively() }

    private val long = "Tacoma license plate light DIR (disable in reverse). Turns the license plate lights off in reverse so the backup camera doesn't get washed out at night."

    private fun html(): String {
        val snap = File(dir, "snap").apply { mkdirs() }
        val db = File(snap, Ingestor.DB_NAME)
        Fixtures.database(db, 47)
        DriverManager.getConnection("jdbc:sqlite:${db.path}").use { c ->
            c.prepareStatement(
                "INSERT INTO modification_records(vehicleId,title,category,description,date,cost,productUrl,imageUri,imageUri2,imageUri3,imageUri4,imageUri5,imageUri6) VALUES(1,?,?,?,?,?,?,?,?,?,?,?,?)",
            ).use { ps ->
                var date = 1_735_689_600_000L // newest first, in insertion order
                fun add(title: String, desc: String, url: String, vararg photos: String) {
                    val p = photos.toList() + List(6 - photos.size) { "" }
                    date -= 86_400_000L
                    listOf(title, "LIGHTING", desc, date, 50.0, url, *p.toTypedArray()).forEachIndexed { i, v -> ps.setObject(i + 1, v) }
                    ps.executeUpdate()
                }
                add("Six photos", long, "https://example.com/p", "c.jpg", "e1.jpg", "e2.jpg", "e3.jpg", "e4.jpg", "e5.jpg")
                add("Cover and one", "Short one", "", "c2.jpg", "f1.jpg")
                add("Cover and four", "Four extra", "", "c3.jpg", "g1.jpg", "g2.jpg", "g3.jpg", "g4.jpg")
            }
        }
        return GarageData(snap).use { d -> createHTML().div { modsTab(d, d.vehicle(1)!!, units) } }
    }

    @Test
    fun cardsSitInOneGridWithAPlaceholderForMissingCovers() {
        val page = html()
        assertTrue("class=\"mod-cards\"" in page, page)
        assertFalse("mod-grid" in page, "the Mods tab no longer uses the balanced-column layout")
        assertEquals(4, Regex("class=\"card mod\"").findAll(page).count())
        // The fixture's Leveling kit has no photo: a same-size placeholder keeps the row aligned.
        assertEquals(1, Regex("class=\"mod-cover empty\"").findAll(page).count())
        assertEquals(3, Regex("class=\"mod-cover\" ").findAll(page).count())
    }

    @Test
    fun longDescriptionsFoldIntoANativeMoreToggleAndShortOnesDoNot() {
        val page = html()
        assertEquals(1, Regex("<details class=\"mod-desc-more\">").findAll(page).count(), page)
        assertTrue("<p class=\"record-desc mod-desc pre\">Short one</p>" in page, page)
        // The full text is still in the page (clamped by CSS only).
        assertTrue(long.replace("'", "&#39;") in page || long in page, page)
    }

    @Test
    fun extraPhotosShowAsOneStripWithAPlusTileForTheRest() {
        val page = html()
        assertEquals(3, Regex("class=\"mod-strip\"").findAll(page).count())
        // Five extras: three thumbnails, then "+2" opening e4 and e5.
        val six = page.substringAfter("Six photos").substringBefore("Cover and one")
        assertTrue("+2" in six && "Show 2 more photos" in six, six)
        assertEquals(listOf("e1.jpg", "e2.jpg", "e3.jpg"), Regex("href=\"/files/(e\\d\\.jpg)\"").findAll(six.substringBefore("mod-strip-more")).map { it.groupValues[1] }.toList())
        assertTrue("/files/e4.jpg" in six.substringAfter("mod-strip-rest") && "/files/e5.jpg" in six.substringAfter("mod-strip-rest"), six)
        // Exactly four extras fit without a "+N" tile.
        val four = page.substringAfter("Cover and four").substringBefore("Leveling kit")
        assertFalse("mod-strip-more" in four, four)
        assertEquals(4, Regex("class=\"thumb mod-thumb\"").findAll(four).count())
        // The product link sits in the bottom row of the card.
        assertTrue("https://example.com/p" in six.substringAfter("class=\"mod-actions\""), six)
        assertTrue(six.indexOf("class=\"mod-strip\"") < six.indexOf("class=\"mod-actions\""), "photos first, then the link row")
    }
}
