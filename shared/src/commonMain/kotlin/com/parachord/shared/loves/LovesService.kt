package com.parachord.shared.loves

import com.parachord.shared.api.RecordingTitleLookup
import com.parachord.shared.model.Track
import com.parachord.shared.platform.Log
import com.parachord.shared.platform.currentTimeMillis
import com.parachord.shared.settings.SettingsStore
import com.parachord.shared.sync.TombstoneEntry
import com.parachord.shared.sync.TrackTombstoneService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val TAG = "Loves"

/** Retry attempts for a love that didn't reach every service it should. */
const val LOVE_RETRY_ATTEMPTS = 5

/** How often the retry queue is walked. */
const val LOVE_RETRY_INTERVAL_MS = 5L * 60L * 1000L

/** What an import can do before it starts. */
sealed class LoveImportStart {
    /** The provider can't list loves. */
    data object NotAvailable : LoveImportStart()
    /** It can't start: no account, the Collection still loading. */
    data class Blocked(val message: String) : LoveImportStart()
    /** The imported loves will also go to other services: ask first. */
    data class Confirm(val title: String, val message: String, val button: String) : LoveImportStart()
    data object Ready : LoveImportStart()
}

/**
 * Loves on both apps (#861, a port of desktop's `use-loves.js`, parachord#1559):
 * the live push when a track is hearted, its retry queue, Send ("Send N loved
 * tracks to X") and the loved-tracks import, all through [LoveProvider]s, so none
 * of it branches on a service's name.
 *
 * - **Push**: every provider whose "Push loves to X" is on and that doesn't have the
 *   love yet (its mark in `love_pushed_keys`). Signed in is enough. A push that
 *   didn't reach every such service is retried every 5 minutes, 5 times at most,
 *   only while the track is still in the Collection. Not kept across restarts: Send
 *   catches up.
 * - **Send**: the Collection's loves a service has no mark for, one a second.
 * - **Import**: the provider's pages newer than the cursor, planned against the
 *   Collection ([planLoveImport]), with the removal tombstones honoured; added and
 *   matched rows are marked for that service so nothing goes back to it; other
 *   services with push on get the imported loves only after the person confirms,
 *   through a Send restricted to them.
 * - **Removal** ([onLoveRemoved]): tombstones the name key and the MBIDs, drops the
 *   mark and the queued retry, so the next import doesn't bring it back.
 */
