package com.parachord.shared.playlist

import com.parachord.shared.format.TimeAgo
import com.parachord.shared.platform.currentTimeMillis
import com.parachord.shared.sync.PlaylistSyncChannel

/**
 * The playlist page's sync line (#898, desktop parachord#1702), as data: where
 * a playlist comes from and where it goes. One row of service icons joined by
 * arrows, a menu per service and one for the row, and a line under it. It
 * replaced the "Syncs to X" badges. A port of desktop's
 * `lib/playlist-sync-line.js` (the model and the line) and the menus of its
 * `components/playlist-sync-line.js`; both apps only draw it.
 *
 * - The origin is the service it's pulled from, else Parachord itself.
 * - The parties are that source, then its push mirrors.
 * - Two-way (⇄ between every pair) under N-way sync (`sync_engine_mode` new)
 *   unless the playlist is mirror only; otherwise one-way, the source → its mirrors.
 * - Paused is "Keep local only": the links stay, nothing is sent.
 * - Addable: connected services it could also sync to; pending: services
 *   switched on that have no copy yet (the next sync makes it).
 *
 * One difference from desktop: a mirror is never "deleted" here. Desktop marks
 * a mirror its service deleted (`pendingAction` `remote-deleted`) and keeps it;
 * mobile detaches it instead (dead-mirror reconcile, #527), so the only problem
 * is a service that isn't connected.
 */
enum class SyncLineRole { SOURCE, MIRROR }

/** What's wrong with a party: its service isn't connected for sync. */
enum class SyncLineProblem { SIGNED_OUT }

data class SyncLineParty(
    val id: String,
    val role: SyncLineRole,
    /** When this mirror was last synced (epoch ms), or null; always null for the source. */
    val syncedAt: Long?,
    val problem: SyncLineProblem?,
    /** The playlist's page on that service, for "Open in X", or null. */
    val pageUrl: String? = null,
)

data class SyncLineModel(
    /** The service it's pulled from, or null for a playlist made here. */
    val sourceId: String?,
    val parties: List<SyncLineParty>,
    val twoWay: Boolean,
    val paused: Boolean,
    val lastSyncedAt: Long?,
    val addable: List<String>,
    val pending: List<String>,
) {
    val source: SyncLineParty? get() = parties.firstOrNull { it.role == SyncLineRole.SOURCE }
    val mirrors: List<SyncLineParty> get() = parties.filter { it.role == SyncLineRole.MIRROR }
}

/** What a sync line menu item does. */
enum class SyncLineAction {
    /** Open the service's plug-in settings (sign in, sync settings). */
    OPEN_PLUGIN,
    /** Stop syncing to a mirror (asks keep or delete when it has a copy). */
    STOP,
    /** Start syncing to a service. */
    START,
    /** Keep local only / Resume syncing. */
    TOGGLE_LOCAL_ONLY,
    /** Open the playlist on the service ([SyncLineMenuItem.url]). */
    OPEN_PAGE,
    /** A line that only informs ("X: on the next sync"). */
    NONE,
}

data class SyncLineMenuItem(
    val label: String,
    val action: SyncLineAction,
    /** The service it acts on; null for Keep local only. */
    val providerId: String? = null,
    val enabled: Boolean = true,
    /** Draw a separator above this item. */
    val separatorBefore: Boolean = false,
    /** For [SyncLineAction.OPEN_PAGE]. */
    val url: String? = null,
)

data class SyncLineMenu(val heading: String, val items: List<SyncLineMenuItem>)

object PlaylistSyncLine {
    /** Parachord's own icon: a playlist made here, or where a pulled playlist with no mirrors goes. */
    const val HERE_LABEL = "This playlist, in Parachord"
    const val ROW_MENU_LABEL = "Sync options"
    const val ROW_HEADING = "Sync"

    /**
     * The model, or null when there's nothing to show (no source and no mirror).
     * [mirrors] is each push mirror's provider (the source left out, shared
     * [PlaylistOrigin.pushMirrors]) with when it was last synced, in the order
     * to draw them. [channels] is the playlist's Sync menu channels
     * ([com.parachord.shared.sync.PlaylistSyncChannelManager.getChannels]).
     * [pageUrls] is each party's page on its service, where it has one.
     */
    fun model(
        sourceId: String?,
        mirrors: List<Pair<String, Long?>>,
        localOnly: Boolean,
        channels: List<PlaylistSyncChannel>,
        nway: Boolean,
        mirrorOnly: Boolean,
        mirrorForced: Boolean,
        pageUrls: Map<String, String> = emptyMap(),
    ): SyncLineModel? {
        val pushMirrors = mirrors.filter { it.first != sourceId }.distinctBy { it.first }
        if (sourceId == null && pushMirrors.isEmpty()) return null
        fun problemOf(id: String): SyncLineProblem? =
            if (channels.firstOrNull { it.providerId == id }?.connected == false) SyncLineProblem.SIGNED_OUT else null
        val parties = buildList {
            if (sourceId != null) add(SyncLineParty(sourceId, SyncLineRole.SOURCE, null, problemOf(sourceId), pageUrls[sourceId]))
            pushMirrors.forEach { (id, at) -> add(SyncLineParty(id, SyncLineRole.MIRROR, at, problemOf(id), pageUrls[id])) }
        }
        val partyIds = parties.map { it.id }.toSet()
        val usable = channels.filter { it.available && it.pushTarget && it.connected && it.providerId !in partyIds }
        return SyncLineModel(
            sourceId = sourceId,
            parties = parties,
            twoWay = nway && !mirrorOnly && !mirrorForced,
            paused = localOnly,
            lastSyncedAt = parties.mapNotNull { it.syncedAt }.maxOrNull(),
            addable = usable.filter { !it.enabled }.map { it.providerId },
            pending = usable.filter { it.enabled }.map { it.providerId },
        )
    }

