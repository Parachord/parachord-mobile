package com.parachord.shared.playlist

import com.parachord.shared.format.countOf
import com.parachord.shared.platform.Log
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * A server's playlists in its plug-in sheet (#872, desktop's `PluginPlaylists`
 * in `plugin-extras.js`). A plug-in that declares `capabilities.playlists`
 * answers `getPlaylists(config)` with `[{ id, title, trackCount, url }]`; each
 * row's Import runs the app's ordinary link import on [PluginPlaylist.url]
 * (the plug-in's own `lookupPlaylist` claims it through its `urlPatterns`), so
 * the person is asked whether it's kept updated, as for any link. A row reads
 * Imported once a playlist carries its link ([PlaylistUrlImporter.isImported]).
 */
@Serializable
data class PluginPlaylist(
    val id: String,
    val title: String,
    val trackCount: Int? = null,
    val url: String,
)

/** One row of the section: the playlist, its "12 tracks" hint, and whether it's imported. */
data class PluginPlaylistRow(val playlist: PluginPlaylist, val hint: String?, val imported: Boolean)

/** The section's state: reading, the read failed (Try again), or the rows (possibly none). */
sealed interface PluginPlaylistsState {
    data object Loading : PluginPlaylistsState
    data object Failed : PluginPlaylistsState
    data class Ready(val items: List<PluginPlaylistRow>) : PluginPlaylistsState
}

private val playlistsJson = Json { ignoreUnknownKeys = true; isLenient = true }

/**
 * The plug-in's `getPlaylists` answer as playlists, dropping entries with no
 * title or no link. Anything but a JSON array (the host's `"null"` for a falsy
 * answer, an object, unreadable text) throws: a failed read is never an empty
 * list. An empty array is a server with no playlists.
 */
fun parsePluginPlaylists(json: String): List<PluginPlaylist> {
    val root = try {
        playlistsJson.parseToJsonElement(json)
    } catch (e: Exception) {
        throw IllegalStateException("Playlists answer isn't JSON")
    }
    val array = root as? JsonArray ?: throw IllegalStateException("Playlists answer isn't a list")
    return array.mapNotNull { el ->
        val o = el as? JsonObject ?: return@mapNotNull null
        fun str(key: String) = runCatching { o[key]?.jsonPrimitive?.contentOrNull }.getOrNull()
        val title = str("title")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val url = str("url")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        PluginPlaylist(
            id = str("id")?.takeIf { it.isNotBlank() } ?: url,
            title = title,
            trackCount = runCatching { o["trackCount"]?.jsonPrimitive?.intOrNull }.getOrNull(),
            url = url,
        )
    }
}

/**
 * Read [pluginId]'s playlists ([getPlaylists]: `PluginManager.getPlaylists`)
 * and mark each one already imported ([isImported]:
 * `PlaylistUrlImporter.isImported`). A read that throws or answers anything but
 * a list is [PluginPlaylistsState.Failed].
 */
suspend fun loadPluginPlaylists(
    pluginId: String,
    getPlaylists: suspend (String) -> String,
    isImported: suspend (String) -> Boolean,
): PluginPlaylistsState {
    val playlists = try {
        parsePluginPlaylists(getPlaylists(pluginId))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // The kind of failure only: a plug-in's error text can quote its server's URL or answer.
        Log.w("PluginPlaylists", "$pluginId: couldn’t list playlists (${e::class.simpleName})")
        return PluginPlaylistsState.Failed
    }
    return PluginPlaylistsState.Ready(
        playlists.map { p ->
            PluginPlaylistRow(
                playlist = p,
                hint = p.trackCount?.let { countOf(it, "track") },
                imported = try { isImported(p.url) } catch (e: CancellationException) { throw e } catch (e: Exception) { false },
            )
        },
    )
}

/**
 * After an import: [state]'s rows with each one's Imported mark read again
 * ([isImported]), without asking the server. Anything but [PluginPlaylistsState.Ready]
 * is returned as it is, so a shown list is never replaced by a failure.
 */
suspend fun withImportedMarks(
    state: PluginPlaylistsState,
    isImported: suspend (String) -> Boolean,
): PluginPlaylistsState {
    if (state !is PluginPlaylistsState.Ready) return state
    return PluginPlaylistsState.Ready(
        state.items.map { row ->
            val imported = try { isImported(row.playlist.url) } catch (e: CancellationException) { throw e } catch (e: Exception) { row.imported }
            if (imported == row.imported) row else row.copy(imported = imported)
        },
    )
}

/** The section's words (desktop's `PluginPlaylists`). */
object PluginPlaylistsCopy {
    const val SECTION = "Playlists"
    const val TRY_AGAIN = "Try again"
    const val IMPORT = "Import"
    const val IMPORTED = "Imported"
    fun hint(name: String) = "Import a playlist from $name. You choose whether it’s kept updated."
    fun failedTitle(name: String) = "Couldn’t read the playlists on $name"
    fun failedHint(name: String) = "Check that $name is reachable, then try again."
    fun empty(name: String) = "No playlists on $name yet."
    fun importLabel(title: String) = "Import $title"
    fun importedLabel(title: String) = "$title is imported"
}

/**
 * Whether a plug-in's sheet shows its Playlists section: it declares
 * `capabilities.playlists`, it's on, and it's set up.
 */
fun showsPluginPlaylists(declaresPlaylists: Boolean, enabled: Boolean, configured: Boolean): Boolean =
    declaresPlaylists && enabled && configured