class LovesService(
    /** The app's own providers (Last.fm, ListenBrainz). */
    private val builtIn: List<LoveProvider>,
    private val settingsStore: SettingsStore,
    private val tombstones: TrackTombstoneService,
    /** The Collection's loves now. */
    private val lovedTracks: suspend () -> List<Track>,
    /** Adds imported rows, skipping any whose id already exists; returns the ids added. Throws when the save fails. */
    private val insertImported: suspend (List<Track>) -> List<String>,
    private val lookupRecordingTitle: suspend (String) -> RecordingTitleLookup = { RecordingTitleLookup.Transient },
    /** Shows a message: the apps' pending notices, so one from a long run still reaches a screen. */
    private val notify: (String) -> Unit = {},
    /** Is the Collection still loading? An import against an unloaded one would add every love. */
    private val collectionLoading: () -> Boolean = { false },
    private val sendGapMs: Long = 1000,
    private val pageGapMs: Long = 300,
    private val retryDelaysMs: List<Long> = listOf(2000, 4000),
    private val clock: () -> Long = { currentTimeMillis() },
    /**
     * The loaded plug-ins' own providers (#861 step 2, a server's stars), asked each
     * time: plug-ins load, update and get set up while the app runs. A plug-in with
     * the id of a built-in one (Last.fm's and ListenBrainz's `.axe`) is left out:
     * the built-in wins, as desktop's registered provider does.
     */
    private val pluginProviders: () -> List<LoveProvider> = { emptyList() },
) {
    /** Every love provider: the built-in ones, then the plug-ins'. */
    val providers: List<LoveProvider>
        get() {
            val ids = builtIn.map { it.id }.toSet()
            return builtIn + pluginProviders().filter { it.id !in ids }.distinctBy { it.id }
        }

    private val _rowsRefresh = MutableStateFlow(0)
    /** Bumped by [refreshRows]: a plug-in's setup changed, so its rows read again. */
    internal val rowsRefresh: StateFlow<Int> = _rowsRefresh.asStateFlow()

    /** Read the rows again: a plug-in was set up, signed in, or loaded. */
    fun refreshRows() { _rowsRefresh.value++ }

    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default +
            CoroutineExceptionHandler { _, e -> Log.w(TAG, "loves job crashed: ${e.message}") },
    )
    private val marksMutex = Mutex()
    private val retryMutex = Mutex()
    private val retryQueue = LinkedHashMap<String, Pair<Track, Int>>()
    private var retryJob: Job? = null

    private val _sendProgress = MutableStateFlow<Map<String, LoveProgress>>(emptyMap())
    /** Send's progress per service. */
    val sendProgress: StateFlow<Map<String, LoveProgress>> = _sendProgress.asStateFlow()

    private val _importProgress = MutableStateFlow<Map<String, LoveProgress>>(emptyMap())
    /** Import's progress per service. */
    val importProgress: StateFlow<Map<String, LoveProgress>> = _importProgress.asStateFlow()

    fun provider(id: String): LoveProvider? = providers.firstOrNull { it.id == id }

    /** Starts the retry runner. Idempotent. */
    fun start() {
        if (retryJob?.isActive == true) return
        retryJob = scope.launch {
            while (isActive) {
                delay(LOVE_RETRY_INTERVAL_MS)
                runRetries()
            }
        }
    }

    // ── Marks ────────────────────────────────────────────────────────────────

    private suspend fun markPushed(trackId: String, service: String, ref: String?) = marksMutex.withLock {
        val marks = settingsStore.getLovePushedKeys()
        val mark = LoveMark(clock(), ref?.takeIf { isLoveMbid(it) })
        settingsStore.setLovePushedKeys(marks + (trackId to ((marks[trackId] ?: emptyMap()) + (service to mark))))
    }

    private suspend fun markBatch(ids: Collection<String>, service: String) {
        if (ids.isEmpty()) return
        marksMutex.withLock {
            settingsStore.setLovePushedKeys(withLovesPushed(settingsStore.getLovePushedKeys(), ids, service, clock()))
        }
    }

    /** A push that stored a recording MBID clears that MBID's removal tombstone: a re-add must import again. */
    private suspend fun clearMbidTombstone(ref: String?) {
        if (!isLoveMbid(ref)) return
        try {
            tombstones.clearAll(listOf(TombstoneEntry(MBID_TOMBSTONE_BUCKET, ref!!)))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "couldn’t clear the recording’s tombstone: ${e.message}")
        }
    }

    // ── Push ─────────────────────────────────────────────────────────────────

    /** A heart's push, in the background. */
    fun pushLoved(track: Track) {
        scope.launch { pushLovedNow(track, justAdded = true) }
    }

    /**
     * Push [track]'s love to every service with push on that doesn't have it. A re-push
     * ([justAdded] false: the retry runner) first checks the track is still in the
     * Collection, so a love can't land after its removal.
     */
    suspend fun pushLovedNow(track: Track, justAdded: Boolean = false) {
        if (track.id.isEmpty()) return
        if (!justAdded && lovedTracks().none { it.id == track.id }) {
            retryMutex.withLock { retryQueue.remove(track.id) }
            return
        }
        val enabled = settingsStore.getLovePushEnabled()
        val pushed = settingsStore.getLovePushedKeys()[track.id].orEmpty()
        coroutineScope {
            providers.filter { enabled[it.id] == true && it.id !in pushed }.map { provider ->
                async {
                    try {
                        if (!provider.isSignedIn()) return@async
                        when (val result = provider.loveTrack(track)) {
                            is LoveResult.Loved -> {
                                markPushed(track.id, provider.id, result.ref)
                                clearMbidTombstone(result.ref)
                                Log.d(TAG, "${provider.name} ✓ ${track.artist} – ${track.title}")
                            }
                            LoveResult.NoMatch -> Log.d(TAG, "${provider.name} skip “${track.title}”: no match")
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "${provider.name} failed for “${track.title}”: ${e.message}")
                    }
                }
            }.awaitAll()
        }
        val enabledNow = settingsStore.getLovePushEnabled()
        val post = settingsStore.getLovePushedKeys()[track.id].orEmpty()
        val pending = providers.filter { enabledNow[it.id] == true && it.id !in post }
        retryMutex.withLock {
            if (pending.isEmpty()) {
                retryQueue.remove(track.id)
            } else {
                val attempts = (retryQueue[track.id]?.second ?: 0) + 1
                if (attempts > LOVE_RETRY_ATTEMPTS) {
                    retryQueue.remove(track.id)
                    Log.w(TAG, "giving up on “${track.artist} – ${track.title}” after $LOVE_RETRY_ATTEMPTS attempts")
                } else {
                    retryQueue[track.id] = track to attempts
                }
            }
        }
    }

    /** One pass of the retry queue. */
    suspend fun runRetries() {
        val entries = retryMutex.withLock { retryQueue.values.map { it.first } }
        for (track in entries) {
            try {
                pushLovedNow(track)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "retry threw for “${track.title}”: ${e.message}")
            }
            delay(500)
        }
    }

    /** Ids waiting for a retry (tests). */
    suspend fun queuedRetries(): Set<String> = retryMutex.withLock { retryQueue.keys.toSet() }

    // ── Removal ──────────────────────────────────────────────────────────────

    /**
     * A love the person removed: tombstone its name key and recording MBIDs (the
     * row's, and the one its push stored), drop its mark and its queued retry.
     */
    suspend fun onLoveRemoved(track: Track) {
        retryMutex.withLock { retryQueue.remove(track.id) }
        val entry = marksMutex.withLock {
            val marks = settingsStore.getLovePushedKeys()
            val entry = marks[track.id]
            if (entry != null) settingsStore.setLovePushedKeys(marks - track.id)
            entry
        }
        try {
            tombstones.addAll(loveRemovalTombstones(track, entry))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "couldn’t record the removal: ${e.message}")
        }
    }

    /** A love the person added: a removal's love tombstones no longer apply. */
    suspend fun onLoveAdded(track: Track) {
        val entry = settingsStore.getLovePushedKeys()[track.id]
        try {
            tombstones.clearAll(loveRemovalTombstones(track, entry))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "couldn’t clear the removal: ${e.message}")
        }
    }

    // ── Send ─────────────────────────────────────────────────────────────────

    /**
     * Send the Collection's loves that [service] doesn't have, one a second. [onlyIds]
     * limits it to those (an import's confirmed cross-service push). Returns what it
     * said, also passed to [notify].
     */
    suspend fun runBackfill(service: String, onlyIds: Set<String>? = null): String? {
        if (service in _sendProgress.value) return null
        val provider = provider(service) ?: return null
        if (!provider.isSignedIn()) return say("Sign in to ${provider.name} to sync loved tracks")
        val marks = settingsStore.getLovePushedKeys()
        val todo = lovedTracks().filter { marks[it.id]?.containsKey(service) != true && (onlyIds == null || it.id in onlyIds) }
        if (todo.isEmpty()) return if (onlyIds == null) say("Already up to date: no loves to push to ${provider.name}") else null

        _sendProgress.value = _sendProgress.value + (service to LoveProgress(0, todo.size, LovePhase.SEND))
        var pushed = 0
        var skipped = 0
        var failed = 0
        var removedMidRun = 0
        try {
            for ((i, track) in todo.withIndex()) {
                if (lovedTracks().none { it.id == track.id }) { removedMidRun++; continue }
                try {
                    when (val result = provider.loveTrack(track)) {
                        is LoveResult.Loved -> {
                            markPushed(track.id, service, result.ref)
                            clearMbidTombstone(result.ref)
                            pushed++
                        }
                        LoveResult.NoMatch -> skipped++
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "send to $service failed for “${track.title}”: ${e.message}")
                    failed++
                }
                _sendProgress.value = _sendProgress.value + (service to LoveProgress(i + 1, todo.size, LovePhase.SEND))
                if (i < todo.lastIndex && sendGapMs > 0) delay(sendGapMs)
            }
        } finally {
            _sendProgress.value = _sendProgress.value - service
        }
        return say(backfillSummary(pushed, skipped, failed, removedMidRun, provider))
    }

    /** Send, in the service's own scope: leaving the screen doesn't stop it. */
    fun startSend(service: String) {
        scope.launch { runBackfill(service) }
    }

    /** Import, in the service's own scope: leaving the screen doesn't stop it. */
    fun startImport(service: String, crossConfirmed: Boolean = false) {
        scope.launch { runImport(service, crossConfirmed) }
    }

    // ── Import ───────────────────────────────────────────────────────────────

    /** The other services an import from [service] would also love on: push on and signed in. */
    private suspend fun crossServices(service: String): List<LoveProvider> {
        val enabled = settingsStore.getLovePushEnabled()
        return providers.filter { p ->
            p.id != service && enabled[p.id] == true &&
                try { p.isSignedIn() } catch (e: CancellationException) { throw e } catch (_: Exception) { false }
        }
    }

    /**
     * What happens before an import of [service] starts ([LoveImportStart.Blocked]'s
     * reason is also passed to [notify]). [LoveImportStart.Confirm] puts
     * the row in its "Waiting for confirmation" phase until [runImport] or [cancelImport].
     */
    suspend fun prepareImport(service: String): LoveImportStart {
        val provider = provider(service)
        if (provider == null || !provider.loves.canImport) return LoveImportStart.NotAvailable
        if (service in _importProgress.value) return LoveImportStart.NotAvailable
        if (collectionLoading()) return blocked("Your Collection is still loading. Try the import again in a moment.")
        if (provider.importAccount() == null) return blocked(provider.rowState().importHint)
        val others = crossServices(service)
        if (others.isEmpty()) return LoveImportStart.Ready
        _importProgress.value = _importProgress.value + (service to LoveProgress(0, 0, LovePhase.CONFIRM))
        return LoveImportStart.Confirm(
            title = LoveCopy.IMPORT_CONFIRM_TITLE,
            message = crossConfirmMessage(provider.name, others.map { it.name }),
            button = LoveCopy.IMPORT_CONFIRM_BUTTON,
        )
    }

    private fun blocked(message: String): LoveImportStart = LoveImportStart.Blocked(message).also { notify(message) }

    /** The person cancelled the confirmation. */
    fun cancelImport(service: String) {
        if (_importProgress.value[service]?.phase == LovePhase.CONFIRM) _importProgress.value = _importProgress.value - service
    }

    /**
     * Import [service]'s loves. [crossConfirmed]: the person accepted the question
     * [prepareImport] asked, so the imported loves also go to the other services.
     * Returns what it said, also passed to [notify].
     */
    suspend fun runImport(service: String, crossConfirmed: Boolean = false): String? {
        val provider = provider(service) ?: return null
        if (!provider.loves.canImport) return null
        if (_importProgress.value[service]?.let { it.phase != LovePhase.CONFIRM } == true) return null
        _importProgress.value = _importProgress.value + (service to LoveProgress(0, 0, LovePhase.IMPORT))
        try {
            return say(importNow(provider, crossConfirmed))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "import from $service failed: ${e.message}")
            return say("Couldn’t import from ${provider.name}: ${e.message ?: "something went wrong"}")
        } finally {
            _importProgress.value = _importProgress.value - service
        }
    }

    private fun progress(service: String, done: Int, total: Int, phase: LovePhase) {
        _importProgress.value = _importProgress.value + (service to LoveProgress(done, total, phase))
    }

    private suspend fun importNow(provider: LoveProvider, crossConfirmed: Boolean): String? {
        val service = provider.id
        val label = provider.name
        val account = provider.importAccount() ?: return provider.rowState().importHint
        val others = if (crossConfirmed) crossServices(service) else emptyList()

        val cursor = settingsStore.getLoveImportCursors()[service] ?: 0L
        val walk = collectLoves(
            fetchPage = { pageCursor -> provider.getLovedPage(pageCursor, account) },
            cursor = cursor,
            pageSize = provider.pageSize,
            onProgress = { done, total -> progress(service, done, total, LovePhase.IMPORT) },
            retryDelaysMs = retryDelaysMs,
            pageGapMs = pageGapMs,
        )
        if (walk.error != null && walk.loves.isEmpty() && walk.skipped == 0) {
            return "Couldn’t import from $label: ${walk.error}"
        }
        if (walk.loves.isEmpty() && walk.error == null) {
            return if (cursor > 0) "No new loved tracks on $label" else "No loved tracks found on $label"
        }

        // The tombstones are load-bearing: without them removed tracks would come back.
        val startTombstones = try {
            tombstones.snapshot()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return "Couldn’t read your removed-tracks list, so nothing was imported: ${e.message}"
        }

        val collection = lovedTracks()
        val collectionIds = collection.map { it.id }.toSet()
        val marks = settingsStore.getLovePushedKeys()
        // A pre-tombstone removal: a mark whose row is gone.
        val orphanIds = marks.keys.filter { it !in collectionIds }.toSet()
        val markMbids = marks.mapNotNull { (id, entry) -> markedMbid(entry)?.let { id to it } }.toMap()

        suspend fun dropRemoved(plan: LoveImportPlan): LoveImportPlan {
            // A removal during the run must not be undone by this write.
            val now = try { tombstones.snapshot() } catch (e: CancellationException) { throw e } catch (_: Exception) { startTombstones }
            fun removed(row: Track): Boolean {
                val love = Love(row.artist, row.title, row.album.orEmpty(), row.recordingMbid, row.addedAt / 1000, service)
                if (isLoveTombstoned(now, love)) return true
                return isOrphanedLovePush(orphanIds, row.id) && loveTombstoneAt(now, love) == null
            }
            val dropped = plan.add.count(::removed)
            return plan.copy(add = plan.add.filterNot(::removed), tombstoned = plan.tombstoned + dropped)
        }

        // Each batch is saved, then marked: matched rows (already in the Collection, or
        // confirmed by an earlier batch) at once; added rows only once their save landed,
        // or the mark of a row never written would read as a removal later.
        val confirmedIds = mutableListOf<String>()
        var saveOk = true
        suspend fun commit(plan: LoveImportPlan, matchedIds: List<String>): Int {
            markBatch(matchedIds.filter { it in collectionIds || it in confirmedIds }, service)
            if (plan.add.isEmpty()) return 0
            val added = try {
                insertImported(plan.add)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "saving the import failed: ${e.message}")
                saveOk = false
                return 0
            }
            markBatch(added, service)
            confirmedIds += added
            return added.size
        }

        val named = walk.loves.filter { !it.needsLookup }
        val unnamed = walk.loves.filter { it.needsLookup }
        val plan1 = dropRemoved(planLoveImport(named, collection, startTombstones, markMbids, clock()))
        var added = commit(plan1, plan1.matchedIds)

        // The lookup tail: ListenBrainz loves with an MBID and no names.
        var lookupTransient = 0
        var lookupSkipped = 0
        var lookupRemoved = 0
        val lookupMatched = mutableListOf<String>()
        val resolved = mutableListOf<Love>()
        if (unnamed.isNotEmpty()) {
            val index = rowMbidIndex(collection + plan1.add, markMbids)
            progress(service, 0, unnamed.size, LovePhase.LOOKUP)
            for ((i, love) in unnamed.withIndex()) {
                if (isLoveTombstoned(startTombstones, love)) { lookupRemoved++ } else {
                    val existing = love.mbid?.lowercase()?.let { index[it] }
                    if (existing != null) lookupMatched += existing.id
                    else when (val found = lookupRecordingTitle(love.mbid!!)) {
                        is RecordingTitleLookup.Found -> resolved += love.copy(
                            artist = found.artist, title = found.title, album = found.album, mbid = found.mbid, needsLookup = false,
                        )
                        RecordingTitleLookup.Transient -> lookupTransient++
                        RecordingTitleLookup.Missing -> lookupSkipped++
                    }
                }
                progress(service, i + 1, unnamed.size, LovePhase.LOOKUP)
            }
        }
        val plan2 = dropRemoved(planLoveImport(resolved, collection + plan1.add, startTombstones, markMbids, clock()))
        added += commit(plan2, plan2.matchedIds + lookupMatched)

        val nextCursor = if (walk.complete && saveOk && lookupTransient == 0) nextLoveCursor(cursor, walk.loves, true) else cursor
        if (nextCursor > cursor) settingsStore.setLoveImportCursor(service, nextCursor)

        val matched = plan1.matchedIds.size + plan2.matchedIds.size + lookupMatched.size + plan1.merged + plan2.merged
        val tombstoned = plan1.tombstoned + plan2.tombstoned + lookupRemoved
        val skipped = walk.skipped + lookupSkipped
        val message = if (!walk.complete && walk.error != null) {
            "Imported $added from $label, then stopped: ${walk.error}. Run it again to pick up the rest."
        } else {
            importSummary(
                added = added, label = label, matched = matched, skipped = skipped, tombstoned = tombstoned,
                capped = walk.capped, lookupTransient = lookupTransient, saveOk = saveOk,
                otherNames = if (crossConfirmed) others.map { it.name } else emptyList(),
            )
        }

        if (crossConfirmed && confirmedIds.isNotEmpty()) {
            val ids = confirmedIds.toSet()
            for (other in others) {
                if (other.id in _sendProgress.value) {
                    notify("A ${other.name} backfill is still running. Once it finishes, send the " +
                        "${com.parachord.shared.format.countOf(ids.size, "imported love")} from ${other.name}’s settings.")
                } else {
                    scope.launch { runBackfill(other.id, ids) }
                }
            }
        }
        return message
    }

    private fun say(message: String?): String? {
        if (message != null) notify(message)
        return message
    }

    /** Waits for background work in tests. */
    internal suspend fun idle() {
        scope.coroutineContext[Job]?.children?.toList()?.filter { it != retryJob }?.forEach { it.join() }
    }
}

