package com.parachord.shared.loves

import com.parachord.shared.api.LastFmClient
import com.parachord.shared.api.ListenBrainzClient
import com.parachord.shared.api.MusicBrainzClient
import com.parachord.shared.config.AppConfig
import com.parachord.shared.metadata.MbidEnrichmentService
import com.parachord.shared.model.Track
import com.parachord.shared.platform.Log
import com.parachord.shared.settings.SettingsStore
import kotlinx.coroutines.CancellationException

/**
 * Loves as one contract for every service a heart can reach (#861, a port of
 * desktop's `love-providers.js`, parachord#1559), so the push, Send and Import
 * ([LovesService]) never branch on a service's name.
 *
 * There is no unlove: Parachord never removes a love on any service.
 */

/** What identifies a track on a service. */
@kotlinx.serialization.Serializable
enum class LoveNeeds { MBID, NAME, SERVICE_ID }

/** What a love provider declares (desktop's manifest `loves` field). */
@kotlinx.serialization.Serializable
data class LoveDescriptor(
    /** The word for the UI: "Love", "Like", "Star". */
    val verb: String,
    val needs: LoveNeeds,
    /** Whether the service can list your loves (Import shows only then). */
    val canImport: Boolean,
    /** Rows the service's page holds, when the manifest says (Amazon's 50). */
    val pageSize: Int? = null,
)

/** The contract level this app knows. */
const val LOVES_CONTRACT = 1

/**
 * A manifest's `loves` field, validated (desktop's `loveDescriptor`), or null:
 * absent, malformed, or a contract this app doesn't know.
 */
fun loveDescriptor(loves: kotlinx.serialization.json.JsonElement?): LoveDescriptor? {
    val o = loves as? kotlinx.serialization.json.JsonObject ?: return null
    fun prim(key: String) = o[key] as? kotlinx.serialization.json.JsonPrimitive
    if (prim("contract")?.takeIf { !it.isString }?.content != LOVES_CONTRACT.toString()) return null
    val verb = prim("verb")?.takeIf { it.isString }?.content?.trim()?.ifEmpty { null } ?: return null
    val needs = when (prim("needs")?.takeIf { it.isString }?.content) {
        "mbid" -> LoveNeeds.MBID
        "name" -> LoveNeeds.NAME
        "serviceId" -> LoveNeeds.SERVICE_ID
        else -> return null
    }
    val canImport = prim("canImport")?.takeIf { !it.isString }?.content == "true"
    val pageSize = prim("pageSize")?.takeIf { !it.isString }?.content?.toIntOrNull()?.takeIf { it in 1..1000 }
    return LoveDescriptor(verb, needs, canImport, pageSize)
}

/** What a push did: loved ([ref] is what the service stored, ListenBrainz's MBID), or couldn't place the track. */
sealed class LoveResult {
    data class Loved(val ref: String? = null) : LoveResult()
    data object NoMatch : LoveResult()
}

/** What the Settings rows need to know about a provider. */
data class LoveRowState(
    /** Push and Send need it. */
    val signedIn: Boolean,
    /** Import needs an account to read. */
    val importReady: Boolean,
    val signedOutHint: String,
    val importHint: String,
    val offLabel: String,
)

/**
 * A service a heart can reach. [loveTrack] throws on a failed or refused request,
 * so a failure is never read as a success; it answers [LoveResult.NoMatch] when it
 * can't identify the track confidently (it never loves a guess).
 */
interface LoveProvider {
    val id: String
    val name: String
    val loves: LoveDescriptor
    /** Rows a page holds, for the walk's cap reporting. */
    val pageSize: Int
    suspend fun isSignedIn(): Boolean
    suspend fun loveTrack(track: Track): LoveResult
    /**
     * One page of [account]'s loves, newest first. [cursor] is null for the first
     * page and then the last page's [LovedPage.next]. Only when [LoveDescriptor.canImport].
     */
    suspend fun getLovedPage(cursor: String?, account: String): LovedPage
    /** Whose loves an import reads, or null when there's no account yet. */
    suspend fun importAccount(): String?
    suspend fun rowState(): LoveRowState
}

/** The words a verb makes in the Settings rows: "Push loves to X", "Import loved tracks". */
data class LoveWords(val verb: String, val plural: String, val past: String) {
    /** The row's noun ("loved tracks"). */
    val tracksNoun: String get() = "$past tracks"
}

