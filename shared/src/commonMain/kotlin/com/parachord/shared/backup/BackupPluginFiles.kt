package com.parachord.shared.backup

import com.parachord.shared.plugin.PluginFileAccess

/**
 * The downloaded plug-in files, as a backup sees them.
 *
 * `PluginFileAccess` is an `expect class` bound to a platform, so a backup is
 * given this narrow view of it instead — the same four operations with none of
 * the platform, which is also what lets a test run a whole
 * export-and-restore.
 */
interface BackupPluginFiles {
    fun list(): List<String>

    fun read(name: String): String

    fun write(name: String, content: String)

    fun delete(name: String)
}

/** The production view: the app's own cached `.axe` files. */
fun backupPluginFiles(access: PluginFileAccess): BackupPluginFiles = object : BackupPluginFiles {
    override fun list(): List<String> = access.listCachedPlugins()

    override fun read(name: String): String = access.readCachedPlugin(name)

    override fun write(name: String, content: String) = access.writeCachedPlugin(name, content)

    override fun delete(name: String) = access.deleteCachedPlugin(name)
}