/** The question before an import also loves on other services (desktop's words). */
fun crossConfirmMessage(label: String, others: List<String>): String {
    val otherLabel = com.parachord.shared.format.andList(others)
    val because = if (others.size == 1) "“Push loves to $otherLabel” is on" else "pushing loves is on for each of them"
    return "Tracks you import from $label will also be loved on $otherLabel, because $because. This can’t be undone from Parachord."
}

/** Send's summary (desktop's words). */
fun backfillSummary(pushed: Int, skipped: Int, failed: Int, removedMidRun: Int, provider: LoveProvider): String {
    var msg = "Backfilled $pushed love${if (pushed == 1) "" else "s"} to ${provider.name}"
    if (skipped > 0) msg += " ($skipped skipped: ${if (provider.loves.needs == LoveNeeds.MBID) "no MBID" else "no match"})"
    if (removedMidRun > 0) msg += " ($removedMidRun removed during the run)"
    if (failed > 0) msg += " ($failed failed)"
    return msg
}

/** Import's summary (desktop's words): it adds up to what the service returned. */
fun importSummary(
    added: Int,
    label: String,
    matched: Int,
    skipped: Int,
    tombstoned: Int,
    capped: Boolean,
    lookupTransient: Int,
    saveOk: Boolean,
    otherNames: List<String>,
): String {
    var msg = "Imported $added from $label. $matched already in your collection, $skipped skipped"
    if (tombstoned > 0) msg += ", $tombstoned you removed"
    if (capped) msg += ". Stopped at the import page cap, so older loves were left out"
    if (lookupTransient > 0) msg += ". Couldn’t reach MusicBrainz for $lookupTransient of them; run the import again"
    if (!saveOk) {
        val otherLabel = com.parachord.shared.format.andList(otherNames)
        val otherSettings = if (otherNames.size == 1) "$otherLabel’s settings" else "the settings of $otherLabel"
        msg += ". Saving the library failed; run the import again after a restart" +
            if (otherNames.isNotEmpty()) ", or send the imported loves from $otherSettings" else ""
    }
    return msg
}

