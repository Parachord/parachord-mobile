package com.parachord.shared.repository

import com.parachord.shared.ui.UiMessages
import com.parachord.shared.api.LastFmClient
import com.parachord.shared.api.LastFmHiddenListeningException
import com.parachord.shared.api.LastFmRateLimitedException
import com.parachord.shared.api.LastFmUnavailableException
import com.parachord.shared.api.ListenBrainzClient
import com.parachord.shared.api.bestImageUrl
import com.parachord.shared.db.dao.FriendDao
import com.parachord.shared.metadata.MetadataService
import com.parachord.shared.model.Friend
import com.parachord.shared.model.HistoryAlbum
import com.parachord.shared.model.HistoryArtist
import com.parachord.shared.model.HistoryTrack
import com.parachord.shared.model.RecentTrack
import com.parachord.shared.model.Resource
import com.parachord.shared.model.Track
import com.parachord.shared.platform.Log
import com.parachord.shared.platform.currentTimeMillis
import com.parachord.shared.platform.randomUUID
import com.parachord.shared.playback.ListenAlongPoll
import com.parachord.shared.playback.ListenAlongPollResult
import com.parachord.shared.playback.listenAlongPollOf
import com.parachord.shared.settings.SettingsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Repository for managing friends and fetching their listening data.
 * Mirrors the desktop app's friend management (add, validate, fetch activity).
 *
 * The Last.fm API key is passed in via constructor (Android sources it
 * from `BuildConfig.LASTFM_API_KEY`; iOS will source it from
 * `AppConfig` once the iOS DI module lights up).
 */
