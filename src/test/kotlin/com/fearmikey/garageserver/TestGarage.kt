package com.fearmikey.garageserver

import java.io.File

/*
 * Test access to a data folder in the garages layout: account #1 and its private garage #1,
 * which is what /setup makes on a new install and what the migration makes of an old one.
 */

val Config.g1: GaragePaths get() = garage(1)
val Config.syncDb: File get() = garage(1).syncDb
val Config.snapshotsDir: File get() = garage(1).snapshotsDir
fun Config.blobFile(sha256: String): File = garage(1).blobFile(sha256)

/** Settings as user 1 sees garage 1, plus the account helpers the tests used on the old single Store. */
class TestStore(val config: Config) : SettingsAccess {
    val instance = InstanceStore(config.serverDb)
    val state = Store(config.g1.stateDb)
    private val scoped = ScopedSettings(instance, 1, state)

    override fun setting(key: String) = scoped.setting(key)
    override fun setSetting(key: String, value: String?) = scoped.setSetting(key, value)
    override fun sharedSetting(key: String) = scoped.sharedSetting(key)
    override fun sharedSettings() = scoped.sharedSettings()
    override fun putSharedSetting(key: String, value: String, updatedAt: Long) = scoped.putSharedSetting(key, value, updatedAt)
    override fun putSharedSettings(values: Map<String, Stamped>) = scoped.putSharedSettings(values)
    override fun currentSnapshotId() = state.currentSnapshotId()

    fun createAppPassword(label: String) = instance.createAppPassword(1, 1, label)
    fun createUser(username: String, password: String) = instance.createAccount(username, password, isAdmin = true)
    fun checkUser(username: String, password: String) = instance.checkUser(username, password) != null
    fun snapshots() = state.snapshots()
    fun currentSnapshot() = state.currentSnapshot()
}

fun Ingestor(config: Config, store: TestStore, onAppearance: (AppAppearance) -> Unit = {}) = Ingestor(config, config.g1, store.state, onAppearance)
fun SyncMaterializer(config: Config, store: TestStore, sync: SyncStore) = SyncMaterializer(config.g1, store.state, sync)
