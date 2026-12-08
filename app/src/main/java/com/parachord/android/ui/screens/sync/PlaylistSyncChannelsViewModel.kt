package com.parachord.android.ui.screens.sync

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.parachord.shared.sync.PlaylistSyncChannel
import com.parachord.shared.sync.PlaylistSyncChannelManager
import com.parachord.android.sync.SyncScheduler
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import com.parachord.shared.playback.resolverDisplayName
import com.parachord.shared.playlist.PlaylistSyncLine
import com.parachord.shared.playlist.SyncLineModel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Backs the per-playlist [com.parachord.android.ui.components.PlaylistSyncChannelsSheet]
 * (parity with iOS's `PlaylistSyncChannelsSheet`). Thin VM over the SHARED
 * [PlaylistSyncChannelManager] — no channel logic lives here, only the UI
 * state (loaded channels + the keep/delete confirmation + the AM "remove
 * manually" heads-up).
 */
class PlaylistSyncChannelsViewModel(
    private val manager: PlaylistSyncChannelManager,
    private val syncScheduler: SyncScheduler,
) : ViewModel() {

    private val _channels = MutableStateFlow<List<PlaylistSyncChannel>>(emptyList())
    val channels: StateFlow<List<PlaylistSyncChannel>> = _channels.asStateFlow()

    private val _loading = MutableStateFlow(true)
    val loading: StateFlow<Boolean> = _loading.asStateFlow()

    /** The channel awaiting the user's keep/delete choice (toggle OFF flow). */
    private val _pendingOff = MutableStateFlow<PlaylistSyncChannel?>(null)
    val pendingOff: StateFlow<PlaylistSyncChannel?> = _pendingOff.asStateFlow()

    /** Provider display name for the "remove manually" heads-up (null = hidden). */
    private val _headsUp = MutableStateFlow<String?>(null)
    val headsUp: StateFlow<String?> = _headsUp.asStateFlow()

    /** One-way MIRROR mode — for dynamic/algorithmic playlists (a followed Daily
     *  Brew, or a SmarterPlaylists-managed one Spotify reports as yours).
     *  [mirrorOnly] = effective (checked); [mirrorOnlyForced] = locked ON because
     *  the playlist is followed/hosted (inherently one-way, can't be made two-way). */
    private val _mirrorOnly = MutableStateFlow(false)
    val mirrorOnly: StateFlow<Boolean> = _mirrorOnly.asStateFlow()

    private val _mirrorOnlyForced = MutableStateFlow(false)
    val mirrorOnlyForced: StateFlow<Boolean> = _mirrorOnlyForced.asStateFlow()

    /** The playlist page's sync line (#898, shared [PlaylistSyncLine]); null when there's nothing to show. */
    private val _syncLine = MutableStateFlow<SyncLineModel?>(null)
    val syncLine: StateFlow<SyncLineModel?> = _syncLine.asStateFlow()

    /** One-off messages for a toast (desktop's: Sync to X, Keep local only). */
    private val _notices = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val notices: SharedFlow<String> = _notices.asSharedFlow()

    private var localId: String = ""

    fun load(localId: String) {
        this.localId = localId
        viewModelScope.launch {
            _loading.value = true
            _channels.value = manager.getChannels(localId)
            _syncLine.value = manager.syncLine(localId)
            val st = manager.getMirrorOnlyState(localId)
            _mirrorOnly.value = st.effective
            _mirrorOnlyForced.value = st.forced
            _loading.value = false
        }
    }

    /** Toggle MIRROR-ONLY (one-way from the source), then start a sync so the new
     *  reconcile mode takes effect right away. The sync is a WorkManager job
     *  ([SyncScheduler.runNow]), so it keeps its network if the app leaves the
     *  screen (#957); one already queued or running is kept. Ignored when forced
     *  (the UI locks the toggle, but guard here too). */
    fun setMirrorOnly(value: Boolean) {
        if (_mirrorOnlyForced.value) return
        viewModelScope.launch {
            manager.setMirrorOnly(localId, value)
            _mirrorOnly.value = value
            syncScheduler.runNow()
        }
    }

    /** Toggle a channel ON — applied directly (no confirmation), then a sync is
     *  started so the new mirror materializes RIGHT AWAY instead of waiting for
     *  the scheduled cycle. The override is written first, so the sync honors it.
     *  The sync is a WorkManager job ([SyncScheduler.runNow]), so it keeps its
     *  network if the app leaves the screen (#957); the channels reload once it
     *  has finished, while the sheet is still open. */
    fun enableChannel(providerId: String) {
        viewModelScope.launch {
            manager.setChannel(localId, providerId, enabled = true)
            reload()
            syncScheduler.runNow()
            awaitUserSync()
            reload()
        }
    }

    /** Waits for the user's sync job to be queued and then finish (up to 10 minutes). */
    private suspend fun awaitUserSync() {
        withTimeoutOrNull(USER_SYNC_WAIT_MS) {
            syncScheduler.userSyncPending.first { it }
            syncScheduler.userSyncPending.first { !it }
        }
    }

    /** The sync line's "Sync to X": turn the channel on and say the next sync makes the copy. */
    fun startSync(providerId: String) {
        _notices.tryEmit(PlaylistSyncLine.startMessage(resolverDisplayName(providerId)))
        enableChannel(providerId)
    }

    /**
     * The sync line's "Stop syncing to X…": a mirror with a copy asks keep or
     * delete first (the same confirmation as the Sync sheet's switch).
     */
    fun requestStop(providerId: String) {
        _pendingOff.value = _channels.value.firstOrNull { it.providerId == providerId }
            ?: PlaylistSyncChannel(providerId, resolverDisplayName(providerId), connected = true, enabled = true, available = true)
    }

    /** Keep local only, or resume syncing (#898): the links stay; while it's on nothing is sent. */
    fun setLocalOnly(localOnly: Boolean) {
        viewModelScope.launch {
            manager.setLocalOnly(localId, localOnly)
            reload()
            _notices.tryEmit(PlaylistSyncLine.localOnlyMessage(localOnly))
        }
    }

    /** Toggle a channel OFF — open the keep/delete confirmation. */
    fun requestDisable(channel: PlaylistSyncChannel) {
        _pendingOff.value = channel
    }

    fun cancelDisable() {
        _pendingOff.value = null
    }

    /**
     * Resolve the keep/delete confirmation. [deleteRemote] = also delete from the
     * service. If the remote delete is UNSUPPORTED (Apple Music), surfaces the
     * provider display name via [headsUp].
     */
    fun confirmDisable(channel: PlaylistSyncChannel, deleteRemote: Boolean) {
        _pendingOff.value = null
        viewModelScope.launch {
            val unsupported = manager.disableChannel(localId, channel.providerId, deleteRemote)
            if (unsupported != null) {
                _headsUp.value = unsupported
            }
            reload()
        }
    }

    fun dismissHeadsUp() {
        _headsUp.value = null
    }

    private suspend fun reload() {
        _channels.value = manager.getChannels(localId)
        _syncLine.value = manager.syncLine(localId)
    }

    private companion object {
        const val USER_SYNC_WAIT_MS = 10 * 60 * 1000L
    }
}
