package com.fearmikey.garageserver

import java.io.File
import java.sql.Connection
import java.sql.DriverManager

/** Roles in a garage, lowest first (docs/MULTI-USER-DESIGN.md section 4.1). */
enum class Role(val wire: String) {
    VIEWER("viewer"), EDITOR("editor"), OWNER("owner");

    companion object {
        fun of(s: String?): Role? = entries.firstOrNull { it.wire == s }
    }
}

data class User(val id: Long, val username: String, val isAdmin: Boolean, val status: String, val sessionsValidAfter: Long) {
    val active: Boolean get() = status == "active"
}

data class Garage(val id: Long, val kind: String, val name: String, val status: String) {
    val active: Boolean get() = status == "active"
}

data class Membership(val garageId: Long, val userId: Long, val role: Role, val status: String) {
    val active: Boolean get() = status == "active"
}

/** [allGarages]: it also syncs the household garages its owner is in (`scope = all`), not only the garage it is bound to. */
data class AppPassword(val id: Long, val label: String, val createdMs: Long, val lastUsedMs: Long?, val allGarages: Boolean = false)

/**
 * What an app password unlocks: one user and the garage it is bound to (section 8). With [allGarages]
 * (section 15) the sync API also takes `X-Garage-Id` for any garage that user is in.
 */
data class AppPasswordBinding(val userId: Long, val garageId: Long, val id: Long = 0, val allGarages: Boolean = false)

/**
 * The instance tables in `server.db` (section 6.2). [ensure] creates what is missing and adds the
 * new columns to the tables an older version made (`users`, `app_passwords`, `recovery_codes`,
 * `push_subscriptions`), so it is safe on a new install and as migration step 4. It never writes
 * `meta.layout_version`: only [LayoutMigration] does.
 */
object InstanceSchema {
    const val LAYOUT_VERSION = 2

    fun ensure(conn: Connection) {
        conn.createStatement().use { st ->
            st.executeUpdate("CREATE TABLE IF NOT EXISTS meta(k TEXT PRIMARY KEY, v TEXT NOT NULL)")
            st.executeUpdate("CREATE TABLE IF NOT EXISTS settings(key TEXT PRIMARY KEY, value TEXT NOT NULL)")
            st.executeUpdate("CREATE TABLE IF NOT EXISTS users(id INTEGER PRIMARY KEY, username TEXT UNIQUE NOT NULL, pw_hash TEXT NOT NULL)")
            addColumn(conn, "users", "is_admin", "INTEGER NOT NULL DEFAULT 0")
            addColumn(conn, "users", "status", "TEXT NOT NULL DEFAULT 'active'")
            addColumn(conn, "users", "display_name", "TEXT")
            addColumn(conn, "users", "created", "INTEGER")
            addColumn(conn, "users", "last_login", "INTEGER")
            addColumn(conn, "users", "sessions_valid_after", "INTEGER NOT NULL DEFAULT 0")
            st.executeUpdate(
                "CREATE TABLE IF NOT EXISTS user_auth(user_id INTEGER PRIMARY KEY, totp_secret TEXT, totp_pending_secret TEXT, " +
                    "totp_last_step INTEGER, reset_token TEXT)",
            )
            st.executeUpdate("CREATE TABLE IF NOT EXISTS recovery_codes(id INTEGER PRIMARY KEY, hash TEXT NOT NULL, created INTEGER NOT NULL)")
            addColumn(conn, "recovery_codes", "user_id", "INTEGER NOT NULL DEFAULT 0")
            st.executeUpdate(
                "CREATE TABLE IF NOT EXISTS user_settings(user_id INTEGER NOT NULL, key TEXT NOT NULL, value TEXT NOT NULL, " +
                    "updated_at INTEGER NOT NULL, PRIMARY KEY(user_id, key))",
            )
            st.executeUpdate(
                "CREATE TABLE IF NOT EXISTS garages(id INTEGER PRIMARY KEY, kind TEXT NOT NULL, name TEXT NOT NULL, " +
                    "created INTEGER NOT NULL, created_by INTEGER, status TEXT NOT NULL DEFAULT 'active')",
            )
            st.executeUpdate(
                "CREATE TABLE IF NOT EXISTS memberships(garage_id INTEGER NOT NULL, user_id INTEGER NOT NULL, role TEXT NOT NULL, " +
                    "status TEXT NOT NULL DEFAULT 'active', notify INTEGER NOT NULL DEFAULT 1, created INTEGER NOT NULL, " +
                    "invited_by INTEGER, PRIMARY KEY(garage_id, user_id))",
            )
            st.executeUpdate(
                "CREATE TABLE IF NOT EXISTS app_passwords(id INTEGER PRIMARY KEY, label TEXT NOT NULL, " +
                    "hash TEXT NOT NULL, created INTEGER NOT NULL, last_used INTEGER)",
            )
            addColumn(conn, "app_passwords", "user_id", "INTEGER NOT NULL DEFAULT 0")
            addColumn(conn, "app_passwords", "garage_id", "INTEGER NOT NULL DEFAULT 0")
            addColumn(conn, "app_passwords", "scope", "TEXT NOT NULL DEFAULT 'garage'")
            // Which garages a `scope = all` app password synced by X-Garage-Id, and the ones an owner disconnected it from (section 15).
            st.executeUpdate(
                "CREATE TABLE IF NOT EXISTS app_password_garages(app_password_id INTEGER NOT NULL, garage_id INTEGER NOT NULL, " +
                    "last_used INTEGER, blocked INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(app_password_id, garage_id))",
            )
            st.executeUpdate(
                "CREATE TABLE IF NOT EXISTS invites(id INTEGER PRIMARY KEY, token_hash TEXT UNIQUE NOT NULL, created_by INTEGER NOT NULL, " +
                    "created INTEGER NOT NULL, expires INTEGER NOT NULL, username TEXT, is_admin INTEGER NOT NULL DEFAULT 0, " +
                    "garage_id INTEGER, garage_role TEXT, note TEXT, used_by INTEGER, used_at INTEGER, revoked_at INTEGER)",
            )
            // Settings › People › Create account: the display name the admin typed (docs/PEOPLE-DESIGN.md section 4).
            addColumn(conn, "invites", "display_name", "TEXT")
            st.executeUpdate(
                "CREATE TABLE IF NOT EXISTS notify_targets(id INTEGER PRIMARY KEY, user_id INTEGER NOT NULL, kind TEXT NOT NULL, " +
                    "enabled INTEGER NOT NULL DEFAULT 0, config TEXT NOT NULL DEFAULT '{}', last_at INTEGER, last_ok INTEGER, last_message TEXT)",
            )
            // One target per kind and user for now (the #16 pages edit one of each).
            st.executeUpdate("CREATE UNIQUE INDEX IF NOT EXISTS notify_targets_user_kind ON notify_targets(user_id, kind)")
            st.executeUpdate(
                "CREATE TABLE IF NOT EXISTS push_subscriptions(id INTEGER PRIMARY KEY, endpoint TEXT UNIQUE NOT NULL, " +
                    "p256dh TEXT NOT NULL, auth TEXT NOT NULL, label TEXT NOT NULL, created INTEGER NOT NULL, last_ok INTEGER, last_error TEXT)",
            )
            addColumn(conn, "push_subscriptions", "user_id", "INTEGER NOT NULL DEFAULT 0")
            // An older install's notified_alerts(item_key PK) is rebuilt by migration step 7; never here.
            st.executeUpdate(
                "CREATE TABLE IF NOT EXISTS notified_alerts(user_id INTEGER NOT NULL, garage_id INTEGER NOT NULL, item_key TEXT NOT NULL, " +
                    "status TEXT NOT NULL, notified_at INTEGER NOT NULL, PRIMARY KEY(user_id, garage_id, item_key))",
            )
            // OIDC sign-in (Oidc.kt, docs/OIDC.md): an identity is (issuer, subject), linked to one user; one per user and issuer.
            st.executeUpdate(
                "CREATE TABLE IF NOT EXISTS user_identities(id INTEGER PRIMARY KEY, user_id INTEGER NOT NULL, provider_id TEXT NOT NULL, " +
                    "issuer TEXT NOT NULL, subject TEXT NOT NULL, email TEXT, created INTEGER NOT NULL, last_login INTEGER, " +
                    "UNIQUE(issuer, subject), UNIQUE(user_id, issuer))",
            )
            st.executeUpdate(
                "CREATE TABLE IF NOT EXISTS audit(id INTEGER PRIMARY KEY, at INTEGER NOT NULL, actor_user INTEGER, actor_name TEXT, " +
                    "garage_id INTEGER, action TEXT NOT NULL, target TEXT, detail TEXT, ip TEXT)",
            )
            // Single sign-on identities of deleted accounts that may not make a new account (docs/PEOPLE-DESIGN.md section 6.3).
            st.executeUpdate("CREATE TABLE IF NOT EXISTS blocked_identities(issuer TEXT NOT NULL, subject TEXT NOT NULL, blocked_at INTEGER NOT NULL, PRIMARY KEY(issuer, subject))")
        }
    }

    fun columns(conn: Connection, table: String): Set<String> = conn.createStatement().use { st ->
        st.executeQuery("PRAGMA table_info($table)").use { rs -> buildSet { while (rs.next()) add(rs.getString("name")) } }
    }

    fun tableExists(conn: Connection, table: String): Boolean = conn.prepareStatement("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?").use { ps ->
        ps.setString(1, table); ps.executeQuery().use { it.next() }
    }

    private fun addColumn(conn: Connection, table: String, column: String, decl: String) {
        if (column !in columns(conn, table)) conn.createStatement().use { it.executeUpdate("ALTER TABLE $table ADD COLUMN $column $decl") }
    }

    /** `meta.layout_version`, or null for an install from before garages (or a new, empty file). */
    fun layoutVersion(conn: Connection): Int? {
        if (!tableExists(conn, "meta")) return null
        return conn.prepareStatement("SELECT v FROM meta WHERE k='layout_version'").use { ps -> ps.executeQuery().use { if (it.next()) it.getString(1).toIntOrNull() else null } }
    }

    fun open(file: File): Connection {
        file.parentFile?.mkdirs()
        return DriverManager.getConnection("jdbc:sqlite:${file.path}").also { c ->
            c.createStatement().use { st ->
                // `garage-server reset-password` writes from a second process while the server runs.
                st.executeUpdate("PRAGMA busy_timeout=5000")
                st.executeUpdate("PRAGMA journal_mode=WAL")
            }
        }
    }
}

/**
 * The instance database `server.db` (section 6.2): accounts, garages, memberships, app passwords,
 * server settings, personal settings and the audit log. Garage data never lives here.
 */
class InstanceStore(file: File) : AutoCloseable {
    private val conn: Connection = InstanceSchema.open(file).also { InstanceSchema.ensure(it) }

    override fun close() = conn.close()

    private inline fun <T> tx(block: () -> T): T {
        conn.autoCommit = false
        try {
            return block().also { conn.commit() }
        } catch (e: Exception) {
            conn.rollback(); throw e
        } finally {
            conn.autoCommit = true
        }
    }

    // ------------------------------------------------------------ meta and server settings

