package com.parachord.shared.plugin

import com.parachord.shared.home.PlaybackLimit
import com.parachord.shared.platform.Log
import com.parachord.shared.settings.SettingsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/**
 * The status-capable plugins' replies (`capabilities.status`, desktop's
 * `pluginStatuses`), for both apps. Each plugin is read through the loader's
 * `getStatus` ([PluginManager.getStatus]); a throw, a timeout or the loader's
 * failed marker is a failed read ([PluginStatusEntry.READ_FAILED]), never a
 * block. Read at app start (once the plugins load), when Settings or a
 * plugin's sheet opens, and after Sign in / Sign out.
 *
 * [notPlaying] is the one "not playing" list (shared [notPlayingIds]): the
 * plan-blocked plugins (a signed-out one included, desktop #1624: its status
 * says `signedIn: false`, or a play it refused did, [markSignedOut]), the ones whose "Play from" is off, and the ones this
 * host can't play from at all ([hostUnplayable], shared [hostCannotPlay]).
 * Source selection, badges, the priority numbers and Home read it.
 *
 * After each successful read, a plan change runs [limitTransition] against the
 * resolver's remembered state ([getLimitState] / [setLimitState], desktop's
 * `playback_limit_blocked:<id>`): an upgrade asks the resolver again
 * ([clearResolver] with `sourcesToo = false`: its misses go), and entering a
 * purchases-only plan drops every saved source of it (`sourcesToo = true`).
 * A failed read changes nothing.
 *
 * The refused codec families ([clearDrmPlanBlocks], the shared
 * `DrmFamilyTable` latched on `CUSTOMER_NOT_ELIGIBLE`) are an account fact,
 * as desktop's `clearPlanBlocks`: they're cleared on Sign out (before the
 * plugin's `signOut`, as desktop does), after a successful Sign in, and after
 * a fresh read whose sign-in or plan differs from the last one (the previous
 * reading, else the remembered plan state). Never on a failed read.
 */