class FriendsRepository(
    private val friendDao: FriendDao,
    private val lastFmClient: LastFmClient,
    private val listenBrainzClient: ListenBrainzClient,
    private val metadataService: MetadataService,
    private val settingsStore: SettingsStore,
    private val lastFmApiKey: String,
    private val nowMs: () -> Long = { currentTimeMillis() },
) {
    companion object {
        private const val TAG = "FriendsRepository"
        /** How many top tracks Listeners' Play queues. */
        const val LISTENER_TOP_TRACKS = 10
        /** Cooldown between full friend-activity refresh cycles so phone and car triggers don't double API calls. */
        const val ACTIVITY_REFRESH_COOLDOWN_MS = 30_000L
    }

    private val activityRefreshMutex = Mutex()
    private var lastActivityRefreshMs: Long? = null

    /** All friends as a live-updating Flow. */
    fun getAllFriends(): Flow<List<Friend>> = friendDao.getAllFriends()

    /** Only friends pinned to sidebar (manual or auto-pinned). */
    fun getPinnedFriends(): Flow<List<Friend>> = friendDao.getPinnedFriends()

    /** Get a single friend by ID. */
    suspend fun getFriendById(id: String): Friend? = friendDao.getFriendById(id)

    /**
     * The friend a profile page shows for [id]: the saved friend, or for an unsaved id
     * (`transient:service:user`, see [unsavedFriendId]) the saved friend with that service and
     * username when there is one, else an unsaved friend with no cached track. A failed read of
     * the saved list falls back to the unsaved friend; null for an id that isn't either.
     */
    suspend fun profileFriend(id: String): Friend? {
        val byId = try { friendDao.getFriendById(id) } catch (e: CancellationException) { throw e } catch (e: Exception) { null }
        if (byId != null) return byId
        if (parseUnsavedFriendId(id) == null) return null
        val all = try { friendDao.getAllFriendsSync() } catch (e: CancellationException) { throw e } catch (e: Exception) { emptyList() }
        return chooseProfileFriend(id, savedById = null, allSaved = all)
    }

    /**
     * The friend a `parachord://friend/{id}` link names. Desktop writes the
     * username there (else the id, else the name) and its handler accepts any
     * of the three, the names case-insensitively (#470).
     */
    suspend fun findFriendForLink(key: String): Friend? =
        friendDao.getFriendById(key) ?: friendDao.getAllFriendsSync().let { all ->
            all.firstOrNull { it.username.equals(key, ignoreCase = true) }
                ?: all.firstOrNull { it.displayName.equals(key, ignoreCase = true) }
        }

    /**
     * Look up a saved friend by `(service, username)`. Case-insensitive
     * on the username so the deeplink user `?user=mrmonkey` finds a
     * stored "MrMonkey".
     *
     * Used by the `parachord://listen-along` dispatcher to decide
     * between calling [MainViewModel.startListenAlong] with a stored
     * Friend (this returns non-null) versus minting a transient one
     * via [fetchTransientFriendNowPlaying] (this returns null).
     */
    suspend fun findByServiceAndUsername(service: String, username: String): Friend? =
        withContext(Dispatchers.Default) {
            friendDao.findByServiceAndUsername(service, username)
        }

    /**
     * Fetch the target user's currently-playing track and build a
     * synthetic, NON-PERSISTED [Friend] record for the
     * `parachord://listen-along` deeplink path. Returns `null` when:
     *
     *  - LB user has no `playing-now` entry, OR
     *  - Last.fm response's first track has `@attr.nowplaying != "true"`,
     *    OR
     *  - the API call fails (calm UX — caller surfaces a "not currently
     *    listening" toast rather than an error).
     *
     * The returned Friend's id is `transient:{service}:{user}` and its
     * `transient` flag is `true`. Callers pass it directly to
     * `MainViewModel.startListenAlong(friend)` — that VM only reads
     * cachedTrack* fields + id/displayName/service, none of which need
     * a Room row to exist. `cachedTrackTimestamp` is stamped at "now"
     * (seconds since epoch) so [Friend.isOnAir] returns true.
     */
    suspend fun fetchTransientFriendNowPlaying(service: String, user: String): Friend? =
        withContext(Dispatchers.Default) {
            try {
                transientNowPlaying(service, user, strict = false)
            } catch (e: Exception) {
                Log.w(TAG, "fetchTransientFriendNowPlaying failed for $service:$user", e)
                null
            }
        }

    /**
     * [fetchTransientFriendNowPlaying]'s lookup. With [strict] a failed request throws
     * (the ListenBrainz client's own swallowing is bypassed) so the Listen Along poll can
     * tell it from "not listening"; without it the client answers null as before.
     */
    private suspend fun transientNowPlaying(service: String, user: String, strict: Boolean): Friend? {
        // The same answer a saved friend gets for the same account (#610): a
        // radio station's playing-now is empty between songs, and reading only
        // that ended a link-followed session there.
        return when (service) {
            "listenbrainz" -> {
                val playing = if (strict) listenBrainzClient.getPlayingNowOrThrow(user)
                else listenBrainzClient.getPlayingNow(user)
                if (playing != null) {
                    return buildTransientFriend(
                        service = service, user = user,
                        trackName = playing.trackName, trackArtist = playing.artistName,
                        trackAlbum = playing.releaseName, artworkUrl = null,
                    )
                }
                // Nothing playing right now: the latest listen, timed as a
                // saved friend's is, so it counts for 10 minutes ([Friend.isOnAir]).
                val latest = (if (strict) listenBrainzClient.getRecentListensOrThrow(user, count = 1)
                else listenBrainzClient.getRecentListens(user, count = 1)).firstOrNull() ?: return null
                buildTransientFriend(
                    service = service, user = user,
                    trackName = latest.trackName, trackArtist = latest.artistName,
                    trackAlbum = latest.releaseName, artworkUrl = latest.artworkUrl,
                    timestamp = latest.listenedAt,
                )
            }
            "lastfm" -> {
                val response = lastFmClient.getUserRecentTracks(user = user, apiKey = lastFmApiKey, limit = 2)
                val tracks = response.recenttracks?.track.orEmpty()
                val first = tracks.firstOrNull() ?: return null
                val artist = first.artist?.name?.takeIf { it.isNotBlank() } ?: return null
                val title = first.name.takeIf { it.isNotBlank() } ?: return null
                buildTransientFriend(
                    service = service, user = user,
                    trackName = title, trackArtist = artist,
                    trackAlbum = first.album?.name?.takeIf { it.isNotBlank() },
                    artworkUrl = first.image.bestImageUrl(),
                    timestamp = lastFmActivityTimestamp(tracks, currentTimeMillis() / 1000),
                )
            }
            else -> null
        }
    }

    /**
     * One Listen Along poll of [friend] (#585): what they're playing, that they aren't
     * playing anything, or that the request couldn't answer. A failed request is never
     * reported as "not listening". [ListenAlongPollResult.friend] is the refreshed friend
     * (null on [ListenAlongPoll.Failed], or when a saved friend's row is gone). For a
     * transient friend (a `parachord://listen-along` link) a [ListenAlongPoll.NotListening]
     * result carries the friend that was passed in.
     */
    suspend fun pollListenAlong(friend: Friend): ListenAlongPollResult =
        withContext(Dispatchers.Default) {
            try {
                if (friend.transient) {
                    val now = transientNowPlaying(friend.service, friend.username, strict = true)
                    ListenAlongPollResult(listenAlongPollOf(now), now ?: friend)
                } else {
                    refreshActivity(friend, strict = true)
                    val fresh = friendDao.getFriendById(friend.id)
                    ListenAlongPollResult(listenAlongPollOf(fresh), fresh)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (e is LastFmHiddenListeningException) {
                    // A transient friend's hidden profile: an answer, not a failure.
                    ListenAlongPollResult(ListenAlongPoll.NotListening, friend)
                } else {
                    Log.w(TAG, "Listen Along poll failed for ${friend.service}:${friend.username}", e)
                    ListenAlongPollResult(ListenAlongPoll.Failed, null)
                }
            }
        }

    private fun buildTransientFriend(
        service: String,
        user: String,
        trackName: String,
        trackArtist: String,
        trackAlbum: String?,
        artworkUrl: String?,
        timestamp: Long = currentTimeMillis() / 1000,
    ): Friend = Friend(
        id = unsavedFriendId(service, user),
        username = user,
        service = service,
        displayName = user,
        avatarUrl = null,
        addedAt = currentTimeMillis(),
        lastFetchedAt = currentTimeMillis(),
        cachedTrackName = trackName,
        cachedTrackArtist = trackArtist,
        cachedTrackAlbum = trackAlbum,
        cachedTrackArtworkUrl = artworkUrl,
        // Seconds since epoch — matches the timestamp scale used by
        // refreshLastFmActivity and refreshListenBrainzActivity, so
        // Friend.isOnAir's 10-min window evaluates correctly.
        cachedTrackTimestamp = timestamp,
        pinnedToSidebar = false,
        autoPinned = false,
        transient = true,
    )

    /** Remove a friend locally and unfollow on the service. */
    suspend fun removeFriend(friendId: String) = withContext(Dispatchers.Default) {
        val friend = friendDao.getFriendById(friendId) ?: return@withContext
        // Add to deleted keys so sync doesn't re-add them
        val key = "${friend.service}:${friend.username.lowercase()}"
        settingsStore.addDeletedFriendKey(key)
        // Unfollow on service (ListenBrainz supports this; Last.fm does not)
        unfollowOnService(friend)
        // Delete locally
        friendDao.delete(friendId)
    }

    /** Manually pin/unpin a friend to the sidebar. */
    suspend fun pinFriend(friendId: String, pinned: Boolean) {
        friendDao.setPinned(id = friendId, pinned = pinned, auto = false)
    }

    /** Auto-pin friends that are on-air, auto-unpin those that aren't. */
    suspend fun updateAutoPins() = withContext(Dispatchers.Default) {
        val allFriends = friendDao.getAllFriendsSync()
        for (friend in allFriends) {
            if (friend.isOnAir && !friend.pinnedToSidebar) {
                // Auto-pin on-air friend
                friendDao.setPinned(id = friend.id, pinned = true, auto = true)
                Log.d(TAG, "Auto-pinned on-air friend: ${friend.displayName}")
            } else if (!friend.isOnAir && friend.autoPinned && friend.pinnedToSidebar) {
                // Auto-unpin friend that was auto-pinned but is no longer on-air
                friendDao.setPinned(id = friend.id, pinned = false, auto = false)
                Log.d(TAG, "Auto-unpinned inactive friend: ${friend.displayName}")
            }
        }
    }

    // ---------- Input Parsing (mirrors desktop parseFriendInput) ----------

    data class ParsedFriend(val service: String, val username: String)

    /**
     * Parse user input into service + username.
     * Accepts:
     * - Plain username (defaults to Last.fm)
     * - https://www.last.fm/user/{name}
     * - https://listenbrainz.org/user/{name}
     */
    fun parseFriendInput(input: String): ParsedFriend? {
        val trimmed = input.trim()
        if (trimmed.isBlank()) return null

        // Last.fm URL
        val lastFmRegex = Regex("""(?:https?://)?(?:www\.)?last\.fm/user/([^/?#]+)""", RegexOption.IGNORE_CASE)
        lastFmRegex.find(trimmed)?.let { match ->
            return ParsedFriend("lastfm", match.groupValues[1])
        }

        // ListenBrainz URL
        val lbRegex = Regex("""(?:https?://)?listenbrainz\.org/user/([^/?#]+)""", RegexOption.IGNORE_CASE)
        lbRegex.find(trimmed)?.let { match ->
            return ParsedFriend("listenbrainz", match.groupValues[1])
        }

        // Plain username — default to Last.fm
        if (trimmed.contains("/") || trimmed.contains("://")) return null
        return ParsedFriend("lastfm", trimmed)
    }

    // ---------- Add Friend ----------

    /**
     * Add a friend by raw input (username or URL).
     * Validates the user exists, fetches display info, stores locally.
     */
    suspend fun addFriend(input: String): Resource<Friend> {
        val parsed = parseFriendInput(input) ?: return Resource.Error("Invalid username or URL")
        return addParsed(parsed)
    }

    /**
     * Follow [username] on [service] (Listeners' Follow): the same path as
     * [addFriend], with the service given rather than parsed from the input.
     */
    suspend fun follow(service: String, username: String): Resource<Friend> {
        val name = username.trim()
        if (name.isEmpty()) return Resource.Error("Invalid username or URL")
        return addParsed(ParsedFriend(service, name))
    }

    private suspend fun addParsed(parsed: ParsedFriend): Resource<Friend> = withContext(Dispatchers.Default) {
        try {
            val friend = when (parsed.service) {
                "lastfm" -> addLastFmFriend(parsed.username)
                "listenbrainz" -> addListenBrainzFriend(parsed.username)
                else -> return@withContext Resource.Error("Unknown service")
            }

            if (friend != null) {
                // Clear deleted key if re-adding a previously removed friend
                val key = "${friend.service}:${friend.username.lowercase()}"
                settingsStore.removeDeletedFriendKey(key)
                friendDao.upsert(friend)
                // Follow on the service so desktop stays in sync
                followOnService(friend)
                // Fetch initial activity
                refreshFriendActivity(friend)
                // Re-read from DB to get latest cached data
                val updated = friendDao.getFriendById(friend.id) ?: friend
                Resource.Success(updated)
            } else {
                Resource.Error(UiMessages.USER_NOT_FOUND)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The exception's text goes to the log only; people see shared words.
            Log.e(TAG, "Failed to add friend: ${parsed.username}", e)
            Resource.Error(UiMessages.couldntReach(parsed.service))
        }
    }

    private suspend fun addLastFmFriend(username: String): Friend? {
        val response = lastFmClient.getUserInfo(
            user = username,
            apiKey = lastFmApiKey,
        )
        val user = response.user ?: return null

        return Friend(
            id = newFriendId(),
            username = user.name,
            service = "lastfm",
            displayName = user.realname?.takeIf { it.isNotBlank() } ?: user.name,
            avatarUrl = user.image.bestImageUrl(),
            addedAt = currentTimeMillis(),
        )
    }

    private suspend fun addListenBrainzFriend(username: String): Friend? {
        val exists = listenBrainzClient.validateUser(username)
        if (!exists) return null

        return Friend(
            id = newFriendId(),
            username = username,
            service = "listenbrainz",
            displayName = username, // ListenBrainz doesn't provide display names
            addedAt = currentTimeMillis(),
        )
    }

    /** Generate a unique friend ID using shared platform helpers. */
    private fun newFriendId(): String =
        "friend-${currentTimeMillis()}-${randomUUID().take(8)}"

    /**
     * Follow a user on their service so changes propagate to other Parachord clients.
     * ListenBrainz supports follow via API; Last.fm deprecated their add-friend API.
     */
    private suspend fun followOnService(friend: Friend) {
        try {
            when (friend.service) {
                "listenbrainz" -> {
                    val token = settingsStore.getListenBrainzToken() ?: return
                    listenBrainzClient.followUser(friend.username, token)
                    Log.d(TAG, "Followed ${friend.username} on ListenBrainz")
                }
                // Last.fm deprecated user.addFriend — can't follow via API
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to follow ${friend.username} on ${friend.service}", e)
        }
    }

    /**
     * Unfollow a user on their service when removing them from friends.
     * ListenBrainz supports unfollow via API; Last.fm deprecated their friend API.
     */
    private suspend fun unfollowOnService(friend: Friend) {
        try {
            when (friend.service) {
                "listenbrainz" -> {
                    val token = settingsStore.getListenBrainzToken() ?: return
                    listenBrainzClient.unfollowUser(friend.username, token)
                    Log.d(TAG, "Unfollowed ${friend.username} on ListenBrainz")
                }
                // Last.fm deprecated friend management API — can't unfollow via API.
                // The deleted-keys mechanism prevents re-sync instead.
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to unfollow ${friend.username} on ${friend.service}", e)
        }
    }

    // ---------- Sync Friends from Services ----------

    /**
     * Sync friends from Last.fm and ListenBrainz.
     * Pulls the user's friend/following lists from both services and adds
     * any users not already in the local friends DB.
     * This keeps friends in sync across desktop and mobile without a backend.
     *
     * @return number of newly synced friends
     */
    suspend fun syncFriendsFromServices(): Int = withContext(Dispatchers.Default) {
        val existingFriends = friendDao.getAllFriendsSync()
        val existingByKey = existingFriends.associate {
            "${it.service}:${it.username.lowercase()}" to it
        }
        val deletedKeys = settingsStore.getDeletedFriendKeys()
        var synced = 0

        // Sync from Last.fm
        try {
            val lastFmUsername = settingsStore.getLastFmUsername()
            if (lastFmUsername != null) {
                val response = lastFmClient.getUserFriends(
                    user = lastFmUsername,
                    apiKey = lastFmApiKey,
                )
                val friends = response.friends?.user ?: emptyList()
                for (user in friends) {
                    val key = "lastfm:${user.name.lowercase()}"
                    if (key !in existingByKey && key !in deletedKeys) {
                        val entity = Friend(
                            id = newFriendId(),
                            username = user.name,
                            service = "lastfm",
                            displayName = user.realname?.takeIf { it.isNotBlank() } ?: user.name,
                            avatarUrl = user.image.bestImageUrl(),
                            addedAt = currentTimeMillis(),
                        )
                        friendDao.upsert(entity)
                        synced++
                        Log.d(TAG, "Synced Last.fm friend: ${user.name}")
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to sync Last.fm friends", e)
        }

        // Sync from ListenBrainz
        try {
            val lbUsername = settingsStore.getListenBrainzUsername()
            if (lbUsername != null) {
                val following = listenBrainzClient.getUserFollowing(lbUsername)
                for (username in following) {
                    val key = "listenbrainz:${username.lowercase()}"
                    if (key !in existingByKey && key !in deletedKeys) {
                        val entity = Friend(
                            id = newFriendId(),
                            username = username,
                            service = "listenbrainz",
                            displayName = username,
                            addedAt = currentTimeMillis(),
                        )
                        friendDao.upsert(entity)
                        synced++
                        Log.d(TAG, "Synced ListenBrainz following: $username")
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to sync ListenBrainz following", e)
        }

        Log.d(TAG, "Friend sync complete: $synced new friends")
        synced
    }

    // ---------- Refresh Activity ----------

    /**
     * Refresh a friend's "now playing" / most recent track.
     * Updates the cached track in Room. Never throws (but for cancellation):
     * a failed request leaves the cached track as it was.
     */
    suspend fun refreshFriendActivity(friend: Friend) = withContext(Dispatchers.Default) {
        try {
            refreshFriendActivityInCycle(friend)
        } catch (e: LastFmRateLimitedException) {
            // Logged at debug by [refreshFriendActivityInCycle].
        } catch (e: LastFmUnavailableException) {
            // Logged at debug by [refreshFriendActivityInCycle].
        }
    }

    /**
     * [refreshFriendActivity], but a Last.fm rate limit or a refused key (#718)
     * is rethrown so [refreshAllActivity] can skip the cycle's remaining Last.fm
     * friends: every one of those calls would fail the same way. Expected under
     * load (the [LastFmClient] rate-limit gate is doing its job), so logged at
     * debug, not as a stack trace per friend every 2 minutes.
     */
    private suspend fun refreshFriendActivityInCycle(friend: Friend) {
        try {
            refreshActivity(friend, strict = false)
        } catch (e: LastFmRateLimitedException) {
            Log.d(TAG, "Last.fm rate-limited for ${friend.username} (cooldown active) — skipping")
            throw e
        } catch (e: LastFmUnavailableException) {
            Log.d(TAG, "Last.fm unavailable (key refused) for ${friend.username} — skipping")
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Failed to refresh activity for ${friend.username}", e)
        }
    }

    /** The refresh itself; [strict] makes a failed ListenBrainz request throw instead of caching "nothing playing". */
    private suspend fun refreshActivity(friend: Friend, strict: Boolean) {
        when (friend.service) {
            "lastfm" -> refreshLastFmActivity(friend)
            "listenbrainz" -> refreshListenBrainzActivity(friend, strict)
        }
    }

    /**
     * Refresh all friends' activity and update auto-pins.
     * Called periodically (every 2 minutes) by MainViewModel, on iOS root/tab
     * refreshes, and on car/headless warm-up.
     *
     * Guarded by [activityRefreshMutex] and a [ACTIVITY_REFRESH_COOLDOWN_MS]
     * cooldown (bypassed when [force] is true) so concurrent or closely-spaced
     * callers (such as phone launch followed by car connect) don't double
     * Last.fm / ListenBrainz requests.
     *
     * Skips remaining Last.fm friends in the cycle once the rate-limit gate
     * trips or Last.fm refuses the API key (#718) — those calls would all fail
     * the same way, and the noise still accumulates in logcat and wastes a few
     * hundred coroutine launches every cycle. ListenBrainz friends are
     * unaffected (separate API + separate gate) so the loop continues for them.
     */
    suspend fun refreshAllActivity(force: Boolean = false) = withContext(Dispatchers.Default) {
        activityRefreshMutex.withLock {
            val last = lastActivityRefreshMs
            if (!force && last != null && nowMs() - last < ACTIVITY_REFRESH_COOLDOWN_MS) {
                return@withLock
            }
            val allFriends = friendDao.getAllFriendsSync()
            var lastFmStopped = false
            for (friend in allFriends) {
                if (lastFmStopped && friend.service == "lastfm") continue
                try {
                    refreshFriendActivityInCycle(friend)
                } catch (e: LastFmRateLimitedException) {
                    lastFmStopped = true
                    Log.d(TAG, "Last.fm rate-limit tripped; skipping remaining Last.fm friends this cycle")
                } catch (e: LastFmUnavailableException) {
                    lastFmStopped = true
                    Log.d(TAG, "Last.fm unavailable; skipping remaining Last.fm friends this cycle")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to refresh ${friend.username}", e)
                }
            }
            updateAutoPins()
            lastActivityRefreshMs = nowMs()
        }
    }

    /** Write [hides] to the friend only when it changed. */
    private suspend fun recordHidesListening(friend: Friend, hides: Boolean) {
        if (friend.transient || friend.hidesListening == hides) return
        friendDao.setHidesListening(friend.id, hides)
    }

    private suspend fun refreshLastFmActivity(friend: Friend) {
        // Fetch 2 tracks so we can sanity-check the `attr.nowplaying`
        // flag against an actual scrobble timestamp. Last.fm leaves the
        // flag set on the most recent track for hours after the user
        // actually stopped playing — without a backing recent scrobble
        // we'd keep treating them as on-air indefinitely. Two tracks is
        // also cheap (~one extra row in the response).
        val response = try {
            lastFmClient.getUserRecentTracks(
                user = friend.username,
                limit = 2,
                apiKey = lastFmApiKey,
            )
        } catch (e: LastFmHiddenListeningException) {
            // Not a failure: say "Listening hidden" instead of letting the
            // card go quietly stale. The cached track is left as it was.
            recordHidesListening(friend, true)
            return
        }
        recordHidesListening(friend, false)
        val tracks = response.recenttracks?.track.orEmpty()
        val track = tracks.firstOrNull()
        val timestamp = lastFmActivityTimestamp(tracks, currentTimeMillis() / 1000)
        friendDao.updateCachedTrack(
            id = friend.id,
            name = track?.name,
            artist = track?.artist?.name,
            album = track?.album?.name,
            timestamp = timestamp,
            artworkUrl = track?.image?.bestImageUrl(),
            fetchedAt = currentTimeMillis(),
        )
    }

    /**
     * When a Last.fm user last played, from their two most recent rows, in
     * seconds (0 when nothing): now while the now-playing flag is backed by a
     * real scrobble in the last 30 minutes (Last.fm leaves the flag on a row
     * for hours after someone stops), else the latest real scrobble.
     * [Friend.isOnAir] then counts it for 10 minutes. Saved and link-followed
     * friends both use it (#610).
     */
    private fun lastFmActivityTimestamp(tracks: List<com.parachord.shared.api.LfmUserRecentTrack>, nowSec: Long): Long {
        val first = tracks.firstOrNull() ?: return 0L
        // The most recent row with a real scrobble time: the second row when
        // the first is the now-playing entry (no `date`), else the first.
        val latestScrobble = tracks.firstNotNullOfOrNull { it.date?.uts?.toLongOrNull() } ?: 0L
        val nowPlaying = first.attr?.nowplaying == "true"
        val recentScrobble = latestScrobble > 0 && (nowSec - latestScrobble) < 1800
        return if (nowPlaying && recentScrobble) nowSec else latestScrobble
    }

    private suspend fun refreshListenBrainzActivity(friend: Friend, strict: Boolean) {
        val listens = if (strict) listenBrainzClient.getRecentListensOrThrow(friend.username, count = 1)
        else listenBrainzClient.getRecentListens(friend.username, count = 1)
        val listen = listens.firstOrNull()
        friendDao.updateCachedTrack(
            id = friend.id,
            name = listen?.trackName,
            artist = listen?.artistName,
            album = listen?.releaseName,
            timestamp = listen?.listenedAt ?: 0,
            // The listen's own Cover Art Archive cover. No metadata-search
            // fallback here: this runs for every friend every 2 minutes.
            artworkUrl = listen?.artworkUrl,
            fetchedAt = currentTimeMillis(),
        )
    }

    // ---------- Friend History Data ----------

    /** Map ListenBrainz range values to Last.fm period values. */
    private fun periodToLbRange(period: String): String = when (period) {
        "7day" -> "week"
        "1month" -> "month"
        "3month" -> "quarter"
        "6month" -> "half_yearly"
        "12month" -> "year"
        "overall" -> "all_time"
        else -> "month"
    }

    /**
     * What Listeners' Play plays (desktop's `playListenerTopTracks`): the
     * person's 7-day top 10, else their 1-month top 10, as metadata-only
     * tracks that resolve when they play. Empty when they have neither;
     * throws when the service couldn't answer.
     */
    suspend fun listenerTopTracks(service: String, username: String): List<Track> =
        listenerTopTracksWithPeriod(service, username).tracks

    /**
     * [listenerTopTracks] with the period they cover: `7day`, or `1month` when the
     * week was empty (the month's answer, empty or not).
     */
    suspend fun listenerTopTracksWithPeriod(service: String, username: String): ListenerTopTracks = withContext(Dispatchers.Default) {
        val week = topTracksOrThrow(service, username, "7day", LISTENER_TOP_TRACKS)
        val period = if (week.isEmpty()) "1month" else "7day"
        val tracks = week.ifEmpty { topTracksOrThrow(service, username, "1month", LISTENER_TOP_TRACKS) }
        ListenerTopTracks(
            tracks.mapIndexed { position, (title, artist, album) ->
                Track(
                    // The position keeps ids apart when one song is listed twice (a service
                    // can list a song under two credits that normalize alike).
                    id = "friend-$position-${title.hashCode()}-${artist.hashCode()}",
                    title = title,
                    artist = artist,
                    album = album,
                )
            },
            period,
        )
    }

    private suspend fun topTracksOrThrow(service: String, username: String, period: String, limit: Int): List<Triple<String, String, String?>> =
        when (service) {
            "lastfm" -> lastFmClient.getUserTopTracks(user = username, apiKey = lastFmApiKey, period = period, limit = limit)
                .toptracks?.track.orEmpty()
                .map { Triple(it.name, it.artist?.name.orEmpty(), null) }
            "listenbrainz" -> listenBrainzClient.getUserTopRecordingsOrThrow(username, periodToLbRange(period), limit)
                .map { Triple(it.trackName, it.artistName, it.releaseName) }
            else -> throw IllegalArgumentException("No top tracks for $service")
        }.filter { it.first.isNotBlank() && it.second.isNotBlank() }.take(limit)

    fun getFriendTopTracks(username: String, service: String, period: String): Flow<Resource<List<HistoryTrack>>> = flow {
        emit(Resource.Loading)
        try {
            val tracks = when (service) {
                "lastfm" -> {
                    val response = lastFmClient.getUserTopTracks(
                        user = username,
                        period = period,
                        limit = 50,
                        apiKey = lastFmApiKey,
                    )
                    response.toptracks?.track?.mapIndexed { index, track ->
                        HistoryTrack(
                            title = track.name,
                            artist = track.artist?.name ?: "",
                            artworkUrl = track.image.bestImageUrl(),
                            playCount = track.playcount?.toIntOrNull() ?: 0,
                            rank = track.attr?.rank?.toIntOrNull() ?: (index + 1),
                        )
                    } ?: emptyList()
                }
                "listenbrainz" -> {
                    val recordings = listenBrainzClient.getUserTopRecordings(
                        username = username,
                        range = periodToLbRange(period),
                        count = 50,
                    )
                    recordings.mapIndexed { index, rec ->
                        HistoryTrack(
                            title = rec.trackName,
                            artist = rec.artistName,
                            playCount = rec.listenCount,
                            rank = index + 1,
                        )
                    }
                }
                else -> emptyList()
            }
            emit(Resource.Success(tracks))

            // Enrich tracks missing artwork
            if (tracks.any { it.artworkUrl == null }) {
                emit(Resource.Success(metadataService.fillTrackArtwork(tracks)))
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to fetch friend top tracks", e)
            emit(Resource.Error("Failed to load top tracks"))
        }
    }

    fun getFriendTopAlbums(username: String, service: String, period: String): Flow<Resource<List<HistoryAlbum>>> = flow {
        emit(Resource.Loading)
        try {
            val albums = when (service) {
                "lastfm" -> {
                    val response = lastFmClient.getUserTopAlbums(
                        user = username,
                        period = period,
                        limit = 50,
                        apiKey = lastFmApiKey,
                    )
                    response.topalbums?.album?.mapIndexed { index, album ->
                        HistoryAlbum(
                            name = album.name,
                            artist = album.artist?.name ?: "",
                            artworkUrl = album.image.bestImageUrl(),
                            playCount = album.playcount?.toIntOrNull() ?: 0,
                            rank = album.attr?.rank?.toIntOrNull() ?: (index + 1),
                        )
                    } ?: emptyList()
                }
                "listenbrainz" -> {
                    val releases = listenBrainzClient.getUserTopReleases(
                        username = username,
                        range = periodToLbRange(period),
                        count = 50,
                    )
                    releases.mapIndexed { index, rel ->
                        HistoryAlbum(
                            name = rel.releaseName,
                            artist = rel.artistName,
                            playCount = rel.listenCount,
                            artworkUrl = rel.artworkUrl,
                            rank = index + 1,
                        )
                    }
                }
                else -> emptyList()
            }
            emit(Resource.Success(albums))

            // Albums the payload gave no cover (a ListenBrainz release with no
            // Cover Art Archive image, a Last.fm album with a blank image)
            if (albums.any { it.artworkUrl == null }) {
                emit(Resource.Success(metadataService.fillAlbumArtwork(albums)))
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to fetch friend top albums", e)
            emit(Resource.Error("Failed to load top albums"))
        }
    }

    fun getFriendTopArtists(username: String, service: String, period: String): Flow<Resource<List<HistoryArtist>>> = flow {
        emit(Resource.Loading)
        try {
            val artists = when (service) {
                "lastfm" -> {
                    val response = lastFmClient.getUserTopArtists(
                        user = username,
                        period = period,
                        limit = 50,
                        apiKey = lastFmApiKey,
                    )
                    response.topartists?.artist?.mapIndexed { index, artist ->
                        HistoryArtist(
                            name = artist.name,
                            imageUrl = artist.image.bestImageUrl(),
                            playCount = artist.playcount?.toIntOrNull() ?: 0,
                            rank = artist.attr?.rank?.toIntOrNull() ?: (index + 1),
                        )
                    } ?: emptyList()
                }
                "listenbrainz" -> {
                    val lbArtists = listenBrainzClient.getUserTopArtists(
                        username = username,
                        range = periodToLbRange(period),
                        count = 50,
                    )
                    lbArtists.mapIndexed { index, artist ->
                        HistoryArtist(
                            name = artist.name,
                            playCount = artist.listenCount,
                            rank = index + 1,
                        )
                    }
                }
                else -> emptyList()
            }
            emit(Resource.Success(artists))

            // Enrich artists missing images (Last.fm deprecated images in 2020)
            val artistsNeedingImages = artists.filter { it.imageUrl == null }
            if (artistsNeedingImages.isNotEmpty()) {
                val enriched = enrichArtistImages(artists)
                emit(Resource.Success(enriched))
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to fetch friend top artists", e)
            emit(Resource.Error("Failed to load top artists"))
        }
    }

    fun getFriendRecentTracks(
        username: String,
        service: String,
        /** Told whether the Last.fm profile hides its listening, for a friend with no saved row to record it on. */
        onHidesListening: ((Boolean) -> Unit)? = null,
    ): Flow<Resource<List<RecentTrack>>> = flow {
        emit(Resource.Loading)
        try {
            val tracks = when (service) {
                "lastfm" -> {
                    val stored = friendDao.findByServiceAndUsername("lastfm", username)
                    val response = try {
                        lastFmClient.getUserRecentTracks(
                            user = username,
                            limit = 50,
                            apiKey = lastFmApiKey,
                        )
                    } catch (e: LastFmHiddenListeningException) {
                        // The Recent tab says the profile hides its listening
                        // (from the friend's flag); the other tabs still load.
                        stored?.let { recordHidesListening(it, true) }
                        onHidesListening?.invoke(true)
                        emit(Resource.Success(emptyList()))
                        return@flow
                    }
                    stored?.let { recordHidesListening(it, false) }
                    onHidesListening?.invoke(false)
                    response.recenttracks?.track?.map { track ->
                        RecentTrack(
                            title = track.name,
                            artist = track.artist?.name ?: "",
                            album = track.album?.name,
                            artworkUrl = track.image.bestImageUrl(),
                            timestamp = track.date?.uts?.toLongOrNull() ?: 0,
                            source = "Last.fm",
                            nowPlaying = track.attr?.nowplaying == "true",
                        )
                    } ?: emptyList()
                }
                "listenbrainz" -> {
                    val listens = listenBrainzClient.getRecentListens(username, count = 50)
                    listens.map { listen ->
                        RecentTrack(
                            title = listen.trackName,
                            artist = listen.artistName,
                            album = listen.releaseName,
                            artworkUrl = listen.artworkUrl,
                            timestamp = listen.listenedAt,
                            source = "ListenBrainz",
                        )
                    }
                }
                else -> emptyList()
            }
            emit(Resource.Success(tracks))
        } catch (e: Exception) {
            Log.e(TAG, "Failed to fetch friend recent tracks", e)
            emit(Resource.Error("Failed to load recent tracks"))
        }
    }

    // ---------- Artwork Enrichment ----------
    //
    // `synchronized(map) { ... }` is JVM-only — replaced with `Mutex` for KMP.
    // Lock scope is just the put-or-get window, so contention is negligible
    // compared to the network call itself.

    private suspend fun enrichArtistImages(artists: List<HistoryArtist>): List<HistoryArtist> = coroutineScope {
        val imageCache = mutableMapOf<String, String>()
        val cacheMutex = Mutex()
        // getArtistImage, NOT getArtistInfo — see HistoryRepository: the full
        // cascade fans out to every provider in parallel, so a 15-wide batch
        // burst the device DNS resolver for a result whose only field used
        // here is imageUrl. The image path is serial and cached.
        artists.filter { it.imageUrl == null }.take(15).map { artist ->
            async {
                try {
                    val imageUrl = metadataService.getArtistImage(artist.name)
                    if (imageUrl != null) {
                        cacheMutex.withLock { imageCache[artist.name.lowercase()] = imageUrl }
                    }
                } catch (_: Exception) { /* skip */ }
            }
        }.awaitAll()

        artists.map { artist ->
            if (artist.imageUrl != null) return@map artist
            val enrichedUrl = imageCache[artist.name.lowercase()]
            if (enrichedUrl != null) artist.copy(imageUrl = enrichedUrl) else artist
        }
    }
}


private const val UNSAVED_PREFIX = "transient:"

/** The id of a friend who isn't followed: `transient:<service>:<username>`. */
fun unsavedFriendId(service: String, username: String): String = "$UNSAVED_PREFIX$service:$username"

/** Splits an [unsavedFriendId] into (service, username); the username may hold `:`. Null if not one. */
fun parseUnsavedFriendId(id: String): Pair<String, String>? {
    if (!id.startsWith(UNSAVED_PREFIX)) return null
    val rest = id.removePrefix(UNSAVED_PREFIX)
    val cut = rest.indexOf(':')
    if (cut <= 0 || cut == rest.length - 1) return null
    return rest.substring(0, cut) to rest.substring(cut + 1)
}

/** The rule behind [FriendsRepository.profileFriend], over what was read. */
fun chooseProfileFriend(id: String, savedById: Friend?, allSaved: List<Friend>): Friend? {
    if (savedById != null) return savedById
    val (service, username) = parseUnsavedFriendId(id) ?: return null
    allSaved.firstOrNull { it.service == service && it.username.equals(username, ignoreCase = true) }?.let { return it }
    return Friend(
        id = unsavedFriendId(service, username),
        username = username,
        service = service,
        displayName = username,
        addedAt = currentTimeMillis(),
        transient = true,
    )
}

/**
 * A friend's recent listens as metadata-only tracks: the first answer of
 * [FriendsRepository.getFriendRecentTracks] (not its Loading), none on an error.
 * Shared so both cars read it the same way.
 */
suspend fun firstRecentTracks(
    repository: FriendsRepository,
    friend: com.parachord.shared.model.Friend,
): List<com.parachord.shared.model.Track> =
    when (val r = repository.getFriendRecentTracks(friend.username, friend.service)
        .first { it !is Resource.Loading }) {
        is Resource.Success -> r.data.mapIndexed { i, t -> t.toTrack(i) }
        else -> emptyList()
    }

/** A person's top tracks and the period they cover (a `HISTORY_PERIODS` key: `7day` or `1month`). */
data class ListenerTopTracks(val tracks: List<Track>, val period: String)
