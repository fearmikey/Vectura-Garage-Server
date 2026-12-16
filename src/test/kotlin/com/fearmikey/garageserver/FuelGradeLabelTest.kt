package com.fearmikey.garageserver

import kotlin.test.Test
import kotlin.test.assertEquals

/** Fuel grade labels on the fuel tab: preset names (as the app stores them) and imported display names. */
class FuelGradeLabelTest {
    @Test
    fun presetNamesShowTheirLabel() {
        assertEquals("Premium", fuelGradeLabel("PREMIUM"))
        assertEquals("Mid-grade", fuelGradeLabel("MIDGRADE"))
        assertEquals("E85", fuelGradeLabel("E85"))
    }

    @Test
    fun displayNamesAndOtherCasesMatchThePreset() {
        assertEquals("Premium", fuelGradeLabel("Premium"))
        assertEquals("Premium", fuelGradeLabel(" premium "))
        assertEquals("Mid-grade", fuelGradeLabel("mid-grade"))
        assertEquals("Diesel", fuelGradeLabel("diesel"))
    }

    @Test
    fun customTextIsShownAsItIs() {
        assertEquals("98 RON", fuelGradeLabel("98 RON"))
        assertEquals("E10", fuelGradeLabel("E10"))
    }

    @Test
    fun formOffersEveryAppPreset() {
        assertEquals(listOf("REGULAR", "MIDGRADE", "PREMIUM", "DIESEL", "E85"), FUEL_GRADE_PRESETS.map { it.first })
    }
}