    @Synchronized
    fun meta(k: String): String? = conn.prepareStatement("SELECT v FROM meta WHERE k=?").use { ps ->
        ps.setString(1, k); ps.executeQuery().use { if (it.next()) it.getString(1) else null }
    }

    @Synchronized
    fun setMeta(k: String, v: String) {
        conn.prepareStatement("INSERT INTO meta(k,v) VALUES(?,?) ON CONFLICT(k) DO UPDATE SET v=excluded.v").use { it.setString(1, k); it.setString(2, v); it.executeUpdate() }
    }

    /** When the layout migration finished (ms); 0 on an install that started with garages. Session cookies older than this are legacy. */
    fun migratedAt(): Long = meta("migrated_at")?.toLongOrNull() ?: 0L

    @Synchronized
    fun setting(key: String): String? = conn.prepareStatement("SELECT value FROM settings WHERE key=?").use { ps ->
        ps.setString(1, key)
        ps.executeQuery().use { if (it.next()) it.getString(1) else null }
    }

    @Synchronized
    fun setSetting(key: String, value: String?) {
        if (value == null) {
            conn.prepareStatement("DELETE FROM settings WHERE key=?").use { it.setString(1, key); it.executeUpdate() }
        } else {
            conn.prepareStatement("INSERT INTO settings(key,value) VALUES(?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value").use {
                it.setString(1, key); it.setString(2, value); it.executeUpdate()
            }
        }
    }

    fun settingOrPut(key: String, create: () -> String): String = synchronized(this) {
        setting(key) ?: create().also { setSetting(key, it) }
    }

    // ------------------------------------------------------------ personal settings

    @Synchronized
    fun userSetting(userId: Long, key: String): Stamped? = conn.prepareStatement("SELECT value,updated_at FROM user_settings WHERE user_id=? AND key=?").use { ps ->
        ps.setLong(1, userId); ps.setString(2, key)
        ps.executeQuery().use { if (it.next()) Stamped(it.getString(1), it.getLong(2)) else null }
    }

    @Synchronized
    fun userSettings(userId: Long, keys: Set<String>): Map<String, Stamped> = conn.prepareStatement("SELECT key,value,updated_at FROM user_settings WHERE user_id=? ORDER BY key").use { ps ->
        ps.setLong(1, userId)
        ps.executeQuery().use { rs -> buildMap { while (rs.next()) if (rs.getString(1) in keys) put(rs.getString(1), Stamped(rs.getString(2), rs.getLong(3))) } }
    }

    @Synchronized
    fun putUserSetting(userId: Long, key: String, value: String?, updatedAt: Long) {
        if (value == null) {
            conn.prepareStatement("DELETE FROM user_settings WHERE user_id=? AND key=?").use { it.setLong(1, userId); it.setString(2, key); it.executeUpdate() }
            return
        }
        conn.prepareStatement(
            "INSERT INTO user_settings(user_id,key,value,updated_at) VALUES(?,?,?,?) ON CONFLICT(user_id,key) DO UPDATE SET value=excluded.value, updated_at=excluded.updated_at",
        ).use { it.setLong(1, userId); it.setString(2, key); it.setString(3, value); it.setLong(4, updatedAt); it.executeUpdate() }
    }

    @Synchronized
    fun putUserSettings(userId: Long, values: Map<String, Stamped>) {
        if (values.isEmpty()) return
        tx { values.forEach { (k, v) -> putUserSetting(userId, k, v.value, v.updatedAt) } }
    }

    // ------------------------------------------------------------ users

    @Synchronized
    fun hasUser(): Boolean = conn.createStatement().use { st -> st.executeQuery("SELECT 1 FROM users LIMIT 1").use { it.next() } }

    private fun java.sql.ResultSet.user() = User(getLong(1), getString(2), getInt(3) == 1, getString(4), getLong(5))
    private val userCols = "id,username,is_admin,status,sessions_valid_after"

    @Synchronized
    fun user(id: Long): User? = conn.prepareStatement("SELECT $userCols FROM users WHERE id=?").use { ps ->
        ps.setLong(1, id); ps.executeQuery().use { if (it.next()) it.user() else null }
    }