/** Loves in [loved] that [service] has no mark for: the Send row's count. */
fun unsentLoveCount(loved: List<Track>, marks: Map<String, Map<String, LoveMark>>, service: String): Int =
    loved.count { marks[it.id]?.containsKey(service) != true }

/** A change to the built-in providers' accounts (sign-ins and usernames), for [rowsFlow]. */
fun loveAccountChanges(settingsStore: SettingsStore): Flow<Any?> = combine(
    settingsStore.getLastFmSessionKeyFlow(),
    settingsStore.getLastFmUsernameFlow(),
    settingsStore.getListenBrainzTokenFlow(),
    settingsStore.getListenBrainzUsernameFlow(),
    // Apple Music's favourites read the app's sign-in (the musicKit bridge).
    settingsStore.getAppleMusicUserTokenFlow(),
) { a, b, c, d, e -> listOf(a != null, b, c != null, d, e != null) }

/**
 * The three Settings rows of every provider, as they change: its account, its push
 * switch, the cursor (Import new), the runs' progress and the unsent count.
 */
fun LovesService.rowsFlow(
    settingsStore: SettingsStore,
    lovedTracksFlow: Flow<List<Track>>,
    accountChanges: Flow<Any?>,
): Flow<Map<String, LoveRowsView>> = combine(
    lovedTracksFlow,
    settingsStore.getLovePushedKeysFlow(),
    settingsStore.getLovePushEnabledFlow(),
    settingsStore.getLoveImportCursorsFlow(),
    combine(importProgress, sendProgress, accountChanges, rowsRefresh) { i, s, _, _ -> i to s },
) { loved, marks, enabled, cursors, (imports, sends) ->
    Snapshot(loved, marks, enabled, cursors, imports, sends)
}.let { snapshots ->
    kotlinx.coroutines.flow.flow {
        snapshots.collect { s ->
            emit(providers.associate { p ->
                p.id to loveRowsView(
                    name = p.name,
                    loves = p.loves,
                    state = p.rowState(),
                    pushOn = s.enabled[p.id] == true,
                    importProgress = s.imports[p.id],
                    hasImported = (s.cursors[p.id] ?: 0L) > 0L,
                    sendProgress = s.sends[p.id],
                    unpushedCount = unsentLoveCount(s.loved, s.marks, p.id),
                )
            })
        }
    }
}

private data class Snapshot(
    val loved: List<Track>,
    val marks: Map<String, Map<String, LoveMark>>,
    val enabled: Map<String, Boolean>,
    val cursors: Map<String, Long>,
    val imports: Map<String, LoveProgress>,
    val sends: Map<String, LoveProgress>,
)
