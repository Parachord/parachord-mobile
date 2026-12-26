package com.parachord.shared.plugin

import com.parachord.shared.home.PlaybackLimit

/**
 * The switches in a plug-in's settings sheet (#707), a port of desktop's
 * `src/renderer/lib/plugin-switch.js` (parachord#1505). A music plug-in has
 * **Enable X** (`active_resolvers`) and, while it's on, up to three nested
 * switches: **Play from X** (`playback_off_resolvers`), **Use metadata from
 * X** (`metadata_off_resolvers`) and **Use recommendations from X**
 * (`recommendations_off_resolvers`, any plug-in with
 * `capabilities.recommendations`). Each list holds an id only while its switch
 * is off. Pure.
 *
 * **Signed out (#782, desktop parachord#1615).** A plug-in that needs a
 * sign-in never shows as enabled until it's signed in. [signedIn] is what the
 * app knows ([signedInMap]: the host's own sign-ins with each status plug-in's
 * reply over them). Only `false` locks: Enable and the three nested switches
 * then read off and locked, "Sign in to X first" ([signInFirstHint]). No
 * verdict (`null`) is the stored state as before. Display only: the plug-in
 * stays in `active_resolvers` and no saved list changes, so signing in shows
 * everything as it was. A plan limit still wins for Play from.
 */
data class PluginSwitchState(
    /** The row is drawn. */
    val shown: Boolean,
    val checked: Boolean,
    /** Can't be changed (a plan limit, or the plug-in is signed out). */
    val disabled: Boolean,
    val hint: String,
)

private fun PluginManager.PluginInfo.cap(name: String) = capabilities[name] == true
private val PluginManager.PluginInfo.isMetaService get() = type == "meta-service"

/** The hint on a signed-out plug-in's switches (desktop's `Sign in to ${plugin.name} first`). */
fun signInFirstHint(name: String): String = "Sign in to $name first"

/** Port of `signedOutState`: off and locked, saying to sign in. */
private fun signedOutState(plugin: PluginManager.PluginInfo, shown: Boolean) =
    PluginSwitchState(shown, checked = false, disabled = true, hint = signInFirstHint(plugin.name))

/** "Enable X", the sheet's top switch. */
fun enableSwitchLabel(name: String): String = "Enable $name"
fun playbackSwitchLabel(name: String): String = "Play from $name"
fun metadataSwitchLabel(name: String): String = "Use metadata from $name"
fun recommendationsSwitchLabel(name: String): String = "Use recommendations from $name"

/**
 * Port of `hintFor`: the line under "Enable X". A music plug-in says what
 * Enable means (search); a meta-service says what it brings, from its
 * capabilities.
 */
fun enableSwitchHint(plugin: PluginManager.PluginInfo): String {
    if (!plugin.isMetaService) return "Include it in search"
    if (plugin.cap("concerts")) return "Upcoming concerts and ticket links"
    if (plugin.cap("chat") && plugin.cap("generate")) return "AI playlists and Shuffleupagus chat"
    if (plugin.cap("generate")) return "AI playlists"
    if (plugin.cap("chat")) return "Shuffleupagus chat"
    if (plugin.cap("recommendations")) {
        val parts = mutableListOf("Recommendations")
        if (plugin.cap("similarUsers")) parts += "similar listeners"
        parts += "your listening history"
        return parts.dropLast(1).joinToString(", ") + " and " + parts.last()
    }
    if (plugin.cap("scrobbling")) return "Scrobbling, a log of what you play"
    if (plugin.cap("biography") && plugin.cap("artistImages")) return "Artist biographies and photos"
    if (plugin.cap("biography")) return "Artist biographies"
    if (plugin.cap("artistImages")) return "Artist photos"
    if (plugin.cap("metadata")) return "Artist info"
    return ""
}

/**
 * Port of `pluginSwitchState`'s music plug-in branch: "Enable X". [active] is
 * whether it's in the active list. Signed out ([signedIn] false) it reads off
 * and locked, "Sign in to X first", even while it's active. A meta-service's
 * own on/off stays with each app.
 */
fun enableSwitchState(plugin: PluginManager.PluginInfo, active: Boolean, signedIn: Boolean? = null): PluginSwitchState {
    if (signedIn == false) return signedOutState(plugin, shown = true)
    return PluginSwitchState(shown = true, checked = active, disabled = false, hint = enableSwitchHint(plugin))
}

/**
 * Port of `playbackSwitchState`: "Play from X", for a music plug-in that's on.
 * Off, it stays on for search, covers and links and leaves the priority
 * order. A plan limit ([limit] blocked) switches it off and locks it, saying why.
 * [signedIn] false (and no plan limit) reads off and locked, "Sign in to X first".
 */
