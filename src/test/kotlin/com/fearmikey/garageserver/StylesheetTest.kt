package com.fearmikey.garageserver

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Catches an unclosed block in app.css: everything after it silently stops applying. */
class StylesheetTest {
    private val css = checkNotNull(javaClass.getResource("/static/app.css")).readText()

    @Test
    fun bracesBalanceAndNeverGoNegative() {
        // Strip comments and strings so braces inside them don't count.
        val code = css.replace(Regex("""/\*[\s\S]*?\*/"""), "").replace(Regex(""""[^"\n]*"|'[^'\n]*'"""), "\"\"")
        var depth = 0
        var line = 1
        for (ch in code) {
            when (ch) {
                '\n' -> line++
                '{' -> depth++
                '}' -> { depth--; assertTrue(depth >= 0, "extra '}' near line $line") }
            }
        }
        assertEquals(0, depth, "app.css has $depth unclosed '{' block(s)")
    }

    @Test
    fun footerLinksAndReportStylesAreTopLevel() {
        val code = css.replace(Regex("""/\*[\s\S]*?\*/"""), "")
        for (selector in listOf(".foot-links {", ".report-options {")) {
            val at = code.indexOf(selector)
            assertTrue(at >= 0, "$selector missing")
            val depth = code.substring(0, at).count { it == '{' } - code.substring(0, at).count { it == '}' }
            assertEquals(0, depth, "$selector is nested inside another block")
        }
    }
}
