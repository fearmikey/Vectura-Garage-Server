package com.fearmikey.garageserver

import kotlinx.html.html
import kotlinx.html.stream.createHTML
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The shown version comes from build.gradle.kts, so it can't fall behind a release again (issue #43). */
class ServerVersionTest {
    private fun gradleVersion(): String =
        Regex("""(?m)^version = "([^"]+)"""").find(File("build.gradle.kts").readText())!!.groupValues[1]

    @Test
    fun serverVersionIsTheGradleProjectVersion() {
        assertEquals(gradleVersion(), SERVER_VERSION)
    }

    @Test
    fun serverVersionMatchesThePackagedAppVersion() {
        val appVersion = Regex("""(?m)^app_version: (\S+)""")
            .find(File("packaging/truenas/vectura-garage-server/app.yaml").readText())!!.groupValues[1]
        assertEquals(appVersion, SERVER_VERSION, "bump build.gradle.kts and the packaging metadata together")
    }

    @Test
    fun loginPageFooterShowsTheVersion() {
        val html = createHTML().html { loginPage(null) }
        assertTrue("Vectura Garage Server $SERVER_VERSION" in html.substringAfter("<footer"), html)
    }
}
