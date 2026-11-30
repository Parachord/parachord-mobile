package com.parachord.shared.plugin

import com.parachord.shared.playlist.PlaylistSourceGoneException

/**
 * The resolver-loader's `lookupPlaylist` through the unique-key poll, the same
 * on both runtimes (Android `PluginManager.lookupPlaylist`, iOS
 * `IosResolverRuntime.lookupPlaylist`), so the script and the reading of its
 * answer live once.
 *
 * The script writes `window.__resolveResults['<key>']`: the JSON result, `null`,
 * or for a throw `error:<message>`, and when the plug-in set a `reason` on its
 * error (desktop's convention, `not-found`, `plan-ineligible`)
 * `error:reason:<reason>:<message>`, so the reason reaches Kotlin (#872).
 *
 * [escapedUrl] is already escaped for a single-quoted JS string.
 */
fun pluginPlaylistLookupScript(key: String, escapedUrl: String): String =
    """
    (function() {
        window.__resolveResults = window.__resolveResults || {};
        window.__resolveResults['$key'] = 'pending';
        (async () => {
            try {
                var result = await window.__resolverLoader.lookupPlaylist('$escapedUrl');
                window.__resolveResults['$key'] = result ? JSON.stringify(result) : 'null';
            } catch (e) {
                var msg = (e && e.message) ? e.message : String(e);
                window.__resolveResults['$key'] = (e && e.reason)
                    ? 'error:reason:' + e.reason + ':' + msg
                    : 'error:' + msg;
            }
        })();
    })();
    """.trimIndent()

/** The reason a plug-in gives when the playlist is gone for good. */
const val PLAYLIST_NOT_FOUND_REASON = "not-found"

/**
 * Read the poll's [raw] answer: the `{playlist, resolverId}` JSON, or null for
 * no answer, `null`, `pending` or a failed lookup. A lookup the plug-in failed
 * with reason `not-found` throws [PlaylistSourceGoneException] (its name is
 * filled in by the importer), so a kept-updated playlist can become a snapshot.
 */
fun pluginPlaylistLookupAnswer(raw: String?): String? {
    if (raw == null || raw == "null" || raw == "pending") return null
    if (raw.startsWith("error:")) {
        val rest = raw.removePrefix("error:")
        if (rest.startsWith("reason:") && rest.removePrefix("reason:").substringBefore(':') == PLAYLIST_NOT_FOUND_REASON) {
            throw PlaylistSourceGoneException(null)
        }
        return null
    }
    return raw
}

/**
 * Runs a plug-in playlist [lookup] of [url], and when it says the playlist is
 * gone without naming the service, names it ([nameFor]: the plug-in whose
 * `urlPatterns` claim the link), so every caller, a play link's message
 * included, can say "That playlist is no longer on Subsonic." (#872).
 */
suspend fun lookupPlaylistNamingGone(
    url: String,
    nameFor: suspend (String) -> String?,
    lookup: suspend (String) -> String?,
): String? = try {
    lookup(url)
} catch (e: PlaylistSourceGoneException) {
    if (e.serviceName != null) throw e
    val name = try {
        nameFor(url)
    } catch (c: kotlinx.coroutines.CancellationException) {
        throw c
    } catch (_: Exception) {
        null
    }
    throw PlaylistSourceGoneException(name)
}
