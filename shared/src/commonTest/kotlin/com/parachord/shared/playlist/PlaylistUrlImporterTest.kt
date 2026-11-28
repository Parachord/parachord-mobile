package com.parachord.shared.playlist

import com.parachord.shared.api.AppleMusicClient
import com.parachord.shared.api.SpotifyClient
import com.parachord.shared.api.auth.AuthCredential
import com.parachord.shared.api.auth.AuthRealm
import com.parachord.shared.api.auth.AuthTokenProvider
import com.parachord.shared.api.auth.OAuthTokenRefresher
import com.parachord.shared.api.installSharedPlugins
import com.parachord.shared.config.AppConfig
import com.parachord.shared.deeplink.ProviderPlaylistResolver
import com.parachord.shared.model.Playlist
import com.parachord.shared.model.Track
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Playlist import from a link goes through the resolvers, on both apps: native
 * Spotify and Apple Music, then the plugin that claims the URL, else hosted XSPF.
 */
class PlaylistUrlImporterTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val appConfig = AppConfig(
        userAgent = "Parachord/test (Android; https://parachord.com)",
        isDebug = false,
    )
    private val auth = object : AuthTokenProvider {
        override suspend fun tokenFor(realm: AuthRealm): AuthCredential? =
            if (realm == AuthRealm.Spotify) AuthCredential.BearerToken("t") else null
        override suspend fun invalidate(realm: AuthRealm) {}
    }
    private val refresher = object : OAuthTokenRefresher {
        override suspend fun refresh(realm: AuthRealm): AuthCredential.BearerToken? = null
    }

    private val spotifyPlaylist = """{"id":"P1","name":"Road Trip","images":[{"url":"https://i/cover.jpg","width":640,"height":640}]}"""
    private val spotifyTracks = """{"items":[{"track":{"id":"T1","name":"Song One","artists":[{"name":"Artist A"}],
        "album":{"id":"AL1","name":"Album A","images":[{"url":"https://i/a.jpg","width":300,"height":300}]},"duration_ms":201000}}],"next":null}"""
    private val applePlaylist = """{"data":[{"id":"pl.abc","attributes":{"name":"AM Mix","artwork":{"url":"https://am/{w}x{h}.jpg"}},
        "relationships":{"tracks":{"data":[{"id":"111","attributes":{"name":"Apple Song","artistName":"Artist B","albumName":"Album B","durationInMillis":180000}}]}}}]}"""
    private val xspf = """<?xml version="1.0"?><playlist version="1" xmlns="http://xspf.org/ns/0/"><title>Hosted</title>
        <trackList><track><title>X</title><creator>Y</creator></track></trackList></playlist>"""

    private val saved = mutableListOf<Pair<Playlist, List<Track>>>()
    private val hostedImports = mutableListOf<String>()
    private val hostedModes = mutableListOf<Boolean?>()
    private val storedLinks = mutableMapOf<String, String>()
    private val replaced = mutableListOf<Pair<String, List<Track>>>()
    private var spotifyConnected = true

    private fun importer(
        pluginLookup: (suspend (String) -> String?)? = null,
        claimingPlugin: suspend (String) -> String? = { null },
    ): PlaylistUrlImporter {
        val http = HttpClient(MockEngine { req ->
            val url = req.url.toString()
            val body = when {
                url.contains("api.spotify.com/v1/playlists/P1/tracks") -> spotifyTracks
                url.contains("api.spotify.com/v1/playlists/P1") -> spotifyPlaylist
                url.contains("api.music.apple.com/v1/catalog/us/playlists/pl.abc") -> applePlaylist
                else -> return@MockEngine respond("", HttpStatusCode.NotFound)
            }
            respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }) { installSharedPlugins(json, appConfig, auth, refresher) }
        return PlaylistUrlImporter(
            providerPlaylists = ProviderPlaylistResolver(
                spotifyClient = SpotifyClient(http, auth),
                appleMusicClient = AppleMusicClient(http),
                httpClient = http,
                appleMusicDeveloperToken = "dev",
                spotifyAccessToken = { if (spotifyConnected) "t" else null },
                pluginLookupPlaylistJson = pluginLookup,
            ),
            importHostedXspf = { u, auto ->
                hostedImports.add(u)
                hostedModes.add(auto)
                XspfImportResult("hosted-xspf-1", "Hosted", 1)
            },
            createPlaylist = { p, t -> saved.add(p to t) },
            findPlaylist = { id -> saved.firstOrNull { it.first.id == id }?.first },
            playlistLookupPluginName = claimingPlugin,
            replaceTracks = { id, t, sig ->
                replaced.add(id to t)
                val i = saved.indexOfFirst { it.first.id == id }
                saved[i] = saved[i].first.copy(sourceContentHash = sig, trackCount = t.size) to t
            },
            findLinkImport = { url, key ->
                saved.map { it.first }.firstOrNull { it.sourceUrl == url || it.id.endsWith("-$key") }
            },
            storeSourceUrl = { id, url -> storedLinks[id] = url },
        )
    }

    @Test fun `a service link keeps its link and the person's choice — and is then already imported`() = runTest {
        val imp = importer()
        assertTrue(!imp.isImported("https://open.spotify.com/playlist/P1"))
        imp.importFromUrl("https://open.spotify.com/playlist/P1", autoUpdate = true)
        val p = saved.single().first
        assertEquals("https://open.spotify.com/playlist/P1", p.sourceUrl)
        assertEquals(true, p.autoUpdate)
        assertTrue(isServiceLinkPlaylist(p))
        assertTrue(!isHostedXspf(p))
        // The same playlist shared again with a tracking parameter.
        assertTrue(imp.isImported("https://open.spotify.com/playlist/P1?si=xyz"))
    }

    @Test fun `a recommended playlist saves kept updated with the card's cover — and is found under its old key too`() = runTest {
        val imp = importer()
        val r = imp.importFromUrl("https://open.spotify.com/playlist/P1", savedKey = "rec-spotify-P1", autoUpdate = true, coverArt = "https://img/card.jpg")
        val p = saved.single().first
        assertEquals("spotify-import-rec-spotify-P1", r.playlistId)
        assertEquals("https://img/card.jpg", p.artworkUrl)
        assertEquals(true, p.autoUpdate)
        assertEquals(PlaylistUpdateMode.AUTO, playlistUpdateMode(p))
        // A copy saved under the key before links were stored is still found by it.
        saved[0] = p.copy(sourceUrl = null) to saved[0].second
        assertNull(imp.findImported("https://open.spotify.com/playlist/P1"))
        assertEquals(r.playlistId, imp.findImported("https://open.spotify.com/playlist/P1", savedKey = "rec-spotify-P1")?.id)
    }

        @Test fun `the answer reaches a hosted XSPF import`() = runTest {
        importer(pluginLookup = { null }).importFromUrl("https://example.com/list.xspf", autoUpdate = false)
        assertEquals(listOf<Boolean?>(false), hostedModes)
    }

    @Test fun `a new link asks — an imported one doesn't unless an external link asked for it`() = runTest {
        val imp = importer(claimingPlugin = { u -> if ("spotify" in u) "Spotify" else null })
        val ask = imp.importQuestion("https://open.spotify.com/playlist/P1", confirmsExternalLink = false)!!
        assertEquals(PlaylistUpdateCopy.DESCRIPTION, ask.description)
        assertEquals(
            "Checks Spotify every hour. Changes there replace this copy, including edits you make here.",
            ask.options.first().hint,
        )
        imp.importFromUrl("https://open.spotify.com/playlist/P1", autoUpdate = false)
        assertNull(imp.importQuestion("https://open.spotify.com/playlist/P1", confirmsExternalLink = false))
        val confirm = imp.importQuestion("https://open.spotify.com/playlist/P1", confirmsExternalLink = true)!!
        assertTrue(confirm.options.isEmpty())
        assertEquals("An external link wants to import a playlist from:\n\nopen.spotify.com/playlist/P1", confirm.description)
    }

    @Test fun `refreshing a service link replaces its tracks only when the link changed`() = runTest {
        var tracks = """[{"title":"A","artist":"X"}]"""
        val imp = importer(pluginLookup = { """{"resolverId":"amazonmusic","playlist":{"name":"Mix","tracks":$tracks}}""" })
        imp.importFromUrl("https://music.amazon.com/playlists/B1", autoUpdate = true)
        assertTrue(!imp.refreshServiceLink(saved.single().first))
        tracks = """[{"title":"A","artist":"X"},{"title":"C","artist":"Z"}]"""
        assertTrue(imp.refreshServiceLink(saved.single().first))
        assertEquals(2, saved.single().second.size)
    }

    @Test fun `a link a plugin claims but can't load is an error — never an XSPF fetch`() = runTest {
        val imp = importer(
            pluginLookup = { null },
            claimingPlugin = { u -> if ("music.amazon.com" in u) "Amazon Music" else null },
        )
        val e = assertFailsWith<PlaylistLookupFailedException> {
            imp.importFromUrl("https://music.amazon.com/playlists/B00JFGDTJY")
        }
        assertEquals("Couldn’t load that playlist from Amazon Music. Try again.", e.message)
        assertTrue(hostedImports.isEmpty())
        assertTrue(saved.isEmpty())
    }

    @Test fun `a link no plugin claims still imports as hosted XSPF`() = runTest {
        importer(pluginLookup = { null }, claimingPlugin = { null }).importFromUrl("https://example.com/list.xspf")
        assertEquals(listOf("https://example.com/list.xspf"), hostedImports)
    }

    @Test fun `a saved key imports once — a second save finds the first playlist`() = runTest {
        val imp = importer()
        val first = imp.importFromUrl("https://open.spotify.com/playlist/P1", savedKey = "rec-spotify-P1")
        assertEquals("spotify-import-rec-spotify-P1", first.playlistId)
        val again = imp.importFromUrl("https://open.spotify.com/playlist/P1", savedKey = "rec-spotify-P1")
        assertEquals(first.playlistId, again.playlistId)
        assertEquals(first.trackCount, again.trackCount)
        assertEquals(1, saved.size)
        // Without a key the link is the key: a second import of it is the same playlist.
        val other = imp.importFromUrl("https://open.spotify.com/playlist/P1")
        assertTrue(other.playlistId != first.playlistId)
        assertEquals(2, saved.size)
        val otherAgain = imp.importFromUrl("https://open.spotify.com/playlist/P1?si=abc")
        assertEquals(other.playlistId, otherAgain.playlistId)
        assertEquals(2, saved.size)
    }

    @Test fun `a re-import keeps the copy when the link didn't change — and follows it when it did`() = runTest {
        var tracks = """[{"title":"A","artist":"X"},{"title":"B","artist":"Y"}]"""
        val imp = importer(pluginLookup = { """{"resolverId":"amazonmusic","playlist":{"name":"Mix","tracks":$tracks}}""" })
        val first = imp.importFromUrl("https://music.amazon.com/playlists/B1")
        assertTrue(first.playlistId.startsWith("amazonmusic-import-link-"))
        assertEquals(2, first.trackCount)
        imp.importFromUrl("https://music.amazon.com/playlists/B1")
        assertEquals(1, saved.size)
        assertTrue(replaced.isEmpty())
        tracks = """[{"title":"A","artist":"X"},{"title":"C","artist":"Z"},{"title":"D","artist":"W"}]"""
        val again = imp.importFromUrl("https://music.amazon.com/playlists/B1")
        assertEquals(first.playlistId, again.playlistId)
        assertEquals(3, again.trackCount)
        assertEquals(1, saved.size)
        assertEquals(listOf("C", "D"), replaced.single().second.drop(1).map { it.title })
    }

    @Test fun `a Spotify playlist imports with its Spotify ids`() = runTest {
        val r = importer().importFromUrl("https://open.spotify.com/playlist/P1?si=x")
        assertTrue(r.playlistId.startsWith("spotify-import-"))
        val (playlist, tracks) = saved.single()
        assertEquals("Road Trip", playlist.name)
        assertEquals("https://i/cover.jpg", playlist.artworkUrl)
        // Its link is kept, without the share-tracking parameter (#689); not asked, it stays a snapshot.
        assertEquals("https://open.spotify.com/playlist/P1", playlist.sourceUrl)
        assertEquals(PlaylistUpdateMode.SNAPSHOT, playlistUpdateMode(playlist))
        val t = tracks.single()
        assertEquals("spotify:T1", t.id)
        assertEquals("spotify", t.resolver)
        assertEquals("spotify:track:T1", t.spotifyUri)
        assertEquals("AL1", t.albumId)
        assertEquals(201000L, t.duration)
        assertTrue(hostedImports.isEmpty())
    }

    @Test fun `a spotify playlist URI is read as its web link`() = runTest {
        importer().importFromUrl("spotify:playlist:P1")
        assertEquals("Road Trip", saved.single().first.name)
    }

    @Test fun `an Apple Music playlist imports with its catalog ids`() = runTest {
        val r = importer().importFromUrl("https://music.apple.com/us/playlist/am-mix/pl.abc")
        assertTrue(r.playlistId.startsWith("applemusic-import-"))
        val t = saved.single().second.single()
        assertEquals("applemusic:111", t.id)
        assertEquals("applemusic", t.resolver)
        assertEquals("111", t.appleMusicId)
        assertEquals(180000L, t.duration)
    }

    @Test fun `a playlist a plugin claims imports through the plugin`() = runTest {
        val lookup: suspend (String) -> String? = { url ->
            if ("soundcloud.com" in url) {
                """{"resolverId":"soundcloud","playlist":{"name":"SC Set","tracks":[{"title":"Cloud","artist":"Artist C"}]}}"""
            } else null
        }
        val r = importer(lookup).importFromUrl("https://soundcloud.com/someone/sets/a-set")
        assertTrue(r.playlistId.startsWith("soundcloud-import-"))
        val (playlist, tracks) = saved.single()
        assertEquals("SC Set", playlist.name)
        assertEquals("Cloud", tracks.single().title)
        assertNull(tracks.single().resolver) // metadata only: resolves when it plays
        assertTrue(hostedImports.isEmpty())
    }

    @Test fun `an Achordion playlist imports as its hosted XSPF`() = runTest {
        importer().importFromUrl("https://achordion.xyz/playlist/0b3f2c6e-1234-4abc-9def-0123456789ab")
        assertEquals(1, hostedImports.size)
        assertTrue(hostedImports.single().contains("achordion.xyz"))
        assertTrue(saved.isEmpty())
    }

    @Test fun `a link no service claims imports as a hosted XSPF`() = runTest {
        importer { null }.importFromUrl("https://example.com/list.xspf")
        assertEquals(listOf("https://example.com/list.xspf"), hostedImports)
        assertTrue(saved.isEmpty())
    }

    @Test fun `a recognised playlist that fails to load throws`() = runTest {
        assertFailsWith<IllegalStateException> {
            importer().importFromUrl("https://music.apple.com/us/playlist/gone/pl.missing")
        }
        assertTrue(saved.isEmpty())
        assertTrue(hostedImports.isEmpty())
    }

    @Test fun `normalizePlaylistUrl turns a playlist URI into its link`() {
        assertEquals("https://open.spotify.com/playlist/ABC", normalizePlaylistUrl(" spotify:playlist:ABC "))
        assertEquals("https://x.y/z", normalizePlaylistUrl("https://x.y/z"))
    }

    // The XSPF document itself isn't parsed here; HostedXspfService does that.
    @Suppress("unused") private val keepXspf = xspf
}
