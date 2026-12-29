package com.fearmikey.garageserver

import org.slf4j.LoggerFactory

private val log = LoggerFactory.getLogger("GarageServer")

/** GARAGE_ADMIN_USER and GARAGE_ADMIN_PASSWORD. Not a data class, so the password never ends up in a toString(). */
class FirstAccountEnv(val username: String?, val password: String?) {
    /** Why these can't make an account, in words for the setup page; null when they can. Never contains the password. */
    fun problem(): String? = when {
        username == null -> "The admin username is missing."
        password == null -> "The admin password is missing."
        !Usernames.valid(username) -> Usernames.RULE
        else -> pwError(password, password)
    }
}

/**
 * The first account from the app's install settings, so NAS users don't need the setup link in the log.
 * Only looked at while the server has no account: with one, these settings change nothing.
 */
object FirstAccount {
    /** Set to the user id until that account first signs in: that sign-in shows the recovery codes, like /setup does. */
    const val PENDING = "first_sign_in"

    /** Makes the account when the server has none and [env] is usable. True when it did. */
    fun createIfNeeded(instance: InstanceStore, env: FirstAccountEnv?): Boolean {
        if (env == null || instance.hasUser()) return false
        env.problem()?.let {
            log.warn("GARAGE_ADMIN_USER and GARAGE_ADMIN_PASSWORD were not used: {}", it)
            return false
        }
        val name = env.username!!
        val (uid, gid) = instance.createAccount(name, env.password!!, isAdmin = true)
        instance.setSetting(PENDING, uid.toString())
        instance.setSetting("setup_token", null)
        instance.audit("account_created", uid, name, gid, name, "install settings")
        log.info("Created the first account, {}, from GARAGE_ADMIN_USER. Sign in with it.", name)
        return true
    }

    /** True once: on the first sign-in of the account made by [createIfNeeded]. */
    fun takeFirstSignIn(instance: InstanceStore, userId: Long): Boolean {
        if (instance.setting(PENDING) != userId.toString()) return false
        instance.setSetting(PENDING, null)
        return true
    }
}