fun loveWords(verb: String?): LoveWords {
    val v = verb?.trim()?.lowercase()?.ifEmpty { null } ?: "love"
    val (plural, past) = when (v) {
        "love" -> "loves" to "loved"
        "like" -> "likes" to "liked"
        "star" -> "stars" to "starred"
        "favorite" -> "favorites" to "favorited"
        else -> "${v}s" to (if (v.endsWith("e")) "${v}d" else "${v}ed")
    }
    return LoveWords(v.replaceFirstChar { it.uppercase() }, plural, past)
}

/** Where a run is: reading pages, waiting for the cross-service question, looking names up, or sending. */
enum class LovePhase { IMPORT, CONFIRM, LOOKUP, SEND }

/** A run's progress, for its row's hint. */
data class LoveProgress(val done: Int, val total: Int, val phase: LovePhase)

/**
 * A love provider's three Settings rows, as both apps draw them (#829, desktop's
 * `LovedTracks`): Import (only when the service can list loves; it needs an account
 * to read, not a sign-in), "Push loves to X" (off and locked until signed in, the
 * saved choice kept) and "Send N loved tracks to X" (signed in, with something unsent).
 */
data class LoveRowsView(
    val importShown: Boolean,
    val importLabel: String,
    val importHint: String,
    val importButton: String,
    val importEnabled: Boolean,
    val importBusy: Boolean,
    val pushLabel: String,
    val pushHint: String,
    val pushChecked: Boolean,
    val pushEnabled: Boolean,
    val sendShown: Boolean,
    val sendLabel: String,
    val sendHint: String,
    val sendBusy: Boolean,
)

fun loveRowsView(
    name: String,
    loves: LoveDescriptor,
    state: LoveRowState,
    pushOn: Boolean,
    importProgress: LoveProgress?,
    hasImported: Boolean,
    sendProgress: LoveProgress?,
    unpushedCount: Int,
): LoveRowsView {
    val w = loveWords(loves.verb)
    val importHint = when {
        importProgress?.phase == LovePhase.CONFIRM -> LoveCopy.CONFIRMING
        importProgress?.phase == LovePhase.LOOKUP -> "${LoveCopy.LOOKING_UP} ${importProgress.done} of ${importProgress.total}"
        importProgress != null -> "Importing… ${importProgress.done} of ${importProgress.total}"
        state.importReady -> "Add your $name ${w.plural} to your Collection"
        else -> state.importHint
    }
    return LoveRowsView(
        importShown = loves.canImport,
        importLabel = "Import ${w.tracksNoun}",
        importHint = importHint,
        importButton = if (hasImported) "Import new" else "Import",
        importEnabled = state.importReady && importProgress == null,
        importBusy = importProgress != null,
        pushLabel = "Push ${w.plural} to $name",
        pushHint = if (state.signedIn) "${w.verb} it on $name when you love it here" else state.signedOutHint,
        pushChecked = state.signedIn && pushOn,
        pushEnabled = state.signedIn,
        sendShown = state.signedIn && unpushedCount > 0,
        sendLabel = "Send ${com.parachord.shared.format.countOf(unpushedCount, "loved track")} to $name",
        sendHint = if (sendProgress != null) "Sending… ${sendProgress.done} of ${sendProgress.total}"
        else "Loves from before you turned this on. $name dates them today.",
        sendBusy = sendProgress != null,
    )
}

/** The words a run says (desktop's toasts and dialog). */
object LoveCopy {
    const val IMPORT_CONFIRM_TITLE = "Import loved tracks"
    const val IMPORT_CONFIRM_BUTTON = "Import"
    const val CONFIRMING = "Waiting for confirmation…"
    const val LOOKING_UP = "Looking up names…"
    const val SEND_BUTTON = "Send"
}

private val SCROBBLER_ROW = { name: String, signedIn: Boolean, username: String? ->
    LoveRowState(
        signedIn = signedIn,
        importReady = !username.isNullOrBlank(),
        signedOutHint = "Sign in to scrobble first",
        importHint = "Add your $name username first",
        offLabel = "Signed out",
    )
}

/**
 * Last.fm: identified by name (`track.love` takes artist and title; a valid recording
 * MBID rides along). Its loves page by page number. Import needs only a username.
 */
