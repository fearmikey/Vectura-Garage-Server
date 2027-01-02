package com.fearmikey.garageserver

import kotlinx.html.div
import kotlinx.html.stream.createHTML
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The app's spec groups and subgroups on the Specs tab (Vectura Garage#168). */
class SpecGroupsTest {
    private fun rows(json: String) = labelValuesRows(JsonPrimitive(json))

    @Test
    fun sectionsFollowTheAppsOrder() {
        val sections = SpecGroups.sections(rows("""[
            {"label":"Note","value":"x"},
            {"label":"Dash","value":"LCD","group":"custom:Extras"},
            {"label":"Gear 1","value":"25","group":"engine","subgroup":"Unlocked"},
            {"label":"Controller","value":"48 V","group":"electrical"},
            {"label":"Power","value":"500","group":"engine"},
            {"label":"Lock","value":"U","group":"custom:engine"},
            {"label":"Year","value":"2024","group":"manufacturing"},
            {"label":"Future","value":"y","group":"cooling"},
            {"label":"Empty","value":"","group":"body"}]"""))
        assertEquals(listOf("Engine & Drivetrain", "Electrical system", "Manufacturing", "Extras", "engine", "Other specs"), sections.map { it.title })
        // Rows without a subgroup come first, whatever their stored position.
        assertEquals(listOf(null to listOf("Power" to "500"), "Unlocked" to listOf("Gear 1" to "25")), sections[0].blocks)
        assertEquals(listOf("Note" to "x", "Future" to "y"), sections.last().blocks.single().second)
    }

    @Test
    fun ungroupedListsShowNoHeadingsAndOddJsonIsIgnored() {
        assertEquals(emptyMap(), SpecGroups.headings(rows("""[{"label":"A","value":"1"},{"label":"B","value":"2","group":" "}]""")))
        assertEquals("A: 1\nB: 2", labelValuesText(JsonPrimitive("""[{"label":"A","value":"1"},{"label":"B","value":"2"}]""")))
        assertEquals(emptyList(), rows("not json"))
        assertEquals("Other specs", SpecGroups.sections(rows("""[{"label":"A","value":"{1}","group":5,"subgroup":["x"]}]""")).single().title)
    }

    @Test
    fun namesAreEscaped() {
        val html = createHTML().div {
            for (s in SpecGroups.sections(rows("""[{"label":"A","value":"1","group":"custom:<b>x</b>"}]"""))) +s.title
        }
        assertTrue("&lt;b&gt;x" in html, html)
    }
}
