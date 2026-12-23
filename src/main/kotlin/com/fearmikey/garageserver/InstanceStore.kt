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

data class AppPassword(val id: Long, val label: String, val createdMs: Long, val lastUsedMs: Long?)

/** What an app password unlocks: one user and the garage it is bound to (section 8). */
data class AppPasswordBinding(val userId: Long, val garageId: Long)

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
            st.executeUpdate(
                "CREATE TABLE IF NOT EXISTS invites(id INTEGER PRIMARY KEY, token_hash TEXT UNIQUE NOT NULL, created_by INTEGER NOT NULL, " +
                    "created INTEGER NOT NULL, expires INTEGER NOT NULL, username TEXT, is_admin INTEGER NOT NULL DEFAULT 0, " +
                    "garage_id INTEGER, garage_role TEXT, note TEXT, used_by INTEGER, used_at INTEGER, revoked_at INTEGER)",
            )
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
        insertAccount(username, Passwords.hash(password), isAdmin, null, nowMs)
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

    private fun insertAccount(username: String, pwHash: String, isAdmin: Boolean, displayName: String?, nowMs: Long): Pair<Long, Long> {
        val uid = conn.prepareStatement("INSERT INTO users(username,pw_hash,is_admin,status,created,display_name) VALUES(?,?,?,'active',?,?)").use {
            it.setString(1, username); it.setString(2, pwHash); it.setInt(3, if (isAdmin) 1 else 0); it.setLong(4, nowMs); it.setString(5, displayName?.take(80)); it.executeUpdate()
            lastId()
        }
        val orphan = conn.createStatement().use { st ->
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

    internal fun insertMembership(gid: Long, uid: Long, role: Role, nowMs: Long) {
        conn.prepareStatement("INSERT OR IGNORE INTO memberships(garage_id,user_id,role,status,notify,created) VALUES(?,?,?,'active',1,?)").use {
            it.setLong(1, gid); it.setLong(2, uid); it.setString(3, role.wire); it.setLong(4, nowMs); it.executeUpdate()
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

    /** Creates an app password and returns its plain text, shown to the user once. */
    @Synchronized
    fun createAppPassword(userId: Long, garageId: Long, label: String, nowMs: Long = System.currentTimeMillis()): String {
        val plain = Passwords.token(18)
        conn.prepareStatement("INSERT INTO app_passwords(label,hash,created,user_id,garage_id,scope) VALUES(?,?,?,?,?,'garage')").use {
            it.setString(1, label.take(60)); it.setString(2, Passwords.hash(plain)); it.setLong(3, nowMs); it.setLong(4, userId); it.setLong(5, garageId); it.executeUpdate()
        }
        return plain
    }

    /** [userId]'s app passwords bound to [garageId] (the Backups page lists only mine for this garage). */
    @Synchronized
    fun appPasswords(userId: Long, garageId: Long): List<AppPassword> = conn.prepareStatement(
        "SELECT id,label,created,last_used FROM app_passwords WHERE user_id=? AND garage_id=? ORDER BY id",
    ).use { ps ->
        ps.setLong(1, userId); ps.setLong(2, garageId)
        ps.executeQuery().use { rs -> buildList { while (rs.next()) add(AppPassword(rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getLong(4).takeIf { !rs.wasNull() })) } }
    }

    /** Revokes one of [userId]'s app passwords for [garageId]; an id from another user or garage does nothing. */
    @Synchronized
    fun revokeAppPassword(userId: Long, garageId: Long, id: Long): Boolean =
        conn.prepareStatement("DELETE FROM app_passwords WHERE id=? AND user_id=? AND garage_id=?").use { it.setLong(1, id); it.setLong(2, userId); it.setLong(3, garageId); it.executeUpdate() } == 1

    /** Revokes every app password bound to [garageId], whoever made it (erasing the garage's data); returns how many. */
    @Synchronized
    fun revokeGarageAppPasswords(garageId: Long): Int =
        conn.prepareStatement("DELETE FROM app_passwords WHERE garage_id=?").use { it.setLong(1, garageId); it.executeUpdate() }

    /**
     * HTTP Basic for WebDAV and sync: the username picks the user, the password must match one of
     * **that user's** app passwords, and the request then uses its bound garage. Records last use.
     */
    fun checkAppPassword(username: String, password: String, nowMs: Long = System.currentTimeMillis()): AppPasswordBinding? {
        if (password.isEmpty()) return null
        val user = userByName(username)?.takeIf { it.active } ?: return null
        val rows = synchronized(this) {
            conn.prepareStatement("SELECT id,hash,garage_id FROM app_passwords WHERE user_id=?").use { ps ->
                ps.setLong(1, user.id)
                ps.executeQuery().use { rs -> buildList { while (rs.next()) add(Triple(rs.getLong(1), rs.getString(2), rs.getLong(3))) } }
            }
        }
        val match = rows.firstOrNull { Passwords.verify(password, it.second) } ?: return null
        synchronized(this) {
            conn.prepareStatement("UPDATE app_passwords SET last_used=? WHERE id=?").use { it.setLong(1, nowMs); it.setLong(2, match.first); it.executeUpdate() }
        }
        return AppPasswordBinding(user.id, match.third)
    }

    @Synchronized
    fun appPasswordCount(): Int = conn.createStatement().use { st -> st.executeQuery("SELECT COUNT(*) FROM app_passwords").use { it.next(); it.getInt(1) } }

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

    companion object {
        fun privateName(username: String) = "$username's garage"
        /** pw_hash of an account made by single sign-on: never matches a password ([Passwords.verify] needs an argon2id hash). */
        const val NO_PASSWORD = "!sso"
    }
}
