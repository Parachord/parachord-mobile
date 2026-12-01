package com.parachord.shared.sync

/**
 * The Collection's Sync button (header and the empty tabs' "Sync now"): it
 * asks which service, then opens that service's "Configure what syncs" sheet,
 * the same sheet Settings › Sync uses. A service that doesn't sync yet opens
 * it as the enable gate (sync turns on at Done); one that syncs opens it to
 * change what syncs. Both apps draw these rows.
 */
data class CollectionSyncChoice(
    val providerId: String,
    val name: String,
    val syncing: Boolean,
) {
    /** The row's second line. */
    val hint: String get() = if (syncing) CollectionSyncCopy.SYNCING else CollectionSyncCopy.NOT_SYNCING
}

/** The sync services, in the order the picker lists them. */
val COLLECTION_SYNC_PROVIDERS: List<Pair<String, String>> = listOf(
    "spotify" to "Spotify",
    "applemusic" to "Apple Music",
    "listenbrainz" to "ListenBrainz",
)

/**
 * One row per sync service the person can use here ([connected]: each app
 * decides that as its Settings › Sync cards do), marked syncing when it's in
 * [syncing] (`syncingProviders`). Empty: nothing connected, so the picker
 * sends the person to Settings instead.
 */
fun collectionSyncChoices(connected: Set<String>, syncing: Set<String>): List<CollectionSyncChoice> =
    COLLECTION_SYNC_PROVIDERS
        .filter { (id, _) -> id in connected }
        .map { (id, name) -> CollectionSyncChoice(id, name, id in syncing) }

object CollectionSyncCopy {
    const val TITLE = "Sync your library"
    const val MESSAGE = "Pick a service to choose what syncs."
    const val SYNCING = "Syncing"
    const val NOT_SYNCING = "Not syncing"
    const val NONE_CONNECTED = "Connect Spotify, Apple Music or ListenBrainz in Settings to sync your library."
    const val OPEN_SETTINGS = "Open Settings"

    /** Said once a service's sync is turned on from the picker. */
    fun startedSyncing(name: String): String = "Syncing $name…"
}