    /** The line under the row. A problem comes first and says what to do. */
    fun summary(model: SyncLineModel?, nameOf: (String) -> String, now: Long = currentTimeMillis()): String {
        if (model == null) return ""
        val mirrors = model.mirrors.map { nameOf(it.id) }
        model.parties.firstOrNull { it.problem != null }?.let { return "Sign in to ${nameOf(it.id)} to keep it updated." }
        if (model.paused) {
            val others = model.parties.filter { it.id != model.sourceId }.map { nameOf(it.id) }
            return "Kept local only. Changes aren’t sent to ${andList(others, "or").ifEmpty { "any service" }}."
        }
        val whenText = model.lastSyncedAt?.let { " · ${TimeAgo.ago(it, now)}" } ?: ""
        if (model.twoWay) return "Kept the same on ${andList(model.parties.map { nameOf(it.id) })}$whenText"
        if (model.sourceId != null) {
            return if (mirrors.isNotEmpty()) "From ${nameOf(model.sourceId)} to ${andList(mirrors)}$whenText"
            else "From ${nameOf(model.sourceId)}"
        }
        return "Sent to ${andList(mirrors)}$whenText"
    }

    /** A party's icon's description (desktop's tooltip). */
    fun partyDescription(party: SyncLineParty, nameOf: (String) -> String, now: Long = currentTimeMillis()): String {
        val name = nameOf(party.id)
        return when {
            party.role == SyncLineRole.SOURCE -> "$name: where this playlist comes from"
            party.problem == SyncLineProblem.SIGNED_OUT -> "Sign in to $name to keep it updated"
            party.syncedAt != null -> "$name · synced ${TimeAgo.ago(party.syncedAt, now)}"
            else -> name
        }
    }

    /**
     * A party's menu. The source offers only its settings: detaching the source
     * is a delete-the-playlist question, never asked from here. "Open in X"
     * (the copy's page on its service) is mobile's, kept from the badges this
     * line replaced; desktop's line has no such item.
     */
    fun partyMenu(party: SyncLineParty, nameOf: (String) -> String): SyncLineMenu {
        val name = nameOf(party.id)
        val signedOut = party.problem == SyncLineProblem.SIGNED_OUT
        val open = party.pageUrl?.let { SyncLineMenuItem("Open in $name", SyncLineAction.OPEN_PAGE, party.id, url = it) }
        return if (party.role == SyncLineRole.SOURCE) {
            SyncLineMenu(
                heading = "$name · the source",
                items = listOfNotNull(
                    open,
                    SyncLineMenuItem(if (signedOut) "Sign in to $name" else "$name sync settings", SyncLineAction.OPEN_PLUGIN, party.id),
                ),
            )
        } else {
            SyncLineMenu(
                heading = name,
                items = buildList {
                    open?.let { add(it) }
                    if (signedOut) add(SyncLineMenuItem("Sign in to $name", SyncLineAction.OPEN_PLUGIN, party.id))
                    add(SyncLineMenuItem("Stop syncing to $name…", SyncLineAction.STOP, party.id))
                },
            )
        }
    }

    /** The row's menu: stop each mirror, the pending ones, the addable ones, then Keep local only. */
    fun rowMenu(model: SyncLineModel, nameOf: (String) -> String): SyncLineMenu {
        val items = buildList {
            model.mirrors.forEach { add(SyncLineMenuItem("Stop syncing to ${nameOf(it.id)}…", SyncLineAction.STOP, it.id)) }
            model.pending.forEach { add(SyncLineMenuItem("${nameOf(it)}: on the next sync", SyncLineAction.NONE, it, enabled = false)) }
            model.addable.forEach { add(SyncLineMenuItem("Sync to ${nameOf(it)}", SyncLineAction.START, it)) }
        }
        val local = SyncLineMenuItem(
            if (model.paused) "Resume syncing" else "Keep local only",
            SyncLineAction.TOGGLE_LOCAL_ONLY,
            separatorBefore = items.isNotEmpty(),
        )
        return SyncLineMenu(ROW_HEADING, items + local)
    }

    /** What the person is told after Keep local only / Resume syncing (desktop's toast). */
    fun localOnlyMessage(localOnly: Boolean): String =
        if (localOnly) "Playlist set to local only" else "Playlist will sync to services"

    /** What the person is told after Sync to X (desktop's toast). */
    fun startMessage(name: String): String = "Will sync this playlist to $name on next sync"

    /** What the person is told after stopping a channel with no copy yet. */
    fun stoppedMessage(name: String): String = "Stopped syncing this playlist to $name"

    /** "A", "A and B", "A, B and C" (desktop's `andList`). */
    internal fun andList(names: List<String>, conjunction: String = "and"): String = when (names.size) {
        0 -> ""
        1 -> names[0]
        else -> names.dropLast(1).joinToString(", ") + " $conjunction " + names.last()
    }
}