class PluginStatusStore(
    /** The ids of the loaded plugins with `capabilities.status`. */
    private val statusPluginIds: suspend () -> List<String>,
    /** One plugin's reply JSON ([PluginManager.getStatus]); null = no status. May throw. */
    private val readStatus: suspend (id: String) -> String?,
    /** A plugin's `signIn` / `signOut` ([PluginManager.callSessionMethod]). May throw. */
    private val callSession: suspend (id: String, method: String, timeoutMs: Long) -> String?,
    private val getPlaybackOff: suspend () -> Set<String>,
    playbackOffFlow: Flow<Set<String>>,
    scope: CoroutineScope,
    /** The resolver's last remembered plan state ([limitStorageKey]); null = never seen. */
    private val getLimitState: suspend (id: String) -> String? = { null },
    private val setLimitState: suspend (id: String, state: String) -> Unit = { _, _ -> },
    /**
     * Clear a resolver's saved sources so it's asked again: its misses, and
     * with `sourcesToo` its found sources as well. The platform's resolver cache.
     */
    private val clearResolver: suspend (id: String, sourcesToo: Boolean) -> Unit = { _, _ -> },
    /**
     * The loaded plugins this host can't play from ([hostUnplayableIds]): on
     * iOS, Amazon Music (Widevine only). Empty on Android.
     */
    val hostUnplayable: StateFlow<List<String>> = MutableStateFlow(emptyList()),
    /**
     * Forget the codec families a licence refused for [id]'s account, so the
     * next play asks for them again (Android `PluginDrmSessions.clearPlanBlocks`;
     * a no-op where there's no plugin DRM engine, iOS).
     */
    private val clearDrmPlanBlocks: (id: String) -> Unit = {},
    /** A plug-in's name, for the signed-out sentence ([signedOutPlaybackLimit]); null = its id. */
    private val nameOf: (id: String) -> String? = { null },
) {
    private val _statuses = MutableStateFlow<Map<String, PluginStatusEntry>>(emptyMap())
    /** Plugin id to its last reply. A plugin not read yet has no entry ("Checking…"). */
    val statuses: StateFlow<Map<String, PluginStatusEntry>> = _statuses.asStateFlow()

    private val _signedOut = MutableStateFlow<Set<String>>(emptySet())
    /**
     * The plug-ins whose play was refused as signed out while their status
     * still read signed in (desktop's `pluginsSignedOut`, #1624): out of
     * playback until they sign in ([markSignedOut], cleared by [signIn]). Not
     * saved: a restart reads the status afresh.
     */
    val refusedSignedOut: StateFlow<Set<String>> = _signedOut.asStateFlow()

    private fun named(id: String): String = nameOf(id) ?: id

    /**
     * The plugins' limits ([pluginStatusLimits]: no-verdict replies dropped), a
     * signed-out plug-in's included ([signedOutPlaybackLimit]): one whose
     * status says `signedIn: false`, or whose play was refused as signed out.
     */
    val limits: StateFlow<Map<String, PlaybackLimit>> = combine(_statuses, _signedOut) { st, out ->
        pluginStatusLimits(st, ::named, out)
    }
        .distinctUntilChanged()
        .stateIn(scope, SharingStarted.Eagerly, emptyMap())

    /** [limits] as they stand now, not a flow's last value. */
    fun limitsNow(): Map<String, PlaybackLimit> = pluginStatusLimits(_statuses.value, ::named, _signedOut.value)

    /** The plug-ins out of playback because they're signed out, now ([signedOutIds]). */
    fun signedOutNow(): List<String> = signedOutIds(limitsNow())

    /**
     * A play [id] refused ended signed out (the sign-in prompt's report): it
     * leaves playback until it signs in, so its saved sources are never picked
     * only to be refused again.
     */
    fun markSignedOut(id: String) {
        if (id !in _signedOut.value) Log.d(TAG, "$id refused a play as signed out; out of playback until it signs in")
        _signedOut.update { it + id }
    }

    /**
     * Waits up to [timeoutMs] for [id] to be back in playback (not in
     * [notPlayingNow]) after a sign-in, as desktop's `backInPlayback`.
     */
    suspend fun awaitBackInPlayback(id: String, timeoutMs: Long = BACK_IN_PLAYBACK_MS): Boolean {
        var waited = 0L
        while (true) {
            if (id !in notPlayingNow()) return true
            if (waited >= timeoutMs) return false
            kotlinx.coroutines.delay(100)
            waited += 100
        }
    }

    /**
     * The plug-ins that are on but don't play: [notPlayingIds] of the plan
     * blocks and `playback_off_resolvers`, plus [hostUnplayable].
     */
    val notPlaying: StateFlow<List<String>> = combine(limits, playbackOffFlow, hostUnplayable) { l, off, host ->
        notPlayingIds(planBlockedIds(l), off + host)
    }
        .distinctUntilChanged()
        .stateIn(scope, SharingStarted.Eagerly, emptyList())

    /** [notPlaying] as it stands now, reading the switch from storage (not a flow's last value). */
    suspend fun notPlayingNow(): List<String> =
        notPlayingIds(planBlockedIds(limitsNow()), getPlaybackOff() + hostUnplayable.value)

    private val inFlightMutex = Mutex()
    private val inFlight = mutableSetOf<String>()
    /** Each plugin's last successful reading this run, across failed reads ([refresh]'s compare). */
    private val lastGood = mutableMapOf<String, PluginStatusEntry>()

    /** Reads every status-capable plugin, at once. */
    suspend fun refreshAll() {
        val ids = try { statusPluginIds() } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w(TAG, "Couldn't list the status plugins: ${e.message}")
            return
        }
        coroutineScope { ids.map { async { refresh(it) } }.awaitAll() }
    }

    /** Reads one plugin's status; a read already running for it is not doubled. */
    suspend fun refresh(id: String) {
        val start = inFlightMutex.withLock { inFlight.add(id) }
        if (!start) return
        try {
            val entry = try {
                parsePluginStatus(readStatus(id))
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                // The message only: a plugin error can carry its config.
                Log.w(TAG, "Status read failed for $id: ${e.message?.take(120)}")
                PluginStatusEntry.READ_FAILED
            }
            val previous = inFlightMutex.withLock { lastGood[id] }
            _statuses.update { if (entry == null) it - id else it + (id to entry) }
            if (entry != null && !entry.readFailed) {
                inFlightMutex.withLock { lastGood[id] = entry }
                val storedBefore = entry.playbackLimit?.let {
                    try { getLimitState(id) } catch (e: Exception) { if (e is CancellationException) throw e; null }
                }
                if (accountChanged(previous, entry, storedBefore)) clearDrmBlocks(id, "the account or plan changed")
                applyLimitTransition(id, entry.playbackLimit)
            }
        } finally {
            inFlightMutex.withLock { inFlight.remove(id) }
        }
    }

    /** [limitTransition] for one fresh reading, and its effects. Never throws. */
    private suspend fun applyLimitTransition(id: String, limit: PlaybackLimit?) {
        if (limit == null) return
        try {
            val t = limitTransition(getLimitState(id), limit)
            if (t.purge) {
                Log.d(TAG, "$id plays only owned tracks (${limit.planKey}); dropping its saved sources and searching again")
                clearResolver(id, true)
            } else if (t.reresolve) {
                Log.d(TAG, "$id can play now (${limit.planKey}); searching it again")
                clearResolver(id, false)
            }
            t.store?.let { setLimitState(id, it) }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w(TAG, "Plan change for $id not applied: ${e.message?.take(120)}")
        }
    }

    private fun clearDrmBlocks(id: String, why: String) {
        try {
            clearDrmPlanBlocks(id)
            Log.d(TAG, "$id: refused codec families cleared ($why)")
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w(TAG, "Couldn't clear $id's refused codec families: ${e.message?.take(120)}")
        }
    }

    /** What a Sign in / Sign out did, with the words to show. */
    data class SessionResult(val success: Boolean, val message: String)

    /**
     * The plugin's `signIn()`. It waits for the person (up to [SIGN_IN_TIMEOUT_MS]),
     * then the status is read again.
     */
    suspend fun signIn(id: String, name: String): SessionResult {
        val reply = runSession(id, "signIn", SIGN_IN_TIMEOUT_MS)
        refresh(id)
        val signedIn = _statuses.value[id]?.signedIn == true
        if (signedIn || reply.success) clearDrmBlocks(id, "signed in")
        // Back in playback (desktop's onSignedIn).
        if (signedIn) _signedOut.update { it - id }
        return when {
            signedIn -> SessionResult(true, "Signed in to $name")
            reply.error != null -> SessionResult(false, reply.error)
            else -> SessionResult(false, "Could not sign in to $name")
        }
    }

    /** The plugin's `signOut()`, then the status is read again. Desktop's wording. */
    suspend fun signOut(id: String, name: String): SessionResult {
        // Before the session goes, as desktop does: the next account's plan
        // may cover the families this one was refused.
        clearDrmBlocks(id, "signing out")
        val reply = runSession(id, "signOut", SIGN_OUT_TIMEOUT_MS)
        refresh(id)
        return if (reply.success) SessionResult(true, "Signed out of $name")
        else SessionResult(false, reply.error ?: "Could not sign out of $name")
    }

    private data class SessionReply(val success: Boolean, val error: String?)

    private suspend fun runSession(id: String, method: String, timeoutMs: Long): SessionReply {
        val raw = try {
            callSession(id, method, timeoutMs)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w(TAG, "$method failed for $id: ${e.message?.take(120)}")
            return SessionReply(false, null)
        }
        val obj = raw?.let { runCatching { json.parseToJsonElement(it) as? JsonObject }.getOrNull() }
        val success = (obj?.get("success") as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull == true
        val error = (obj?.get("error") as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.takeIf { it.isNotBlank() }
        return SessionReply(success, error)
    }

    companion object {
        private const val TAG = "PluginStatusStore"
        private val json = Json { ignoreUnknownKeys = true }
        /** Sign in waits for the person (desktop's sign-in window has no limit; the bridge's own is 10 min). */
        const val SIGN_IN_TIMEOUT_MS = 10L * 60 * 1000
        const val SIGN_OUT_TIMEOUT_MS = 30_000L
        /** How long a play waits for a plug-in to be back in playback after a sign-in (desktop's 3 s). */
        const val BACK_IN_PLAYBACK_MS = 3_000L

        /**
         * Whether a fresh reading [now] says the account or its plan changed
         * since [previous] (the last successful reading this run), or, with
         * none, since the remembered plan state [storedBefore]. A first
         * reading with nothing to compare against changes nothing.
         */
        fun accountChanged(previous: PluginStatusEntry?, now: PluginStatusEntry, storedBefore: String?): Boolean {
            if (previous != null) {
                if (previous.signedIn != null && now.signedIn != null && previous.signedIn != now.signedIn) return true
                val a = previous.playbackLimit
                val b = now.playbackLimit
                if (a != null && b != null && (a.planKey != b.planKey || a.blocked != b.blocked || a.ownedOnly != b.ownedOnly)) return true
                return false
            }
            val limit = now.playbackLimit ?: return false
            if (storedBefore == null) return false
            return limitTransition(storedBefore, limit).store != storedBefore
        }

        /** The store over [pluginManager] and [settingsStore], as both apps wire it. */
        fun create(
            pluginManager: PluginManager,
            settingsStore: SettingsStore,
            scope: CoroutineScope,
            clearResolver: suspend (id: String, sourcesToo: Boolean) -> Unit = { _, _ -> },
            /** The plugin-supplied playback paths this host runs ([HostPlayback]). */
            hostPlaybackPaths: Set<String> = HostPlayback.ANDROID,
            /** Forget a plugin's refused codec families ([PluginStatusStore]'s `clearDrmPlanBlocks`). */
            clearDrmPlanBlocks: (id: String) -> Unit = {},
        ): PluginStatusStore =
            PluginStatusStore(
                statusPluginIds = { pluginManager.ensureInitialized(); pluginManager.statusPlugins().map { it.id } },
                readStatus = { pluginManager.getStatus(it) },
                callSession = { id, method, timeout -> pluginManager.callSessionMethod(id, method, timeout) },
                getPlaybackOff = { settingsStore.getPlaybackOffResolvers() },
                playbackOffFlow = settingsStore.getPlaybackOffResolversFlow(),
                scope = scope,
                getLimitState = { settingsStore.getPlaybackLimitState(it) },
                setLimitState = { id, state -> settingsStore.setPlaybackLimitState(id, state) },
                clearResolver = clearResolver,
                hostUnplayable = pluginManager.plugins
                    .map { hostUnplayableIds(it, hostPlaybackPaths) }
                    .distinctUntilChanged()
                    .stateIn(scope, SharingStarted.Eagerly, hostUnplayableIds(pluginManager.plugins.value, hostPlaybackPaths)),
                clearDrmPlanBlocks = clearDrmPlanBlocks,
                nameOf = { id -> pluginManager.plugins.value.firstOrNull { it.id == id }?.name },
            )
    }
}