fun playbackSwitchState(
    plugin: PluginManager.PluginInfo,
    active: Boolean,
    playbackOff: Boolean,
    limit: PlaybackLimit? = null,
    hostCannotPlay: Boolean = false,
    signedIn: Boolean? = null,
): PluginSwitchState {
    val shown = !plugin.isMetaService && plugin.cap("resolve") && active
    if (limit != null && limit.blocked) {
        return PluginSwitchState(shown, checked = false, disabled = true, hint = limit.message ?: limit.label ?: "Your plan can’t play from it")
    }
    // Mobile addition: this host can't run the plugin's only way to play
    // (shared hostCannotPlay), so the switch is off and locked.
    if (hostCannotPlay) {
        return PluginSwitchState(shown, checked = false, disabled = true, hint = HOST_CANNOT_PLAY_MESSAGE)
    }
    if (signedIn == false) return signedOutState(plugin, shown)
    return if (playbackOff) {
        PluginSwitchState(shown, checked = false, disabled = false, hint = "Off: found in search, played from other plug-ins")
    } else {
        PluginSwitchState(shown, checked = true, disabled = false, hint = "Plays tracks, in your priority order")
    }
}

/** Port of `metadataSwitchState`: "Use metadata from X", for a music plug-in that's on. */
fun metadataSwitchState(
    plugin: PluginManager.PluginInfo,
    active: Boolean,
    metadataOff: Boolean,
    signedIn: Boolean? = null,
): PluginSwitchState {
    val shown = !plugin.isMetaService && plugin.cap("resolve") && active
    if (signedIn == false) return signedOutState(plugin, shown)
    return if (metadataOff) {
        PluginSwitchState(shown, checked = false, disabled = false, hint = "Covers and artist photos come from other plug-ins")
    } else {
        PluginSwitchState(shown, checked = true, disabled = false, hint = "Album covers and artist photos")
    }
}

/**
 * Port of `recommendationsSwitchState`: "Use recommendations from X", for a
 * plug-in that's on and offers recommendations, music or not.
 */
fun recommendationsSwitchState(
    plugin: PluginManager.PluginInfo,
    active: Boolean,
    recommendationsOff: Boolean,
    signedIn: Boolean? = null,
): PluginSwitchState {
    val shown = plugin.cap("recommendations") && active
    if (signedIn == false) return signedOutState(plugin, shown)
    return if (recommendationsOff) {
        PluginSwitchState(shown, checked = false, disabled = false, hint = "Its picks are left out of Recommendations and Home")
    } else {
        PluginSwitchState(shown, checked = true, disabled = false, hint = "Its picks in Recommendations and on Home")
    }
}

/** The library switch's label (#872): desktop's, the same on every plug-in. */
const val librarySwitchLabel = "Show my library in the Collection"

/**
 * Port of `librarySwitchState`: "Show my library in the Collection", for a
 * plug-in that's on and offers a library (`capabilities.library`, #872).
 */
fun librarySwitchState(
    plugin: PluginManager.PluginInfo,
    active: Boolean,
    libraryOff: Boolean,
    signedIn: Boolean? = null,
): PluginSwitchState {
    val shown = plugin.cap("library") && active
    if (signedIn == false) return signedOutState(plugin, shown)
    return if (libraryOff) {
        PluginSwitchState(shown, checked = false, disabled = false, hint = "Your library is left out of the Collection")
    } else {
        PluginSwitchState(shown, checked = true, disabled = false, hint = "Its songs, albums and artists, shown but not saved")
    }
}

/** The offline download switch's label: same on every plug-in declaring `capabilities.offline`. */
const val offlineSwitchLabel = "Allow offline downloads"

/**
 * "Allow offline downloads", for a music plug-in that is on and declares
 * `capabilities.offline`. Default ON (stored in `offline_off_resolvers` only
 * while turned off). Locked off when the plug-in is signed out, plan-blocked,
 * unplayable on this host, or when "Play from X" is turned off.
 */
fun offlineSwitchState(
    plugin: PluginManager.PluginInfo,
    active: Boolean,
    offlineOff: Boolean,
    playbackOff: Boolean = false,
    limit: PlaybackLimit? = null,
    hostCannotPlay: Boolean = false,
    signedIn: Boolean? = null,
): PluginSwitchState {
    val shown = !plugin.isMetaService && plugin.cap("offline") && active
    if (limit != null && limit.blocked) {
        return PluginSwitchState(shown, checked = false, disabled = true, hint = limit.message ?: limit.label ?: "Your plan can’t play from it")
    }
    if (hostCannotPlay) {
        return PluginSwitchState(shown, checked = false, disabled = true, hint = HOST_CANNOT_PLAY_MESSAGE)
    }
    if (signedIn == false) return signedOutState(plugin, shown)
    if (playbackOff) {
        return PluginSwitchState(shown, checked = false, disabled = true, hint = "Turn on “Play from ${plugin.name}” to allow offline downloads")
    }
    return if (offlineOff) {
        PluginSwitchState(shown, checked = false, disabled = false, hint = "Off: skipped when downloading offline playlists")
    } else {
        PluginSwitchState(shown, checked = true, disabled = false, hint = "Downloads tracks for offline playlists")
    }
}