    /**
     * The account for a typed [username]: surrounding spaces don't count and case doesn't matter
     * (phone keyboards capitalize the first letter). An exact match wins; otherwise the one account
     * whose name matches ignoring case. Accounts made before this rule that differ only by case
     * ("Mike" and "mike") keep working with their exact spelling, and other spellings match neither.
     */
    @Synchronized
    fun userByName(username: String): User? {
        val name = username.trim()
        if (name.isEmpty()) return null
        conn.prepareStatement("SELECT $userCols FROM users WHERE username=?").use { ps ->
            ps.setString(1, name); ps.executeQuery().use { if (it.next()) return it.user() }
        }
        return conn.prepareStatement("SELECT $userCols FROM users WHERE username=? COLLATE NOCASE LIMIT 2").use { ps ->
            ps.setString(1, name)
            ps.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.user()) } }.singleOrNull()
        }
    }

    @Synchronized
    fun users(): List<User> = conn.createStatement().use { st ->
        st.executeQuery("SELECT $userCols FROM users ORDER BY id").use { rs -> buildList { while (rs.next()) add(rs.user()) } }
    }

    /** The first account (the one setup made); `reset-password` without a username uses it. */
    fun firstUser(): User? = users().firstOrNull()

    /** The password hash of the account [userByName] finds for [username]. */
    @Synchronized
    fun userHash(username: String): String? = userByName(username)?.let { hashOf(it.id) }

    @Synchronized
    private fun hashOf(userId: Long): String? = conn.prepareStatement("SELECT pw_hash FROM users WHERE id=?").use { ps ->
        ps.setLong(1, userId)
        ps.executeQuery().use { if (it.next()) it.getString(1) else null }
    }

    /** The active user when [password] is theirs ([username] matched like [userByName]). */
    fun checkUser(username: String, password: String): User? {
        val user = userByName(username) ?: return null
        val hash = hashOf(user.id) ?: return null
        if (!Passwords.verify(password, hash)) return null
        return user.takeIf { it.active }
    }

    @Synchronized
    fun setUserPassword(userId: Long, password: String) {
        conn.prepareStatement("UPDATE users SET pw_hash=? WHERE id=?").use { it.setString(1, Passwords.hash(password)); it.setLong(2, userId); it.executeUpdate() }
    }

    @Synchronized
    fun recordLogin(userId: Long, nowMs: Long = System.currentTimeMillis()) {
        conn.prepareStatement("UPDATE users SET last_login=? WHERE id=?").use { it.setLong(1, nowMs); it.setLong(2, userId); it.executeUpdate() }
    }

    /**
     * Setup's account: user (admin) + private garage + owner membership in one transaction. A
     * garage left without members (data that arrived before setup, see [LayoutMigration]) becomes
     * this account's private garage, and settings stored for no one (user 0) become theirs.
     */
    @Synchronized
    fun createAccount(username: String, password: String, isAdmin: Boolean, nowMs: Long = System.currentTimeMillis()): Pair<Long, Long> = tx {
        insertAccount(username, Passwords.hash(password), isAdmin, null, nowMs, adoptOrphan = true)
    }

    /**
     * An account made on its first single sign-on (Oidc.kt, provider setting "create accounts"):
     * the same user + private garage + owner membership as [createAccount], with no usable password
     * ([NO_PASSWORD]), and the identity linked in the same transaction. Null when the identity was
     * linked meanwhile (two callbacks at once).
     */
    @Synchronized
    fun createSsoAccount(username: String, displayName: String?, isAdmin: Boolean, providerId: String, issuer: String, subject: String, email: String?, nowMs: Long = System.currentTimeMillis()): Pair<Long, Long>? {
        if (identityUser(issuer, subject) != null) return null
        return tx {
            val ids = insertAccount(username, NO_PASSWORD, isAdmin, displayName, nowMs)
            insertIdentity(ids.first, providerId, issuer, subject, email, nowMs)
            ids
        }
    }

    /**
     * [adoptOrphan]: only setup's account takes over a private garage left without members (data that
     * arrived before setup). Accounts made later (invites, single sign-on) always get a new garage, so
     * a garage can never pass to someone its owner didn't choose.
     */
    private fun insertAccount(username: String, pwHash: String, isAdmin: Boolean, displayName: String?, nowMs: Long, adoptOrphan: Boolean = false): Pair<Long, Long> {
        val uid = nextUserId()
        conn.prepareStatement("INSERT INTO users(id,username,pw_hash,is_admin,status,created,display_name) VALUES(?,?,?,?,'active',?,?)").use {
            it.setLong(1, uid); it.setString(2, username); it.setString(3, pwHash); it.setInt(4, if (isAdmin) 1 else 0); it.setLong(5, nowMs); it.setString(6, displayName?.take(80)); it.executeUpdate()
        }
        val orphan = if (!adoptOrphan) null else conn.createStatement().use { st ->
            st.executeQuery("SELECT id FROM garages g WHERE kind='private' AND status='active' AND NOT EXISTS (SELECT 1 FROM memberships m WHERE m.garage_id=g.id) ORDER BY id LIMIT 1")
                .use { if (it.next()) it.getLong(1) else null }
        }
        val gid = if (orphan != null) {
            conn.prepareStatement("UPDATE garages SET name=?, created_by=? WHERE id=?").use { it.setString(1, privateName(username)); it.setLong(2, uid); it.setLong(3, orphan); it.executeUpdate() }
            conn.prepareStatement("UPDATE user_settings SET user_id=? WHERE user_id=0").use { it.setLong(1, uid); it.executeUpdate() }
            orphan
        } else {
            insertGarage("private", privateName(username), uid, nowMs)
        }
        insertMembership(gid, uid, Role.OWNER, nowMs)
        return uid to gid
    }

    /**
     * A user id never used before (max ever + 1, kept in meta like garage ids): SQLite would hand a deleted
     * account's id to the next account, and a session cookie (`u<id>`) or audit entry of the deleted person
     * must never point at someone new.
     */
    private fun nextUserId(): Long {
        val maxRow = conn.createStatement().use { st -> st.executeQuery("SELECT COALESCE(MAX(id),0) FROM users").use { it.next(); it.getLong(1) } }
        val next = maxOf(maxRow, meta("user_id_max")?.toLongOrNull() ?: 0) + 1
        setMeta("user_id_max", next.toString())
        return next
    }

    /** False for accounts made by single sign-on that never set a password ([NO_PASSWORD]). */
    fun hasPassword(userId: Long): Boolean = hashOf(userId)?.startsWith("argon2id$") == true

    @Synchronized
    fun setAdmin(userId: Long, admin: Boolean) {
        conn.prepareStatement("UPDATE users SET is_admin=? WHERE id=?").use { it.setInt(1, if (admin) 1 else 0); it.setLong(2, userId); it.executeUpdate() }
    }

    @Synchronized
    fun activeAdminCount(): Int = conn.createStatement().use { st -> st.executeQuery("SELECT COUNT(*) FROM users WHERE is_admin=1 AND status='active'").use { it.next(); it.getInt(1) } }

    // ------------------------------------------------------------ single sign-on identities (Oidc.kt)

    data class Identity(val userId: Long, val providerId: String, val issuer: String, val subject: String, val email: String?, val createdMs: Long, val lastLoginMs: Long?)

    private fun java.sql.ResultSet.identity() = Identity(getLong(1), getString(2), getString(3), getString(4), getString(5), getLong(6), getLong(7).takeIf { !wasNull() })
    private val identityCols = "user_id,provider_id,issuer,subject,email,created,last_login"

    /** The user an (issuer, subject) is linked to. */
    @Synchronized
    fun identityUser(issuer: String, subject: String): Long? = conn.prepareStatement("SELECT user_id FROM user_identities WHERE issuer=? AND subject=?").use { ps ->
        ps.setString(1, issuer); ps.setString(2, subject); ps.executeQuery().use { if (it.next()) it.getLong(1) else null }
    }

    @Synchronized
    fun identities(userId: Long): List<Identity> = conn.prepareStatement("SELECT $identityCols FROM user_identities WHERE user_id=? ORDER BY id").use { ps ->
        ps.setLong(1, userId); ps.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.identity()) } }
    }

    enum class LinkResult { LINKED, ALREADY_LINKED, OTHER_USER, ISSUER_TAKEN }

    /**
     * Links (issuer, subject) to [userId]. Refused when the identity belongs to another user, or when
     * [userId] already has another identity from this issuer (unlink it first).
     */
    @Synchronized
    fun linkIdentity(userId: Long, providerId: String, issuer: String, subject: String, email: String?, nowMs: Long = System.currentTimeMillis()): LinkResult {
        val owner = identityUser(issuer, subject)
        if (owner == userId) return LinkResult.ALREADY_LINKED
        if (owner != null) return LinkResult.OTHER_USER
        if (identities(userId).any { it.issuer == issuer }) return LinkResult.ISSUER_TAKEN
        insertIdentity(userId, providerId, issuer, subject, email, nowMs)
        return LinkResult.LINKED
    }

    private fun insertIdentity(userId: Long, providerId: String, issuer: String, subject: String, email: String?, nowMs: Long) {
        conn.prepareStatement("INSERT INTO user_identities(user_id,provider_id,issuer,subject,email,created) VALUES(?,?,?,?,?,?)").use {
            it.setLong(1, userId); it.setString(2, providerId); it.setString(3, issuer); it.setString(4, subject); it.setString(5, email?.take(200)); it.setLong(6, nowMs); it.executeUpdate()
        }
    }

    /** Removes [userId]'s identities from [issuer]; true when there was one. */
    @Synchronized
    fun unlinkIdentity(userId: Long, issuer: String): Boolean =
        conn.prepareStatement("DELETE FROM user_identities WHERE user_id=? AND issuer=?").use { it.setLong(1, userId); it.setString(2, issuer); it.executeUpdate() } > 0

    @Synchronized
    fun touchIdentity(issuer: String, subject: String, providerId: String, email: String?, nowMs: Long = System.currentTimeMillis()) {
        conn.prepareStatement("UPDATE user_identities SET last_login=?, provider_id=?, email=COALESCE(?, email) WHERE issuer=? AND subject=?").use {
            it.setLong(1, nowMs); it.setString(2, providerId); it.setString(3, email?.take(200)); it.setString(4, issuer); it.setString(5, subject); it.executeUpdate()
        }
    }

    private fun lastId(): Long = conn.createStatement().use { st -> st.executeQuery("SELECT last_insert_rowid()").use { rs -> rs.next(); rs.getLong(1) } }

    // ------------------------------------------------------------ garages and memberships

    /** Inserts a garage with a never-reused id (max ever + 1, kept in meta, section 9.2). */
    internal fun insertGarage(kind: String, name: String, createdBy: Long?, nowMs: Long, id: Long? = null): Long {
        val maxRow = conn.createStatement().use { st -> st.executeQuery("SELECT COALESCE(MAX(id),0) FROM garages").use { it.next(); it.getLong(1) } }
        val next = id ?: (maxOf(maxRow, meta("garage_id_max")?.toLongOrNull() ?: 0) + 1)
        conn.prepareStatement("INSERT INTO garages(id,kind,name,created,created_by,status) VALUES(?,?,?,?,?,'active')").use {
            it.setLong(1, next); it.setString(2, kind); it.setString(3, name.take(80)); it.setLong(4, nowMs)
            if (createdBy == null) it.setNull(5, java.sql.Types.INTEGER) else it.setLong(5, createdBy)
            it.executeUpdate()
        }
        setMeta("garage_id_max", maxOf(next, meta("garage_id_max")?.toLongOrNull() ?: 0).toString())
        return next
    }

    internal fun insertMembership(gid: Long, uid: Long, role: Role, nowMs: Long, invitedBy: Long? = null) {
        conn.prepareStatement("INSERT OR IGNORE INTO memberships(garage_id,user_id,role,status,notify,created,invited_by) VALUES(?,?,?,'active',1,?,?)").use {
            it.setLong(1, gid); it.setLong(2, uid); it.setString(3, role.wire); it.setLong(4, nowMs)
            if (invitedBy == null) it.setNull(5, java.sql.Types.INTEGER) else it.setLong(5, invitedBy)
            it.executeUpdate()
        }
    }

    @Synchronized
    fun garage(id: Long): Garage? = conn.prepareStatement("SELECT id,kind,name,status FROM garages WHERE id=?").use { ps ->
        ps.setLong(1, id); ps.executeQuery().use { if (it.next()) Garage(it.getLong(1), it.getString(2), it.getString(3), it.getString(4)) else null }
    }

    @Synchronized
    fun garages(): List<Garage> = conn.createStatement().use { st ->
        st.executeQuery("SELECT id,kind,name,status FROM garages ORDER BY id").use { rs -> buildList { while (rs.next()) add(Garage(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4))) } }
    }

    @Synchronized
    fun membership(garageId: Long, userId: Long): Membership? = conn.prepareStatement("SELECT garage_id,user_id,role,status FROM memberships WHERE garage_id=? AND user_id=?").use { ps ->
        ps.setLong(1, garageId); ps.setLong(2, userId)
        ps.executeQuery().use { rs -> if (rs.next()) Role.of(rs.getString(3))?.let { Membership(rs.getLong(1), rs.getLong(2), it, rs.getString(4)) } else null }
    }

    @Synchronized
    fun memberships(garageId: Long): List<Membership> = conn.prepareStatement("SELECT garage_id,user_id,role,status FROM memberships WHERE garage_id=? ORDER BY user_id").use { ps ->
        ps.setLong(1, garageId)
        ps.executeQuery().use { rs -> buildList { while (rs.next()) Role.of(rs.getString(3))?.let { add(Membership(rs.getLong(1), rs.getLong(2), it, rs.getString(4))) } } }
    }

    /** The user's private garage (exactly one per account). */
    @Synchronized
    fun privateGarageOf(userId: Long): Garage? = conn.prepareStatement(
        "SELECT g.id,g.kind,g.name,g.status FROM garages g JOIN memberships m ON m.garage_id=g.id " +
            "WHERE m.user_id=? AND m.role='owner' AND m.status='active' AND g.kind='private' AND g.status='active' ORDER BY g.id LIMIT 1",
    ).use { ps ->
        ps.setLong(1, userId); ps.executeQuery().use { if (it.next()) Garage(it.getLong(1), it.getString(2), it.getString(3), it.getString(4)) else null }
    }

    /** The owner of a private garage (who gets its appearance.json and notifications). */
    fun privateOwner(garageId: Long): Long? = garage(garageId)?.takeIf { it.kind == "private" }?.let { memberships(garageId).firstOrNull { m -> m.role == Role.OWNER && m.active }?.userId }

    // ------------------------------------------------------------ app passwords (bound to a user and one garage)

    /**
     * Creates an app password and returns its plain text, shown to the user once. [allGarages] (section 15)
     * lets the sync API reach every garage the user is in; only for a password bound to their private garage,
     * so leaving a household never disconnects the whole phone.
     */
    @Synchronized
    fun createAppPassword(userId: Long, garageId: Long, label: String, nowMs: Long = System.currentTimeMillis(), allGarages: Boolean = false): String {
        require(!allGarages || privateGarageOf(userId)?.id == garageId) { "an app password for all garages is bound to the private garage" }
        val plain = Passwords.token(18)
        conn.prepareStatement("INSERT INTO app_passwords(label,hash,created,user_id,garage_id,scope) VALUES(?,?,?,?,?,?)").use {
            it.setString(1, label.take(60)); it.setString(2, Passwords.hash(plain)); it.setLong(3, nowMs); it.setLong(4, userId); it.setLong(5, garageId)
            it.setString(6, if (allGarages) SCOPE_ALL else SCOPE_GARAGE); it.executeUpdate()
        }
        // SQLite may give a new row the id of a deleted one: never inherit that one's garages.
        conn.createStatement().use { it.executeUpdate("DELETE FROM app_password_garages WHERE app_password_id=last_insert_rowid() OR app_password_id NOT IN (SELECT id FROM app_passwords)") }
        return plain
    }

    /** False when an owner disconnected app password [id] from [garageId] (or erased that garage) since it was made. */
    @Synchronized
    fun appPasswordAllowed(id: Long, garageId: Long): Boolean = conn.prepareStatement("SELECT 1 FROM app_password_garages WHERE app_password_id=? AND garage_id=? AND blocked=1").use { ps ->
        ps.setLong(1, id); ps.setLong(2, garageId); ps.executeQuery().use { !it.next() }
    }

    /** Notes that app password [id] synced [garageId] by `X-Garage-Id`, at most once a minute. */
    @Synchronized
    fun touchAppPasswordGarage(id: Long, garageId: Long, nowMs: Long = System.currentTimeMillis()) {
        conn.prepareStatement(
            "INSERT INTO app_password_garages(app_password_id,garage_id,last_used) VALUES(?,?,?) " +
                "ON CONFLICT(app_password_id,garage_id) DO UPDATE SET last_used=excluded.last_used WHERE COALESCE(last_used,0) < excluded.last_used - 60000",
        ).use { it.setLong(1, id); it.setLong(2, garageId); it.setLong(3, nowMs); it.executeUpdate() }
    }

    /**
     * Shuts [garageId] for every `scope = all` app password of its members ([userId]: only that member's), also
     * ones that never synced it, so each phone needs a new app password as with a bound one. Returns how many had synced it.
     */
    private fun blockAllGaragePhones(garageId: Long, userId: Long? = null): Int {
        val who = if (userId == null) "(SELECT user_id FROM memberships WHERE garage_id=?)" else "(?)"
        val n = conn.prepareStatement(
            "SELECT COUNT(*) FROM app_password_garages x JOIN app_passwords a ON a.id=x.app_password_id WHERE x.garage_id=? AND x.blocked=0 AND a.garage_id<>x.garage_id AND a.user_id IN $who",
        ).use { ps -> ps.setLong(1, garageId); ps.setLong(2, userId ?: garageId); ps.executeQuery().use { it.next(); it.getInt(1) } }
        if (userId != null && n == 0) return 0 // this member has no such phone here
        conn.prepareStatement(
            "INSERT INTO app_password_garages(app_password_id,garage_id,blocked) SELECT id,?,1 FROM app_passwords WHERE scope='$SCOPE_ALL' AND garage_id<>? AND user_id IN $who " +
                "ON CONFLICT(app_password_id,garage_id) DO UPDATE SET blocked=1",
        ).use { it.setLong(1, garageId); it.setLong(2, garageId); it.setLong(3, userId ?: garageId); it.executeUpdate() }
        return n
    }

    /** [userId]'s app passwords bound to [garageId] (the Backups page lists only mine for this garage). */
    @Synchronized
    fun appPasswords(userId: Long, garageId: Long): List<AppPassword> = conn.prepareStatement(
        "SELECT id,label,created,last_used,scope FROM app_passwords WHERE user_id=? AND garage_id=? ORDER BY id",
    ).use { ps ->
        ps.setLong(1, userId); ps.setLong(2, garageId)
        ps.executeQuery().use { rs -> buildList { while (rs.next()) add(AppPassword(rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getLong(4).takeIf { !rs.wasNull() }, rs.getString(5) == SCOPE_ALL)) } }
    }

    /** Revokes one of [userId]'s app passwords for [garageId]; an id from another user or garage does nothing. */
    @Synchronized
    fun revokeAppPassword(userId: Long, garageId: Long, id: Long): Boolean =
        conn.prepareStatement("DELETE FROM app_passwords WHERE id=? AND user_id=? AND garage_id=?").use { it.setLong(1, id); it.setLong(2, userId); it.setLong(3, garageId); it.executeUpdate() } == 1

    /**
     * Revokes every app password bound to [garageId], whoever made it (erasing the garage's data), and shuts the
     * garage for its members' passwords for all garages; returns how many phones that disconnects.
     */
    @Synchronized
    fun revokeGarageAppPasswords(garageId: Long): Int =
        blockAllGaragePhones(garageId) + conn.prepareStatement("DELETE FROM app_passwords WHERE garage_id=?").use { it.setLong(1, garageId); it.executeUpdate() }

    /**
     * HTTP Basic for WebDAV and sync: the username picks the user, the password must match one of
     * **that user's** app passwords, and the request then uses its bound garage. Records last use.
     */
    fun checkAppPassword(username: String, password: String, nowMs: Long = System.currentTimeMillis()): AppPasswordBinding? {
        if (password.isEmpty()) return null
        val user = userByName(username)?.takeIf { it.active } ?: return null
        val rows = synchronized(this) {
            conn.prepareStatement("SELECT id,hash,garage_id,scope FROM app_passwords WHERE user_id=?").use { ps ->
                ps.setLong(1, user.id)
                ps.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(2) to AppPasswordBinding(user.id, rs.getLong(3), rs.getLong(1), rs.getString(4) == SCOPE_ALL)) } }
            }
        }
        val match = rows.firstOrNull { Passwords.verify(password, it.first) }?.second ?: return null
        synchronized(this) {
            conn.prepareStatement("UPDATE app_passwords SET last_used=? WHERE id=?").use { it.setLong(1, nowMs); it.setLong(2, match.id); it.executeUpdate() }
        }
        return match
    }

    @Synchronized
    fun appPasswordCountOf(userId: Long): Int = conn.prepareStatement("SELECT COUNT(*) FROM app_passwords WHERE user_id=?").use { ps -> ps.setLong(1, userId); ps.executeQuery().use { it.next(); it.getInt(1) } }

    @Synchronized
    fun appPasswordCount(): Int = conn.createStatement().use { st -> st.executeQuery("SELECT COUNT(*) FROM app_passwords").use { it.next(); it.getInt(1) } }

    // ------------------------------------------------------------ people (docs/PEOPLE-DESIGN.md)

    /** What Settings › People › Accounts shows about an account: never anything from inside its garages. */
    data class AccountInfo(
        val id: Long, val username: String, val displayName: String?, val isAdmin: Boolean, val status: String,
        val createdMs: Long?, val lastLoginMs: Long?, val hasPassword: Boolean, val providerIds: List<String>, val garages: Int, val privateGarageId: Long?,
    ) {
        val active: Boolean get() = status == "active"
    }

    @Synchronized
    fun accounts(): List<AccountInfo> {
        val providers = conn.createStatement().use { st ->
            st.executeQuery("SELECT user_id, provider_id FROM user_identities ORDER BY id").use { rs -> buildList { while (rs.next()) add(rs.getLong(1) to rs.getString(2)) } }
        }.groupBy({ it.first }, { it.second })
        val garages = conn.createStatement().use { st ->
            st.executeQuery("SELECT m.user_id, COUNT(*) FROM memberships m JOIN garages g ON g.id=m.garage_id WHERE m.status='active' AND g.status='active' GROUP BY m.user_id")
                .use { rs -> buildMap { while (rs.next()) put(rs.getLong(1), rs.getInt(2)) } }
        }
        return conn.createStatement().use { st ->
            st.executeQuery("SELECT id,username,display_name,is_admin,status,created,last_login,pw_hash FROM users ORDER BY username COLLATE NOCASE").use { rs ->
                buildList {
                    while (rs.next()) {
                        val id = rs.getLong(1)
                        add(
                            AccountInfo(
                                id, rs.getString(2), rs.getString(3), rs.getInt(4) == 1, rs.getString(5),
                                rs.getLong(6).takeIf { !rs.wasNull() }, rs.getLong(7).takeIf { !rs.wasNull() },
                                rs.getString(8)?.startsWith("argon2id$") == true, providers[id].orEmpty(), garages[id] ?: 0, null,
                            ),
                        )
                    }
                }
            }
        }.map { it.copy(privateGarageId = privateGarageOf(it.id)?.id) }
    }

    @Synchronized
    fun displayName(userId: Long): String? = conn.prepareStatement("SELECT display_name FROM users WHERE id=?").use { ps ->
        ps.setLong(1, userId); ps.executeQuery().use { if (it.next()) it.getString(1) else null }
    }

    /** Usernames are unique ignoring case (docs/MULTI-USER-DESIGN.md section 5.1). */
    @Synchronized
    fun usernameTaken(username: String): Boolean = conn.prepareStatement("SELECT 1 FROM users WHERE username=? COLLATE NOCASE").use { ps ->
        ps.setString(1, username.trim()); ps.executeQuery().use { it.next() }
    }

    /** An open invite (not used, revoked or expired) other than [except] already holds [username] for someone. */
    @Synchronized
    fun usernameReserved(username: String, nowMs: Long, except: Long? = null): Boolean = conn.prepareStatement(
        "SELECT id FROM invites WHERE username=? COLLATE NOCASE AND used_at IS NULL AND revoked_at IS NULL AND expires>?",
    ).use { ps ->
        ps.setString(1, username.trim()); ps.setLong(2, nowMs)
        ps.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getLong(1)) } }.any { it != except }
    }

    /** One `invites` row (section 6.2 of the multi-user design). The token itself is never stored, only its SHA-256. */
    data class Invite(
        val id: Long, val createdBy: Long, val createdMs: Long, val expiresMs: Long, val username: String?, val displayName: String?,
        val isAdmin: Boolean, val garageId: Long?, val garageRole: Role?, val note: String?, val usedBy: Long?, val usedAt: Long?, val revokedAt: Long?,
    ) {
        fun open(nowMs: Long): Boolean = usedAt == null && revokedAt == null && expiresMs > nowMs
    }

    private val inviteCols = "id,created_by,created,expires,username,display_name,is_admin,garage_id,garage_role,note,used_by,used_at,revoked_at"

    private fun java.sql.ResultSet.invite(): Invite {
        fun long(i: Int) = getLong(i).takeIf { !wasNull() }
        return Invite(getLong(1), getLong(2), getLong(3), getLong(4), getString(5), getString(6), getInt(7) == 1, long(8), Role.of(getString(9)), getString(10), long(11), long(12), long(13))
    }

    sealed interface InviteResult {
        data class Created(val id: Long, val token: String) : InviteResult
        data class Refused(val message: String) : InviteResult
    }

    /**
     * Creates an invite and returns its token (shown to the admin once). [username] reserves that name
     * ("Create account"); without it the invitee picks one ("Invite link"). The checks run here, under
     * the store lock, so two admins can't reserve the same name or pass the open-invite cap at once.
     */
    @Synchronized
    fun createInvite(
        createdBy: Long, username: String?, displayName: String?, isAdmin: Boolean, garageId: Long?, role: Role?, note: String?,
        expiresMs: Long, nowMs: Long = System.currentTimeMillis(),
    ): InviteResult {
        if (openInviteCount(createdBy, nowMs) >= MAX_OPEN_INVITES) return InviteResult.Refused("You have $MAX_OPEN_INVITES open invites. Revoke one before making another.")
        if (username != null) {
            if (usernameTaken(username)) return InviteResult.Refused("There is already an account named \"$username\".")
            if (usernameReserved(username, nowMs)) return InviteResult.Refused("An open invite already reserves the username \"$username\". Revoke it first.")
        }
        val token = Passwords.token(24)
        conn.prepareStatement(
            "INSERT INTO invites(token_hash,created_by,created,expires,username,display_name,is_admin,garage_id,garage_role,note) VALUES(?,?,?,?,?,?,?,?,?,?)",
        ).use {
            it.setString(1, sha256Hex(token)); it.setLong(2, createdBy); it.setLong(3, nowMs); it.setLong(4, expiresMs)
            it.setString(5, username); it.setString(6, displayName?.take(80)); it.setInt(7, if (isAdmin) 1 else 0)
            if (garageId == null) it.setNull(8, java.sql.Types.INTEGER) else it.setLong(8, garageId)
            it.setString(9, role?.wire); it.setString(10, note?.take(200))
            it.executeUpdate()
        }
        return InviteResult.Created(lastId(), token)
    }

    @Synchronized
    fun openInviteCount(createdBy: Long, nowMs: Long): Int = conn.prepareStatement(
        "SELECT COUNT(*) FROM invites WHERE created_by=? AND used_at IS NULL AND revoked_at IS NULL AND expires>?",
    ).use { ps -> ps.setLong(1, createdBy); ps.setLong(2, nowMs); ps.executeQuery().use { it.next(); it.getInt(1) } }

    @Synchronized
    fun openInvites(nowMs: Long): List<Invite> = conn.prepareStatement(
        "SELECT $inviteCols FROM invites WHERE used_at IS NULL AND revoked_at IS NULL AND expires>? ORDER BY expires",
    ).use { ps -> ps.setLong(1, nowMs); ps.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.invite()) } } }

    @Synchronized
    fun invite(id: Long): Invite? = conn.prepareStatement("SELECT $inviteCols FROM invites WHERE id=?").use { ps ->
        ps.setLong(1, id); ps.executeQuery().use { if (it.next()) it.invite() else null }
    }

    /** The open invite for [token], looked up by its hash (no string comparison to time); null for used, revoked, expired or unknown. */
    @Synchronized
    fun openInviteByToken(token: String, nowMs: Long = System.currentTimeMillis()): Invite? {
        if (token.isEmpty() || token.length > 200) return null
        return conn.prepareStatement("SELECT $inviteCols FROM invites WHERE token_hash=?").use { ps ->
            ps.setString(1, sha256Hex(token)); ps.executeQuery().use { if (it.next()) it.invite() else null }
        }?.takeIf { it.open(nowMs) }
    }

    /** Revokes an open invite; false when it was already used or revoked. */
    @Synchronized
    fun revokeInvite(id: Long, nowMs: Long = System.currentTimeMillis()): Boolean =
        conn.prepareStatement("UPDATE invites SET revoked_at=? WHERE id=? AND used_at IS NULL AND revoked_at IS NULL").use { it.setLong(1, nowMs); it.setLong(2, id); it.executeUpdate() } == 1

    sealed interface Redeemed {
        data class Done(val userId: Long, val garageId: Long, val username: String, val invite: Invite, val householdAdded: Boolean) : Redeemed
        /** Used, revoked, expired or unknown: the page says only "no longer valid". */
        data object Invalid : Redeemed
        data class Refused(val message: String) : Redeemed
    }

    /**
     * Redeems an invite in one transaction: the account (user, private garage, owner membership, as
     * [createAccount]), the invite marked used, and the household membership the invite carries. The
     * invite is checked again here, under the lock, so two people opening the same link can't both get
     * an account. [pwHash] is an Argon2id hash, or [NO_PASSWORD] with [identity] for single sign-on.
     */
    @Synchronized
    fun redeemInvite(token: String, chosenUsername: String?, pwHash: String, nowMs: Long = System.currentTimeMillis(), identity: NewIdentity? = null, displayName: String? = null): Redeemed {
        val inv = openInviteByToken(token, nowMs) ?: return Redeemed.Invalid
        return redeemOpen(inv, chosenUsername, pwHash, nowMs, identity, displayName)
    }

    /** [redeemInvite] for the invite id a single sign-on kept in its pending sign-in (section 6.1): checked again here. */
    @Synchronized
    fun redeemInviteById(id: Long, chosenUsername: String?, pwHash: String, nowMs: Long = System.currentTimeMillis(), identity: NewIdentity? = null, displayName: String? = null): Redeemed {
        val inv = invite(id)?.takeIf { it.open(nowMs) } ?: return Redeemed.Invalid
        return redeemOpen(inv, chosenUsername, pwHash, nowMs, identity, displayName)
    }

    private fun redeemOpen(inv: Invite, chosenUsername: String?, pwHash: String, nowMs: Long, identity: NewIdentity?, displayName: String?): Redeemed {
        val username = (inv.username ?: chosenUsername)?.trim().orEmpty()
        if (!Usernames.valid(username)) return Redeemed.Refused(Usernames.RULE)
        if (usernameTaken(username)) {
            return Redeemed.Refused(if (inv.username != null) "The username this invite was made for (\"${inv.username}\") was taken meanwhile. Ask for a new invite." else "That username is taken. Pick another one.")
        }
        if (inv.username == null && usernameReserved(username, nowMs, except = inv.id)) return Redeemed.Refused("That username is taken. Pick another one.")
        if (identity != null && identityUser(identity.issuer, identity.subject) != null) return Redeemed.Refused("That sign-in already has an account here.")
        val household = inv.garageId?.let { garage(it) }?.takeIf { it.active && it.kind == HOUSEHOLD }
        return tx {
            val (uid, gid) = insertAccount(username, pwHash, inv.isAdmin, inv.displayName ?: displayName, nowMs)
            val marked = conn.prepareStatement("UPDATE invites SET used_by=?, used_at=? WHERE id=? AND used_at IS NULL AND revoked_at IS NULL").use {
                it.setLong(1, uid); it.setLong(2, nowMs); it.setLong(3, inv.id); it.executeUpdate()
            }
            check(marked == 1) { "invite ${inv.id} changed during redeem" }
            if (identity != null) insertIdentity(uid, identity.providerId, identity.issuer, identity.subject, identity.email, nowMs)
            if (household != null) insertMembership(household.id, uid, inv.garageRole ?: Role.VIEWER, nowMs, invitedBy = inv.createdBy)
            Redeemed.Done(uid, gid, username, inv, household != null)
        }
    }

    /** An identity to link while redeeming an invite with single sign-on. */
    data class NewIdentity(val providerId: String, val issuer: String, val subject: String, val email: String?)

    /** Garages a person is an active member of, with their role and the member count. */
    data class MyGarage(val id: Long, val kind: String, val name: String, val role: Role, val members: Int)

    @Synchronized
    fun garagesOf(userId: Long): List<MyGarage> = conn.prepareStatement(
        "SELECT g.id, g.kind, g.name, m.role, (SELECT COUNT(*) FROM memberships x WHERE x.garage_id=g.id AND x.status='active') " +
            "FROM memberships m JOIN garages g ON g.id=m.garage_id WHERE m.user_id=? AND m.status='active' AND g.status='active' ORDER BY g.kind DESC, g.id",
    ).use { ps ->
        ps.setLong(1, userId)
        ps.executeQuery().use { rs -> buildList { while (rs.next()) Role.of(rs.getString(4))?.let { add(MyGarage(rs.getLong(1), rs.getString(2), rs.getString(3), it, rs.getInt(5))) } } }
    }

    /** Adds [userId] to household [garageId] with [role] (single sign-on placement, section 6.2); false when already a member. */
    @Synchronized
    fun addMember(garageId: Long, userId: Long, role: Role, invitedBy: Long?, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (membership(garageId, userId) != null) return false
        insertMembership(garageId, userId, role, nowMs, invitedBy)
        return true
    }

    /**
     * A new household garage with [userId] as its only member and owner (MULTI-USER-DESIGN.md section 4.1,
     * decision 3: any account may make one). Refused (null) once [userId] made [MAX_HOUSEHOLDS] that still
     * exist, so a script can't fill the disk with garages; counted under the store lock.
     */
    @Synchronized
    fun createHousehold(userId: Long, name: String, nowMs: Long = System.currentTimeMillis()): Long? {
        val made = conn.prepareStatement("SELECT COUNT(*) FROM garages WHERE created_by=? AND kind=? AND status='active'").use { ps ->
            ps.setLong(1, userId); ps.setString(2, HOUSEHOLD); ps.executeQuery().use { it.next(); it.getInt(1) }
        }
        if (made >= MAX_HOUSEHOLDS) return null
        return tx {
            val gid = insertGarage(HOUSEHOLD, name, userId, nowMs)
            insertMembership(gid, userId, Role.OWNER, nowMs)
            gid
        }
    }

    /** Renames household [garageId]; private garages keep "<username>'s garage". False when it isn't an active household. */
    @Synchronized
    fun renameHousehold(garageId: Long, name: String): Boolean =
        conn.prepareStatement("UPDATE garages SET name=? WHERE id=? AND kind=? AND status='active'").use {
            it.setString(1, name.take(GarageNames.MAX)); it.setLong(2, garageId); it.setString(3, HOUSEHOLD); it.executeUpdate()
        } == 1

    // ------------------------------------------------------------ household members (docs/PEOPLE-DESIGN.md sections 5 and 9)

    /** One row of /g/{gid}/people: [phones] = the member's app passwords bound to this garage plus the [allGaragePhones] for all their garages that synced it, [lastSyncMs] the newest use. */
    data class Member(
        val userId: Long, val username: String, val displayName: String?, val role: Role, val status: String, val userActive: Boolean,
        val invitedBy: Long?, val sinceMs: Long, val phones: Int, val lastSyncMs: Long?, val allGaragePhones: Int = 0,
    ) {
        val active: Boolean get() = status == "active"
    }

    /** Members of [garageId], active ones first, then pending invitations; usernames only (no directory of other accounts). */
    @Synchronized
    fun members(garageId: Long): List<Member> = ("FROM app_password_garages x JOIN app_passwords a ON a.id=x.app_password_id " +
        "WHERE x.garage_id=m.garage_id AND x.blocked=0 AND a.user_id=u.id AND a.garage_id<>m.garage_id").let { allPhones -> conn.prepareStatement(
        "SELECT u.id, u.username, u.display_name, m.role, m.status, u.status, m.invited_by, m.created, " +
            "(SELECT COUNT(*) FROM app_passwords a WHERE a.user_id=u.id AND a.garage_id=m.garage_id), " +
            "(SELECT MAX(a.last_used) FROM app_passwords a WHERE a.user_id=u.id AND a.garage_id=m.garage_id), " +
            "(SELECT COUNT(*) $allPhones), (SELECT MAX(x.last_used) $allPhones) " +
            "FROM memberships m JOIN users u ON u.id=m.user_id WHERE m.garage_id=? ORDER BY m.status<>'active', u.username COLLATE NOCASE",
    ).use { ps ->
        ps.setLong(1, garageId)
        ps.executeQuery().use { rs ->
            buildList {
                while (rs.next()) Role.of(rs.getString(4))?.let {
                    add(Member(rs.getLong(1), rs.getString(2), rs.getString(3), it, rs.getString(5), rs.getString(6) == "active", rs.getLong(7).takeIf { !rs.wasNull() }, rs.getLong(8), rs.getInt(9) + rs.getInt(11), maxOf(rs.getLong(10), rs.getLong(12)).takeIf { ms -> ms > 0 }, rs.getInt(11)))
                }
            }
        }
    } }

    /** Why a member change was refused (sections 5 and 9.2). */
    enum class MemberChange { DONE, UNCHANGED, NOT_FOUND, NOT_ALLOWED, PRIVATE, LAST_OWNER, ALREADY_MEMBER, ALREADY_INVITED }

    /** A member change's outcome: [phonesRevoked] app passwords deleted with it, [oldRole] before a role change. */
    data class MemberResult(val change: MemberChange, val phonesRevoked: Int = 0, val oldRole: Role? = null)

    private fun memberResult(c: MemberChange) = MemberResult(c)

    /** The garage when it is an active household; [MemberChange.PRIVATE] or NOT_FOUND otherwise. */
    private fun householdOr(garageId: Long): Pair<Garage?, MemberChange?> {
        val g = garage(garageId)?.takeIf { it.active } ?: return null to MemberChange.NOT_FOUND
        return if (g.kind == HOUSEHOLD) g to null else null to MemberChange.PRIVATE
    }

    private fun isActiveOwner(garageId: Long, userId: Long): Boolean =
        membership(garageId, userId)?.let { it.active && it.role == Role.OWNER } == true && user(userId)?.active == true

    /** Active owners of [garageId] whose accounts are active, not counting [except]. */
    private fun activeOwners(garageId: Long, except: Long? = null): Int = conn.prepareStatement(
        "SELECT COUNT(*) FROM memberships m JOIN users u ON u.id=m.user_id WHERE m.garage_id=? AND m.role='owner' AND m.status='active' AND u.status='active' AND m.user_id<>?",
    ).use { ps -> ps.setLong(1, garageId); ps.setLong(2, except ?: -1); ps.executeQuery().use { it.next(); it.getInt(1) } }

    /** Deletes [userId]'s app passwords bound to [garageId] (section 5.3); the caller clears SyncAuth's cache. */
    private fun revokePhones(garageId: Long, userId: Long): Int =
        conn.prepareStatement("DELETE FROM app_passwords WHERE user_id=? AND garage_id=?").use { it.setLong(1, userId); it.setLong(2, garageId); it.executeUpdate() }

    /** The membership row goes, with the person's phones for this garage and their sent-alert marks (section 5.3). */
    private fun dropMember(garageId: Long, userId: Long): Int {
        val revoked = revokePhones(garageId, userId) + blockAllGaragePhones(garageId, userId)
        // No membership, no access. If they are added again, their passwords for all garages work here again.
        conn.prepareStatement("DELETE FROM app_password_garages WHERE garage_id=? AND app_password_id IN (SELECT id FROM app_passwords WHERE user_id=?)").use { it.setLong(1, garageId); it.setLong(2, userId); it.executeUpdate() }
        conn.prepareStatement("DELETE FROM notified_alerts WHERE user_id=? AND garage_id=?").use { it.setLong(1, userId); it.setLong(2, garageId); it.executeUpdate() }
        conn.prepareStatement("DELETE FROM memberships WHERE user_id=? AND garage_id=?").use { it.setLong(1, userId); it.setLong(2, garageId); it.executeUpdate() }
        return revoked
    }

    /**
     * Owner [actorId] invites [targetId] to household [garageId] with [role] (section 5.1): a membership with
     * status `invited` that shows nowhere in the person's garages until they accept. Already a member or
     * already invited changes nothing.
     */
    @Synchronized
    fun inviteMember(garageId: Long, actorId: Long, targetId: Long, role: Role, nowMs: Long = System.currentTimeMillis()): MemberResult {
        householdOr(garageId).second?.let { return memberResult(it) }
        if (!isActiveOwner(garageId, actorId)) return memberResult(MemberChange.NOT_ALLOWED)
        if (user(targetId) == null) return memberResult(MemberChange.NOT_FOUND)
        membership(garageId, targetId)?.let { return memberResult(if (it.active) MemberChange.ALREADY_MEMBER else MemberChange.ALREADY_INVITED) }
        conn.prepareStatement("INSERT INTO memberships(garage_id,user_id,role,status,notify,created,invited_by) VALUES(?,?,?,'invited',1,?,?)").use {
            it.setLong(1, garageId); it.setLong(2, targetId); it.setString(3, role.wire); it.setLong(4, nowMs); it.setLong(5, actorId); it.executeUpdate()
        }
        return memberResult(MemberChange.DONE)
    }

    /** [userId] accepts (membership becomes active) or declines (row deleted) their invitation to [garageId]. */
    @Synchronized
    fun answerInvitation(garageId: Long, userId: Long, accept: Boolean, nowMs: Long = System.currentTimeMillis()): MemberResult {
        val m = membership(garageId, userId)?.takeIf { it.status == "invited" } ?: return memberResult(MemberChange.NOT_FOUND)
        householdOr(garageId).second?.let { return memberResult(it) }
        if (accept) {
            conn.prepareStatement("UPDATE memberships SET status='active', created=? WHERE garage_id=? AND user_id=? AND status='invited'").use { it.setLong(1, nowMs); it.setLong(2, garageId); it.setLong(3, userId); it.executeUpdate() }
        } else {
            conn.prepareStatement("DELETE FROM memberships WHERE garage_id=? AND user_id=? AND status='invited'").use { it.setLong(1, garageId); it.setLong(2, userId); it.executeUpdate() }
        }
        return MemberResult(MemberChange.DONE, oldRole = m.role)
    }

    /** Owner [actorId] takes back a pending invitation (the row is deleted). */
    @Synchronized
    fun revokeInvitation(garageId: Long, actorId: Long, targetId: Long): MemberResult {
        householdOr(garageId).second?.let { return memberResult(it) }
        if (!isActiveOwner(garageId, actorId)) return memberResult(MemberChange.NOT_ALLOWED)
        val m = membership(garageId, targetId)?.takeIf { it.status == "invited" } ?: return memberResult(MemberChange.NOT_FOUND)
        conn.prepareStatement("DELETE FROM memberships WHERE garage_id=? AND user_id=? AND status='invited'").use { it.setLong(1, garageId); it.setLong(2, targetId); it.executeUpdate() }
        return MemberResult(MemberChange.DONE, oldRole = m.role)
    }

    /**
     * Owner [actorId] gives active member [targetId] [role] (section 5.2). The last active owner keeps the role
     * (section 9.2), checked and changed under the store lock so two owners demoting each other can't both win.
     * Demoting to viewer deletes their app passwords for this garage in the same transaction: those need an editor.
     * A password for all garages stays and syncs the household read-only from then on (MULTI-USER-DESIGN.md section 15).
     */
    @Synchronized
    fun changeRole(garageId: Long, actorId: Long, targetId: Long, role: Role): MemberResult {
        householdOr(garageId).second?.let { return memberResult(it) }
        if (!isActiveOwner(garageId, actorId)) return memberResult(MemberChange.NOT_ALLOWED)
        val m = membership(garageId, targetId)?.takeIf { it.active } ?: return memberResult(MemberChange.NOT_FOUND)
        if (m.role == role) return MemberResult(MemberChange.UNCHANGED, oldRole = m.role)
        if (m.role == Role.OWNER && activeOwners(garageId, except = targetId) == 0) return MemberResult(MemberChange.LAST_OWNER, oldRole = m.role)
        val revoked = tx {
            conn.prepareStatement("UPDATE memberships SET role=? WHERE garage_id=? AND user_id=?").use { it.setString(1, role.wire); it.setLong(2, garageId); it.setLong(3, targetId); it.executeUpdate() }
            if (role == Role.VIEWER) revokePhones(garageId, targetId) else 0
        }
        return MemberResult(MemberChange.DONE, revoked, m.role)
    }

    /** Owner [actorId] removes active member [targetId] (section 5.3), never the last active owner. */
    @Synchronized
    fun removeMember(garageId: Long, actorId: Long, targetId: Long): MemberResult {
        householdOr(garageId).second?.let { return memberResult(it) }
        if (!isActiveOwner(garageId, actorId)) return memberResult(MemberChange.NOT_ALLOWED)
        val m = membership(garageId, targetId)?.takeIf { it.active } ?: return memberResult(MemberChange.NOT_FOUND)
        if (m.role == Role.OWNER && activeOwners(garageId, except = targetId) == 0) return MemberResult(MemberChange.LAST_OWNER, oldRole = m.role)
        return MemberResult(MemberChange.DONE, tx { dropMember(garageId, targetId) }, m.role)
    }

    /** [userId] leaves household [garageId] (anyone, section 5.3), unless they are its last active owner. */
    @Synchronized
    fun leaveGarage(garageId: Long, userId: Long): MemberResult {
        householdOr(garageId).second?.let { return memberResult(it) }
        val m = membership(garageId, userId)?.takeIf { it.active } ?: return memberResult(MemberChange.NOT_FOUND)
        if (m.role == Role.OWNER && activeOwners(garageId, except = userId) == 0) return MemberResult(MemberChange.LAST_OWNER, oldRole = m.role)
        return MemberResult(MemberChange.DONE, tx { dropMember(garageId, userId) }, m.role)
    }

    /** Owner [actorId] disconnects [targetId]'s phones for this garage without removing them (section 5.4). */
    @Synchronized
    fun disconnectPhones(garageId: Long, actorId: Long, targetId: Long): MemberResult {
        householdOr(garageId).second?.let { return memberResult(it) }
        if (!isActiveOwner(garageId, actorId)) return memberResult(MemberChange.NOT_ALLOWED)
        membership(garageId, targetId)?.takeIf { it.active } ?: return memberResult(MemberChange.NOT_FOUND)
        val n = tx { revokePhones(garageId, targetId) + blockAllGaragePhones(garageId, targetId) }
        return MemberResult(if (n == 0) MemberChange.UNCHANGED else MemberChange.DONE, n)
    }

    /** A pending invitation to a household, for the person invited (Settings › People › Invitations for you). */
    data class Invitation(val garageId: Long, val garageName: String, val role: Role, val invitedBy: String?, val sinceMs: Long)

    @Synchronized
    fun invitationsFor(userId: Long): List<Invitation> = conn.prepareStatement(
        "SELECT g.id, g.name, m.role, (SELECT username FROM users u WHERE u.id=m.invited_by), m.created FROM memberships m JOIN garages g ON g.id=m.garage_id " +
            "WHERE m.user_id=? AND m.status='invited' AND g.status='active' AND g.kind=? ORDER BY m.created",
    ).use { ps ->
        ps.setLong(1, userId); ps.setString(2, HOUSEHOLD)
        ps.executeQuery().use { rs -> buildList { while (rs.next()) Role.of(rs.getString(3))?.let { add(Invitation(rs.getLong(1), rs.getString(2), it, rs.getString(4), rs.getLong(5))) } } }
    }

    /** What an admin sees of every household (decision 10): name, member count, active owners. Never contents. */
    data class HouseholdInfo(val id: Long, val name: String, val members: Int, val activeOwners: Int)

    @Synchronized
    fun households(): List<HouseholdInfo> = conn.prepareStatement(
        "SELECT g.id, g.name, (SELECT COUNT(*) FROM memberships m WHERE m.garage_id=g.id AND m.status='active'), " +
            "(SELECT COUNT(*) FROM memberships m JOIN users u ON u.id=m.user_id WHERE m.garage_id=g.id AND m.status='active' AND m.role='owner' AND u.status='active') " +
            "FROM garages g WHERE g.kind=? AND g.status='active' ORDER BY g.name COLLATE NOCASE, g.id",
    ).use { ps ->
        ps.setString(1, HOUSEHOLD)
        ps.executeQuery().use { rs -> buildList { while (rs.next()) add(HouseholdInfo(rs.getLong(1), rs.getString(2), rs.getInt(3), rs.getInt(4))) } }
    }

    /**
     * Orphaned household (section 9.3): admin [adminId] makes an existing active member [targetId] an owner,
     * only while the household has no active owner. Never anyone outside it, so not the admin unless already
     * a member.
     */
    @Synchronized
    fun rescueOwner(garageId: Long, adminId: Long, targetId: Long): MemberResult {
        if (!activeAdmin(adminId)) return memberResult(MemberChange.NOT_ALLOWED)
        householdOr(garageId).second?.let { return memberResult(it) }
        if (activeOwners(garageId) > 0) return memberResult(MemberChange.UNCHANGED)
        val m = membership(garageId, targetId)?.takeIf { it.active && user(targetId)?.active == true } ?: return memberResult(MemberChange.NOT_FOUND)
        conn.prepareStatement("UPDATE memberships SET role='owner' WHERE garage_id=? AND user_id=?").use { it.setLong(1, garageId); it.setLong(2, targetId); it.executeUpdate() }
        return MemberResult(MemberChange.DONE, oldRole = m.role)
    }

    /** Membership changes in [garageId], and vehicles moved or copied in or out, for its members page, newest first. */
    @Synchronized
    fun memberAudit(garageId: Long, limit: Int = 15): List<AuditEntry> = conn.prepareStatement(
        "SELECT $auditCols FROM audit WHERE garage_id=? AND (action LIKE 'member\\_%' ESCAPE '\\' OR action LIKE 'vehicle\\_%' ESCAPE '\\' OR action IN ('household_created','household_renamed','app_passwords_revoked')) ORDER BY id DESC LIMIT ?",
    ).use { ps -> ps.setLong(1, garageId); ps.setInt(2, limit); ps.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.auditEntry()) } } }

    /** Household garages [userId] is an active owner of (where an admin's invite may place someone, section 2). */
    fun householdsOwnedBy(userId: Long): List<MyGarage> = garagesOf(userId).filter { it.kind == HOUSEHOLD && it.role == Role.OWNER }

    /** Why an account change was refused (docs/PEOPLE-DESIGN.md section 9). */
    enum class Change { DONE, UNCHANGED, NOT_FOUND, SELF, LAST_ADMIN, NOT_ALLOWED }

    private fun activeAdmin(userId: Long): Boolean = user(userId)?.let { it.active && it.isAdmin } == true

    /**
     * Disables or enables [targetId] for the admin [actorId]. Counted and changed under the store lock,
     * so the last active admin can never be disabled, even by two requests at once. Disabling signs
     * every browser session out (`sessions_valid_after`), so enabling again doesn't revive old cookies.
     */
    @Synchronized
    fun setAccountActive(actorId: Long, targetId: Long, active: Boolean, nowMs: Long = System.currentTimeMillis()): Change {
        if (!activeAdmin(actorId)) return Change.NOT_ALLOWED
        val target = user(targetId) ?: return Change.NOT_FOUND
        if (targetId == actorId) return Change.SELF
        if (target.active == active) return Change.UNCHANGED
        if (!active && target.isAdmin && activeAdminCount() <= 1) return Change.LAST_ADMIN
        conn.prepareStatement("UPDATE users SET status=?, sessions_valid_after=CASE WHEN ?=1 THEN sessions_valid_after ELSE ? END WHERE id=?").use {
            it.setString(1, if (active) "active" else "disabled"); it.setInt(2, if (active) 1 else 0); it.setLong(3, nowMs); it.setLong(4, targetId); it.executeUpdate()
        }
        return Change.DONE
    }

    /**
     * Grants or removes server admin. The actor must still be an active admin when the change runs,
     * and the last active admin can't lose it: of two admins removing each other at once, one wins.
     */
    @Synchronized
    fun setAdminBy(actorId: Long, targetId: Long, admin: Boolean): Change {
        if (!activeAdmin(actorId)) return Change.NOT_ALLOWED
        val target = user(targetId) ?: return Change.NOT_FOUND
        if (targetId == actorId) return Change.SELF
        if (target.isAdmin == admin) return Change.UNCHANGED
        if (!admin && target.active && activeAdminCount() <= 1) return Change.LAST_ADMIN
        setAdmin(targetId, admin)
        return Change.DONE
    }

    /** `garage-server make-admin <username>` (break-glass from the shell): admin on, and the account enabled again. */
    @Synchronized
    fun makeAdminFromShell(userId: Long) {
        conn.prepareStatement("UPDATE users SET is_admin=1, status='active' WHERE id=?").use { it.setLong(1, userId); it.executeUpdate() }
    }

    // ------------------------------------------------------------ delete, trash, restore (docs/PEOPLE-DESIGN.md section 7)

    /** A garage that goes to the trash with its account, and the role the person had in it. */
    data class TrashedGarage(val id: Long, val kind: String, val name: String, val role: Role)

    /** What [deleteAccount] removed: enough to write `account.json` and to restore the account. */
    data class DeletedAccount(
        val userId: Long, val username: String, val displayName: String?, val createdMs: Long?, val isAdmin: Boolean,
        val garages: List<TrashedGarage>, val identities: List<Identity>, val settings: Map<String, Stamped>, val appPasswords: Int,
    )

    private data class PlanRow(val garage: MyGarage, val others: Int, val otherOwners: Int)

    sealed interface DeletePlan {
        data class Ok(val garagesToTrash: List<TrashedGarage>, val leaves: List<MyGarage>, val identities: List<Identity>) : DeletePlan
        data object NotFound : DeletePlan
        data object LastAdmin : DeletePlan
        /** The person is the last active owner of these households, which still have other members. */
        data class LastOwner(val households: List<String>) : DeletePlan
    }

    /**
     * What deleting [userId] would do, or why it can't: the last active admin can't go (section 9.1),
     * nor the last active owner of a household that still has other members (section 9.2). Garages
     * where they are the only member go to the trash with them; they leave the others.
     */
    @Synchronized
    fun deletePlan(userId: Long): DeletePlan {
        val u = user(userId) ?: return DeletePlan.NotFound
        if (u.isAdmin && u.active && activeAdminCount() <= 1) return DeletePlan.LastAdmin
        val mine = conn.prepareStatement(
            "SELECT g.id, g.kind, g.name, m.role, (SELECT COUNT(*) FROM memberships x WHERE x.garage_id=g.id AND x.user_id<>m.user_id AND x.status='active'), " +
                "(SELECT COUNT(*) FROM memberships x JOIN users ux ON ux.id=x.user_id WHERE x.garage_id=g.id AND x.user_id<>m.user_id AND x.role='owner' AND x.status='active' AND ux.status='active') " +
                "FROM memberships m JOIN garages g ON g.id=m.garage_id WHERE m.user_id=? AND m.status='active' AND g.status='active' ORDER BY g.id",
        ).use { ps ->
            ps.setLong(1, userId)
            ps.executeQuery().use { rs -> buildList { while (rs.next()) Role.of(rs.getString(4))?.let { add(PlanRow(MyGarage(rs.getLong(1), rs.getString(2), rs.getString(3), it, rs.getInt(5) + 1), rs.getInt(5), rs.getInt(6))) } } }
        }
        val trash = mutableListOf<TrashedGarage>()
        val leaves = mutableListOf<MyGarage>()
        val blocked = mutableListOf<String>()
        for (r in mine) {
            val g = r.garage
            if (r.others == 0) trash += TrashedGarage(g.id, g.kind, g.name, g.role)
            else {
                if (g.role == Role.OWNER && r.otherOwners == 0) blocked += g.name
                leaves += g
            }
        }
        if (blocked.isNotEmpty()) return DeletePlan.LastOwner(blocked)
        return DeletePlan.Ok(trash, leaves, identities(userId))
    }

    /**
     * Deletes [userId] in one transaction, after the [deletePlan] checks pass again under the lock:
     * the garages where they are the only member are marked `deleted` (the caller moves their folders
     * to the trash), and the user row, sign-in state, recovery codes, personal settings, identities,
     * app passwords, memberships, notification targets, push subscriptions and sent-alert marks go.
     * With [blockIdentities] their single sign-on identities can't make a new account (section 6.3).
     * Audit entries stay; they name the person as text.
     */
    @Synchronized
    fun deleteAccount(userId: Long, blockIdentities: Boolean, nowMs: Long = System.currentTimeMillis()): Pair<DeletePlan, DeletedAccount?> {
        val plan = deletePlan(userId)
        if (plan !is DeletePlan.Ok) return plan to null
        val row = conn.prepareStatement("SELECT username, display_name, created, is_admin FROM users WHERE id=?").use { ps ->
            ps.setLong(1, userId); ps.executeQuery().use { rs -> rs.next(); listOf(rs.getString(1), rs.getString(2), rs.getLong(3).takeIf { !rs.wasNull() }, rs.getInt(4) == 1) }
        }
        val settings = conn.prepareStatement("SELECT key,value,updated_at FROM user_settings WHERE user_id=?").use { ps ->
            ps.setLong(1, userId); ps.executeQuery().use { rs -> buildMap { while (rs.next()) put(rs.getString(1), Stamped(rs.getString(2), rs.getLong(3))) } }
        }
        val appPasswords = conn.prepareStatement("SELECT COUNT(*) FROM app_passwords WHERE user_id=?").use { ps -> ps.setLong(1, userId); ps.executeQuery().use { it.next(); it.getInt(1) } }
        tx {
            for (g in plan.garagesToTrash) conn.prepareStatement("UPDATE garages SET status='deleted' WHERE id=?").use { it.setLong(1, g.id); it.executeUpdate() }
            if (blockIdentities) for (i in plan.identities) blockIdentity(i.issuer, i.subject, nowMs)
            for (table in listOf("user_auth", "recovery_codes", "user_settings", "user_identities", "app_passwords", "memberships", "notify_targets", "push_subscriptions", "notified_alerts")) {
                conn.prepareStatement("DELETE FROM $table WHERE user_id=?").use { it.setLong(1, userId); it.executeUpdate() }
            }
            conn.prepareStatement("DELETE FROM users WHERE id=?").use { it.setLong(1, userId); it.executeUpdate() }
        }
        return plan to DeletedAccount(userId, row[0] as String, row[1] as String?, row[2] as Long?, row[3] as Boolean, plan.garagesToTrash, plan.identities, settings, appPasswords)
    }

    sealed interface RestoreResult {
        data class Done(val userId: Long) : RestoreResult
        data class Refused(val message: String) : RestoreResult
    }

    /**
     * Brings a deleted account back from `account.json` (section 7): a new user row (new id, same
     * username, display name, created time and admin flag, no password, no identities, no app
     * passwords), owner (or earlier) membership of its trashed garages, which become active again,
     * and its personal settings. The caller has already moved the garage folders back.
     */
    @Synchronized
    fun restoreAccount(a: DeletedAccount, nowMs: Long = System.currentTimeMillis()): RestoreResult {
        if (usernameTaken(a.username) || usernameReserved(a.username, nowMs)) return RestoreResult.Refused("The username \"${a.username}\" is taken now, so this account can't be restored.")
        for (g in a.garages) if (garage(g.id)?.status != "deleted") return RestoreResult.Refused("Garage ${g.id} isn't in the trash any more.")
        return tx {
            val uid = nextUserId()
            conn.prepareStatement("INSERT INTO users(id,username,pw_hash,is_admin,status,created,display_name,sessions_valid_after) VALUES(?,?,?,?,'active',?,?,?)").use {
                it.setLong(1, uid); it.setString(2, a.username); it.setString(3, NO_PASSWORD); it.setInt(4, if (a.isAdmin) 1 else 0)
                it.setLong(5, a.createdMs ?: nowMs); it.setString(6, a.displayName); it.setLong(7, nowMs); it.executeUpdate()
            }
            for (g in a.garages) {
                conn.prepareStatement("UPDATE garages SET status='active' WHERE id=?").use { it.setLong(1, g.id); it.executeUpdate() }
                insertMembership(g.id, uid, g.role, nowMs)
            }
            for ((k, v) in a.settings) putUserSetting(uid, k, v.value, v.updatedAt)
            RestoreResult.Done(uid)
        }
    }

    /**
     * Marks a trashed garage as purged (its folder is gone); the row stays so its id is never reused. A deleted
     * household's member rows, kept for a restore, go now.
     */
    @Synchronized
    fun markPurged(garageId: Long) {
        tx {
            val n = conn.prepareStatement("UPDATE garages SET status='purged' WHERE id=? AND status='deleted'").use { it.setLong(1, garageId); it.executeUpdate() }
            if (n == 1) for (table in listOf("memberships", "notified_alerts")) {
                conn.prepareStatement("DELETE FROM $table WHERE garage_id=?").use { it.setLong(1, garageId); it.executeUpdate() }
            }
        }
    }

    // ------------------------------------------------------------ delete a household (docs/PEOPLE-DESIGN.md section 7.1)

    /** A member of a deleted household: who lost access and how many of their phones were disconnected. */
    data class DroppedMember(val userId: Long, val username: String, val role: Role, val phones: Int)

    /** What [deleteHousehold] did: the household, everyone who was in it, the app passwords revoked. */
    data class DeletedHousehold(val garage: Garage, val members: List<DroppedMember>, val appPasswords: Int)

    sealed interface HouseholdDelete {
        data class Done(val deleted: DeletedHousehold) : HouseholdDelete
        data class Refused(val change: MemberChange) : HouseholdDelete
    }

    /**
     * Owner [actorId] deletes household [garageId] (section 7.1), under the store lock: the garage is marked
     * `deleted` (the caller moves its folder to the trash), so `call.garage()`, the switcher and sync refuse it
     * at once; every app password bound to it is deleted (for all members), pending invitations and sent-alert
     * marks go. The active member rows stay, untouched, so a restore brings everyone back with their roles; they
     * grant nothing while the garage isn't active, and the purge deletes them. A private garage is never deleted
     * this way ([MemberChange.PRIVATE]); only an active owner may do it ([MemberChange.NOT_ALLOWED]).
     */
    @Synchronized
    fun deleteHousehold(garageId: Long, actorId: Long): HouseholdDelete {
        val (g, refused) = householdOr(garageId)
        if (refused != null) return HouseholdDelete.Refused(refused)
        if (!isActiveOwner(garageId, actorId)) return HouseholdDelete.Refused(MemberChange.NOT_ALLOWED)
        val members = members(garageId).filter { it.active }.map { DroppedMember(it.userId, it.username, it.role, it.phones) }
        val revoked = tx {
            conn.prepareStatement("UPDATE garages SET status='deleted' WHERE id=? AND status='active'").use { it.setLong(1, garageId); it.executeUpdate() }
            conn.prepareStatement("DELETE FROM memberships WHERE garage_id=? AND status<>'active'").use { it.setLong(1, garageId); it.executeUpdate() }
            conn.prepareStatement("DELETE FROM notified_alerts WHERE garage_id=?").use { it.setLong(1, garageId); it.executeUpdate() }
            revokeGarageAppPasswords(garageId)
        }
        return HouseholdDelete.Done(DeletedHousehold(g!!, members, revoked))
    }

    /**
     * Makes deleted household [garageId] active again (the caller has moved its folder back). Its member rows
     * are still there, minus the people whose accounts were deleted meanwhile; with nobody left it stays in the
     * trash. Returns the members who are back. No app passwords come back: phones connect again with new ones.
     */
    @Synchronized
    fun restoreHousehold(garageId: Long): Pair<RestoreResult, List<Member>> {
        val g = garage(garageId)
        if (g == null || g.kind != HOUSEHOLD || g.status != "deleted") return RestoreResult.Refused("That household isn't in the trash any more.") to emptyList()
        val members = members(garageId).filter { it.active }
        if (members.isEmpty()) return RestoreResult.Refused("Nobody who was in ${g.name} has an account any more, so it can't be restored.") to emptyList()
        conn.prepareStatement("UPDATE garages SET status='active' WHERE id=? AND status='deleted'").use { it.setLong(1, garageId); it.executeUpdate() }
        return RestoreResult.Done(members.firstOrNull { it.role == Role.OWNER }?.userId ?: members.first().userId) to members
    }

    private fun blockIdentity(issuer: String, subject: String, nowMs: Long) {
        conn.prepareStatement("INSERT OR IGNORE INTO blocked_identities(issuer,subject,blocked_at) VALUES(?,?,?)").use { it.setString(1, issuer); it.setString(2, subject); it.setLong(3, nowMs); it.executeUpdate() }
    }

    /** A deleted account's identity that may not make a new account by single sign-on (section 6.3). */
    @Synchronized
    fun identityBlocked(issuer: String, subject: String): Boolean = conn.prepareStatement("SELECT 1 FROM blocked_identities WHERE issuer=? AND subject=?").use { ps ->
        ps.setString(1, issuer); ps.setString(2, subject); ps.executeQuery().use { it.next() }
    }

    /** Expired, used and revoked invites are kept [INVITE_KEEP_MS] (so audit details resolve), then deleted. */
    @Synchronized
    fun pruneInvites(nowMs: Long = System.currentTimeMillis()): Int {
        val before = nowMs - INVITE_KEEP_MS
        return conn.prepareStatement("DELETE FROM invites WHERE used_at<? OR revoked_at<? OR expires<?").use { it.setLong(1, before); it.setLong(2, before); it.setLong(3, before); it.executeUpdate() }
    }

    // ------------------------------------------------------------ audit (section 14.4)

    @Synchronized
    fun audit(action: String, actorUser: Long? = null, actorName: String? = null, garageId: Long? = null, target: String? = null, detail: String? = null, ip: String? = null, nowMs: Long = System.currentTimeMillis()) {
        conn.prepareStatement("INSERT INTO audit(at,actor_user,actor_name,garage_id,action,target,detail,ip) VALUES(?,?,?,?,?,?,?,?)").use {
            it.setLong(1, nowMs)
            if (actorUser == null) it.setNull(2, java.sql.Types.INTEGER) else it.setLong(2, actorUser)
            it.setString(3, actorName)
            if (garageId == null) it.setNull(4, java.sql.Types.INTEGER) else it.setLong(4, garageId)
            it.setString(5, action); it.setString(6, target); it.setString(7, detail?.take(500)); it.setString(8, ip)
            it.executeUpdate()
        }
    }

    @Synchronized
    fun auditActions(): List<String> = conn.createStatement().use { st -> st.executeQuery("SELECT action FROM audit ORDER BY id").use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } } }

    data class AuditEntry(val id: Long, val at: Long, val actorUser: Long?, val actorName: String?, val garageId: Long?, val action: String, val target: String?, val detail: String?, val ip: String?)

    private val auditCols = "id,at,actor_user,actor_name,garage_id,action,target,detail,ip"

    private fun java.sql.ResultSet.auditEntry() = AuditEntry(
        getLong(1), getLong(2), getLong(3).takeIf { !wasNull() }, getString(4), getLong(5).takeIf { !wasNull() }, getString(6), getString(7), getString(8), getString(9),
    )

    /**
     * Settings › Audit: newest first. [actions] limits to an action group; [username] matches the
     * actor or the target (case-insensitive). Returns one page plus whether there is a next one.
     */
    @Synchronized
    fun auditEntries(actions: Set<String>? = null, username: String? = null, offset: Int = 0, limit: Int = 50): Pair<List<AuditEntry>, Boolean> {
        val where = buildList {
            if (actions != null) add("action IN (${actions.joinToString(",") { "?" }})")
            if (!username.isNullOrBlank()) add("(actor_name=? COLLATE NOCASE OR target=? COLLATE NOCASE)")
        }
        val sql = "SELECT $auditCols FROM audit" + (if (where.isEmpty()) "" else " WHERE " + where.joinToString(" AND ")) + " ORDER BY id DESC LIMIT ? OFFSET ?"
        val rows = conn.prepareStatement(sql).use { ps ->
            var i = 1
            actions?.forEach { ps.setString(i++, it) }
            if (!username.isNullOrBlank()) { ps.setString(i++, username.trim()); ps.setString(i++, username.trim()) }
            ps.setInt(i++, limit + 1); ps.setInt(i, offset.coerceAtLeast(0))
            ps.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.auditEntry()) } }
        }
        return rows.take(limit) to (rows.size > limit)
    }

    /**
     * What a member sees of the audit log: entries about their own account (actor or target, since the
     * account was made, so a reused username doesn't show an earlier person's entries) and membership
     * changes in the garages they are in.
     */
    @Synchronized
    fun auditForPerson(userId: Long, username: String, sinceMs: Long, garageIds: Collection<Long>, actions: Set<String>, limit: Int = 20): List<AuditEntry> {
        val inGarages = if (garageIds.isEmpty()) "" else " OR (garage_id IN (${garageIds.joinToString(",") { "?" }}) AND action LIKE 'member\\_%' ESCAPE '\\')"
        val sql = "SELECT $auditCols FROM audit WHERE at>=? AND action IN (${actions.joinToString(",") { "?" }}) AND (actor_user=? OR target=?$inGarages) ORDER BY id DESC LIMIT ?"
        return conn.prepareStatement(sql).use { ps ->
            var i = 1
            ps.setLong(i++, sinceMs)
            actions.forEach { ps.setString(i++, it) }
            ps.setLong(i++, userId); ps.setString(i++, username)
            garageIds.forEach { ps.setLong(i++, it) }
            ps.setInt(i, limit)
            ps.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.auditEntry()) } }
        }
    }

    @Synchronized
    fun userCreated(userId: Long): Long = conn.prepareStatement("SELECT created FROM users WHERE id=?").use { ps ->
        ps.setLong(1, userId); ps.executeQuery().use { if (it.next()) it.getLong(1) else 0L }
    }

    /** Audit entries are kept [AUDIT_KEEP_MS] (MULTI-USER-DESIGN.md section 14.4); the retention loop deletes older ones. */
    @Synchronized
    fun pruneAudit(nowMs: Long = System.currentTimeMillis()): Int =
        conn.prepareStatement("DELETE FROM audit WHERE at<?").use { it.setLong(1, nowMs - AUDIT_KEEP_MS); it.executeUpdate() }

    companion object {
        fun privateName(username: String) = "$username's garage"
        /** pw_hash of an account made by single sign-on: never matches a password ([Passwords.verify] needs an argon2id hash). */
        const val NO_PASSWORD = "!sso"
        const val HOUSEHOLD = "household"
        /** `app_passwords.scope`: only the bound garage, or every garage of the user (section 15). */
        const val SCOPE_GARAGE = "garage"
        const val SCOPE_ALL = "all"
        /** Open invites per admin, so a script can't fill the table (docs/PEOPLE-DESIGN.md section 4). */
        const val MAX_OPEN_INVITES = 20
        const val INVITE_KEEP_MS = 30L * 24 * 3600 * 1000
        const val AUDIT_KEEP_MS = 90L * 24 * 3600 * 1000
        /** Household garages one account may have made (and not deleted). */
        const val MAX_HOUSEHOLDS = 20
    }
}

/** Household names: what people type, trimmed; no control characters (MULTI-USER-DESIGN.md section 4.1). */
object GarageNames {
    const val MAX = 60
    const val RULE = "Name: 1 to $MAX characters."
    fun clean(raw: String?): String? = raw?.trim()?.replace(Regex("\\s+"), " ")?.takeIf { it.isNotEmpty() && it.length <= MAX && it.none(Char::isISOControl) }
}

/** Username rules from first-run setup (docs/MULTI-USER-DESIGN.md section 5.1); unique ignoring case ([InstanceStore.usernameTaken]). */
object Usernames {
    private val RE = Regex("[A-Za-z0-9._-]{3,32}")
    const val RULE = "Username: 3 to 32 letters, digits, dots, dashes or underscores."
    fun valid(name: String): Boolean = RE.matches(name)
}

internal fun sha256Hex(s: String): String = sha256Hex(s.toByteArray(Charsets.UTF_8))
