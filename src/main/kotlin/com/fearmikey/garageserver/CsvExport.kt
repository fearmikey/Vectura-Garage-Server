package com.fearmikey.garageserver

import java.util.Locale

/**
 * Cell formatting for the CSV exports (`/g/<gid>/export/<kind>.csv`): readable in a spreadsheet
 * without cleanup. Odometers are whole numbers, money has two decimals, category names read like
 * on the pages ("Tire rotation", not TIRE_ROTATION), and a missing cost is an empty cell, like the
 * "–" on the pages and the blank in the PDF report (never 0.00). Every money row also names its
 * currency in a `currency` column.
 */
object CsvExport {
    /** 47000.0 -> "47000"; no reading -> "". */
    fun odometer(miles: Double): String = if (miles > 0) Math.round(miles).toString() else ""

    /** 61.5 -> "61.50"; no cost -> "". */
    fun money(x: Double?): String = if (x != null && x > 0) "%.2f".format(Locale.US, x) else ""

    /** A quantity with [decimals] places (gallons 3, kWh 2); none -> "". */
    fun amount(x: Double, decimals: Int): String = if (x > 0) "%.${decimals}f".format(Locale.US, x) else ""

    /** A Garage enum name as the pages show it (the app's maintenance category names first); blank stays blank. */
    fun category(c: String): String = when {
        c.isBlank() -> ""
        else -> CustomTasks.categoryLabel(c).takeIf { it != c } ?: categoryLabel(c)
    }

    fun yesNo(b: Boolean): String = if (b) "yes" else "no"
}
