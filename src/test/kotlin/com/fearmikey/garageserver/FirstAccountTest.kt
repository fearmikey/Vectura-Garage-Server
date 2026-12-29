package com.fearmikey.garageserver

import io.ktor.client.HttpClient
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.parameters
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The first account from GARAGE_ADMIN_USER / GARAGE_ADMIN_PASSWORD (FirstAccount.kt). */
class FirstAccountTest {
    private val dir = Files.createTempDirectory("garage-first-account-test").toFile()
    private val base = Config(File(dir, "data"), null, BACKUP_FILE_NAME, 18099, 3, 50L * 1024 * 1024, false, null)
    private val pw = "a-long-password!"
    private fun with(user: String?, pass: String?) = base.copy(firstAccount = FirstAccountEnv(user, pass))

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    private fun ApplicationTestBuilder.browser(): HttpClient = createClient { install(HttpCookies); followRedirects = false }

    private suspend fun HttpClient.login(user: String, pass: String) =
        submitForm("/login", parameters { append("username", user); append("password", pass) })

    private fun <T> store(block: (InstanceStore) -> T): T {
        val s = InstanceStore(base.serverDb)
        return try { block(s) } finally { s.close() }
    }

    @Test
    fun installSettingsMakeTheAccountAndTheFirstSignInShowsRecoveryCodes() {
        testApplication {
            application { garageServer(with("mike", pw)) }
            val b = browser()
            assertEquals("/login", b.get("/setup").headers["Location"])
            assertEquals(HttpStatusCode.OK, b.get("/login").status)
            assertEquals(HttpStatusCode.Unauthorized, b.login("mike", "not-the-password").status)
            assertEquals("/account/recovery-codes?next=setup", b.login("mike", pw).headers["Location"])
            val page = b.get("/account/recovery-codes?next=setup").bodyAsText()
            assertEquals(10, Regex("<code>[0-9a-z-]{19}</code>").findAll(page).count())
            // Only once: the next sign-in goes straight in.
            assertEquals("/", browser().login("mike", pw).headers["Location"])
        }
        store {
            assertEquals(listOf("mike" to true), it.users().map { u -> u.username to u.isAdmin })
            assertNull(it.setting("setup_token"))
            assertTrue("account_created" in it.auditActions())
        }
    }

    @Test
    fun serverSetUpWithTheLogLinkIgnoresInstallSettingsAddedLater() {
        testApplication {
            application { garageServer(base) }
            val b = browser()
            b.get("/")
            val token = store { it.setting("setup_token")!! }
            b.submitForm("/setup", parameters { append("token", token); append("username", "mike"); append("password", pw); append("password2", pw) })
        }
        // Another name, then the same name with another password.
        for (config in listOf(with("someone", "another-long-password"), with("mike", "another-long-password"))) testApplication {
            application { garageServer(config) }
            assertEquals("/", browser().login("mike", pw).headers["Location"])
            assertEquals(HttpStatusCode.Unauthorized, browser().login(config.firstAccount!!.username!!, "another-long-password").status)
        }
        store { assertEquals(listOf("mike"), it.users().map { u -> u.username }) }
    }

    @Test
    fun unfinishedSetupCanBeFinishedWithInstallSettings() {
        testApplication {
            application { garageServer(base) }
            browser().get("/")
        }
        val token = store { it.setting("setup_token")!! }
        testApplication {
            application { garageServer(with("mike", pw)) }
            assertEquals("/login", browser().get("/setup?token=$token").headers["Location"])
            assertEquals("/account/recovery-codes?next=setup", browser().login("mike", pw).headers["Location"])
        }
    }

    @Test
    fun unusableInstallSettingsAreExplainedAndTheLinkStillWorks() {
        val cases = listOf(with("mike", "tooshort") to "at least 12 characters", with("a b", pw) to "Username: 3 to 32", with("mike", null) to "password is missing", with(null, pw) to "username is missing")
        for ((config, expected) in cases) testApplication {
            application { garageServer(config) }
            val b = browser()
            val html = b.get("/setup").bodyAsText()
            assertTrue("weren't used" in html && expected in html, html)
            assertFalse("tooshort" in html || pw in html, "never shows the password")
            val token = store { it.setting("setup_token")!! }
            assertTrue("Create account" in b.get("/setup?token=$token").bodyAsText())
        }
        store { assertFalse(it.hasUser()) }
    }

    @Test
    fun passwordIsUsedAsTypedAndKeptOutOfToString() {
        val c = Config.fromEnv(mapOf("GARAGE_ADMIN_USER" to " mike ", "GARAGE_ADMIN_PASSWORD" to " pass\$word with spaces "))
        assertEquals("mike", c.firstAccount!!.username)
        assertEquals(" pass\$word with spaces ", c.firstAccount.password)
        assertFalse("with spaces" in c.toString())
    }
}