class LastFmLoveProvider(
    private val settingsStore: SettingsStore,
    private val client: LastFmClient,
    private val appConfig: AppConfig,
) : LoveProvider {
    override val id = "lastfm"
    override val name = "Last.fm"
    override val loves = LoveDescriptor("Love", LoveNeeds.NAME, canImport = true)
    override val pageSize = 200

    override suspend fun isSignedIn() = settingsStore.getLastFmSessionKey() != null

    override suspend fun loveTrack(track: Track): LoveResult {
        val sessionKey = settingsStore.getLastFmSessionKey()
            ?: throw IllegalStateException("Last.fm isn’t signed in")
        client.loveTrack(
            artist = track.artist,
            title = track.title,
            apiKey = appConfig.lastFmApiKey,
            sessionKey = sessionKey,
            sharedSecret = appConfig.lastFmSharedSecret,
            recordingMbid = track.recordingMbid?.takeIf { isLoveMbid(it) },
        )
        return LoveResult.Loved()
    }

    override suspend fun getLovedPage(cursor: String?, account: String): LovedPage {
        val page = cursor?.toIntOrNull()?.takeIf { it >= 1 } ?: 1
        val parsed = parseLastfmLovedPage(client.getUserLovedTracks(account, appConfig.lastFmApiKey, page, pageSize))
        val last = parsed.returned == 0 || (parsed.totalPages != null && page >= parsed.totalPages)
        return parsed.copy(next = if (last) null else (page + 1).toString())
    }

    override suspend fun importAccount() = settingsStore.getLastFmUsername()?.ifBlank { null }

    override suspend fun rowState() = SCROBBLER_ROW(name, isSignedIn(), importAccount())
}

/**
 * ListenBrainz: identified by recording MBID. The provider finds it (the track's
 * own, then the mapper and ISRC, then a MusicBrainz search scoring 90 or more, as
 * desktop's `resolveMbidForLove`), and a track it can't place is [LoveResult.NoMatch].
 * Its loves page by offset.
 */
class ListenBrainzLoveProvider(
    private val settingsStore: SettingsStore,
    private val client: ListenBrainzClient,
    private val mbidEnrichment: MbidEnrichmentService,
    private val musicBrainz: MusicBrainzClient? = null,
) : LoveProvider {
    override val id = "listenbrainz"
    override val name = "ListenBrainz"
    override val loves = LoveDescriptor("Love", LoveNeeds.MBID, canImport = true)
    override val pageSize = 100

    override suspend fun isSignedIn() = settingsStore.getListenBrainzToken() != null

    override suspend fun loveTrack(track: Track): LoveResult {
        val token = settingsStore.getListenBrainzToken()
            ?: throw IllegalStateException("ListenBrainz isn’t signed in")
        val mbid = resolveMbid(track) ?: return LoveResult.NoMatch
        if (!client.submitRecordingFeedback(mbid, score = 1, token = token)) {
            throw IllegalStateException("ListenBrainz refused the love")
        }
        return LoveResult.Loved(mbid)
    }

    private suspend fun resolveMbid(track: Track): String? {
        track.recordingMbid?.takeIf { isLoveMbid(it) }?.let { return it }
        if (track.artist.isBlank() || track.title.isBlank()) return null
        try {
            mbidEnrichment.getRecordingMbid(track.artist, track.title, track.isrc, track.album)
                ?.takeIf { isLoveMbid(it) }?.let { return it }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("ListenBrainzLoves", "MBID lookup failed: ${e.message}")
        }
        val mb = musicBrainz ?: return null
        return try {
            val artist = track.artist.replace("\"", "\\\"")
            val title = track.title.replace("\"", "\\\"")
            val top = mb.searchRecordings("artist:\"$artist\" AND recording:\"$title\"", limit = 3).recordings.firstOrNull()
            top?.takeIf { (it.score ?: 0) >= 90 && isLoveMbid(it.id) }?.id
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    override suspend fun getLovedPage(cursor: String?, account: String): LovedPage {
        val offset = cursor?.toIntOrNull()?.takeIf { it >= 0 } ?: 0
        val parsed = parseListenbrainzFeedbackPage(client.getLovedFeedback(account, offset, pageSize))
        val seen = offset + parsed.returned
        val last = parsed.returned == 0 || (parsed.total > 0 && seen >= parsed.total)
        return parsed.copy(next = if (last) null else seen.toString())
    }

    override suspend fun importAccount() = settingsStore.getListenBrainzUsername()?.ifBlank { null }

    override suspend fun rowState() = SCROBBLER_ROW(name, isSignedIn(), importAccount())
}
