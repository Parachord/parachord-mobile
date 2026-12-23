package com.parachord.shared.plugin

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import platform.Foundation.NSBundle
import platform.Foundation.NSData
import platform.Foundation.NSString
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.create
import platform.Foundation.dataWithContentsOfFile
import platform.JavaScriptCore.JSContext
import platform.JavaScriptCore.JSValue

/**
 * iOS [JsRuntime] implementation backed by JavaScriptCore (JSC) — the
 * same `.axe` plugin host as desktop (Electron) and Android (WebView).
 *
 * ## The cross-platform plugin host
 *
 * Where Android needs a headless WebView (its standalone JSC binding
 * isn't usable without one), iOS uses JSC directly. A `JSContext` IS the
 * runtime. [initialize] reproduces what Android's `bootstrap.html` +
 * `JsBridge` do:
 *   1. Create the JSContext, alias `window = globalThis` (JSC has no
 *      `window`; `.axe` plugins + resolver-loader.js assume browser-style
 *      globals).
 *   2. Let Swift attach a `NativeBridge` object (log / fetchAsync /
 *      storageGet / storageSet) — Kotlin/Native's JSC bindings can't
 *      attach JS callables, so the platform side provides it via
 *      [nativeBridgeInstaller].
 *   3. Run the bootstrap polyfills ([BOOTSTRAP_JS]) — console / fetch /
 *      createPluginStorage / nativeStorage / a minimal Headers shim,
 *      all backed by `NativeBridge`. Byte-compatible with Android's
 *      bootstrap so the SAME `.axe` files run unmodified.
 *   4. Load the bundled `resolver-loader.js` (unchanged from desktop)
 *      and instantiate `window.__resolverLoader = new ResolverLoader({ host })` with the
 *      plug-in host supplier (the block between the `plugin-host-supplier` markers).
 *
 * After init, `PluginManager` (shared, common to all platforms) loads
 * the `.axe` files into the resolver-loader and drives resolve / search.
 *
 * ## Without a NativeBridge installer
 *
 * If [nativeBridgeInstaller] is null, [initialize] only stands up a bare
 * JSContext (no polyfills, no resolver-loader). That's the smoke-test
 * path used by `IosSmokeTest` — it attaches its own ad-hoc polyfills
 * after the fact. The full plugin host is the installer-present path,
 * wired by `IosContainer`.
 */
@OptIn(ExperimentalForeignApi::class)
class IosJsRuntime : JsRuntime {

    /**
     * Swift hook to attach the `NativeBridge` JS object to the context
     * BEFORE the bootstrap polyfills run (they reference `NativeBridge`).
     * Set by `IosContainer`'s Swift caller. When null, [initialize] does
     * the bare-context path only.
     */
    var nativeBridgeInstaller: ((JSContext) -> Unit)? = null

    private val _ready = MutableStateFlow(false)
    override val ready: StateFlow<Boolean> = _ready.asStateFlow()

    private var context: JSContext? = null

    /** Exposed for Swift-side ad-hoc polyfill injection (smoke tests). */
    val nativeContext: JSContext? get() = context

    override suspend fun initialize() {
        if (context != null) return
        val ctx = JSContext()
        ctx.setExceptionHandler { _, exception ->
            println("[IosJsRuntime] uncaught JS exception: ${exception?.toString() ?: "<unknown>"}")
        }
        ctx.evaluateScript("if (typeof window === 'undefined') { globalThis.window = globalThis; }")
        // JSC has no URL / URLSearchParams; plug-ins written for Electron and
        // WebView use them (amazonmusic.axe's page checks, #781).
        ctx.evaluateScript(JsUrlPolyfill.SCRIPT)
        context = ctx

        val installer = nativeBridgeInstaller
        if (installer != null) {
            // Full plugin-host bootstrap.
            installer(ctx)                       // Swift attaches NativeBridge
            ctx.evaluateScript(BOOTSTRAP_JS)     // console/fetch/storage polyfills
            val loaderJs = readBundledResource("resolver-loader", "js")
            if (loaderJs != null) {
                ctx.evaluateScript(loaderJs)
                ctx.evaluateScript(
                    "if (typeof ResolverLoader !== 'undefined') { window.__resolverLoader = new ResolverLoader({ host: window.__parachordHostSupplier }); }"
                )
            } else {
                println("[IosJsRuntime] resolver-loader.js not found in bundle — plugin host disabled")
            }
        }
        _ready.value = true
    }

    override suspend fun evaluate(script: String): String? {
        val ctx = context ?: return null
        val result: JSValue? = ctx.evaluateScript(script)
        if (result == null || result.isUndefined || result.isNull) return null
        return result.toString()
    }

    override fun teardown() {
        context = null
        _ready.value = false
    }

    /** Read a bundled resource file as a UTF-8 string. */
    private fun readBundledResource(name: String, ext: String): String? {
        val path = NSBundle.mainBundle.pathForResource(name, ext) ?: return null
        val data: NSData = NSData.dataWithContentsOfFile(path) ?: return null
        @Suppress("CAST_NEVER_SUCCEEDS")
        return NSString.create(data = data, encoding = NSUTF8StringEncoding) as? String
    }

    private companion object {
        /**
         * Bootstrap polyfills mirroring Android's `bootstrap.html` so the
         * same `.axe` plugins run unmodified. `NativeBridge` (log /
         * fetchAsync / storageGet / storageSet) is attached from Swift
         * before this runs.
         *
         * `Headers` is shimmed minimally — JSC has no DOM. (Plugins that
         * need `DOMParser`, e.g. bandcamp, still can't run on JSC; that's
         * a documented limitation, not something this bootstrap fixes.)
         */
        val BOOTSTRAP_JS = """
            (function() {
                if (typeof window === 'undefined') { globalThis.window = globalThis; }

                // atob / btoa — JSC (unlike WebView / Node) has no base64
                // globals, but PluginManager decodes each .axe via
                // `JSON.parse(atob(b64))`. Pure-JS Latin-1 implementations,
                // matching the WebView behavior the plugins were written
                // against.
                var __b64 = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/';
                if (typeof atob === 'undefined') {
                    window.atob = function(input) {
                        var str = String(input).replace(/=+${'$'}/, '');
                        var output = '';
                        for (var bc = 0, bs = 0, buffer, i = 0; (buffer = str.charAt(i++)); ) {
                            buffer = __b64.indexOf(buffer);
                            if (buffer === -1) continue;
                            bs = bc % 4 ? bs * 64 + buffer : buffer;
                            if (bc++ % 4) {
                                output += String.fromCharCode(255 & (bs >> ((-2 * bc) & 6)));
                            }
                        }
                        return output;
                    };
                }
                if (typeof btoa === 'undefined') {
                    window.btoa = function(input) {
                        var str = String(input);
                        var output = '';
                        for (var block = 0, charCode, i = 0, map = __b64;
                             str.charAt(i | 0) || (map = '=', i % 1);
                             output += map.charAt(63 & (block >> (8 - (i % 1) * 8)))) {
                            charCode = str.charCodeAt(i += 3 / 4);
                            if (charCode > 0xFF) throw new Error('btoa: char out of range');
                            block = (block << 8) | charCode;
                        }
                        return output;
                    };
                }

                // console → NativeBridge.log
                window.console = {
                    log:   function() { NativeBridge.log('debug', Array.prototype.slice.call(arguments).map(String).join(' ')); },
                    info:  function() { NativeBridge.log('info',  Array.prototype.slice.call(arguments).map(String).join(' ')); },
                    warn:  function() { NativeBridge.log('warn',  Array.prototype.slice.call(arguments).map(String).join(' ')); },
                    error: function() { NativeBridge.log('error', Array.prototype.slice.call(arguments).map(String).join(' ')); },
                    debug: function() { NativeBridge.log('debug', Array.prototype.slice.call(arguments).map(String).join(' ')); }
                };

                // Minimal Headers shim (JSC has no DOM Headers).
                if (typeof Headers === 'undefined') {
                    window.Headers = function() { this._h = {}; };
                    window.Headers.prototype.get = function(k) { return this._h[String(k).toLowerCase()] || null; };
                    window.Headers.prototype.set = function(k, v) { this._h[String(k).toLowerCase()] = v; };
                }

                // setTimeout / clearTimeout: JSC has no timers. listenbrainz.axe
                // waits between retries with setTimeout (getRecommendations,
                // #606); without one a 429 or 503 became a ReferenceError.
                // NativeBridge.setTimeout (Swift) calls __timerFire(id) on the
                // context's thread once the delay has passed.
                if (typeof setTimeout === 'undefined' && typeof NativeBridge.setTimeout === 'function') {
                    window.__timers = {};
                    var __timerIdCounter = 0;
                    window.setTimeout = function(fn, ms) {
                        var id = ++__timerIdCounter;
                        var args = Array.prototype.slice.call(arguments, 2);
                        window.__timers[id] = function() { if (typeof fn === 'function') fn.apply(null, args); };
                        NativeBridge.setTimeout(id, Number(ms) || 0);
                        return id;
                    };
                    window.clearTimeout = function(id) { delete window.__timers[id]; };
                    window.__timerFire = function(id) {
                        var fire = window.__timers[id];
                        if (fire) { delete window.__timers[id]; fire(); }
                    };
                }

                // async fetch → NativeBridge.fetchAsync / fetchAsyncWithProfile, resolved via __fetchCallbacks
                window.__fetchCallbacks = {};
                var __fetchIdCounter = 0;
                function __makeFetch(defaultProfile) {
                    return function(url, options) {
                        options = options || {};
                        var method = (options.method || 'GET').toUpperCase();
                        var headers = JSON.stringify(options.headers || {});
                        var body = typeof options.body === 'string' ? options.body
                                 : options.body ? JSON.stringify(options.body) : '';
                        var profile = options.timeoutProfile === 'fast' ? 'fast'
                                    : options.timeoutProfile === 'long' ? 'long'
                                    : defaultProfile;
                        var callbackId = 'fetch_' + (++__fetchIdCounter);
                        return new Promise(function(resolve, reject) {
                            window.__fetchCallbacks[callbackId] = function(envelopeStr) {
                                delete window.__fetchCallbacks[callbackId];
                                try {
                                    var parsed = JSON.parse(envelopeStr);
                                    var responseBody = parsed.body || '';
                                    resolve({
                                        ok: parsed.ok,
                                        status: parsed.status,
                                        statusText: parsed.ok ? 'OK' : 'Error',
                                        text: function() { return Promise.resolve(responseBody); },
                                        json: function() {
                                            try { return Promise.resolve(JSON.parse(responseBody)); }
                                            catch (e) { return Promise.reject(new Error('Invalid JSON')); }
                                        },
                                        headers: new Headers()
                                    });
                                } catch (e) {
                                    reject(new Error('Failed to parse fetch response: ' + e.message));
                                }
                            };
                            try {
                                if (profile === 'fast' && typeof NativeBridge.fetchAsyncWithProfile === 'function') {
                                    NativeBridge.fetchAsyncWithProfile(callbackId, url, method, headers, body, 'fast');
                                } else {
                                    NativeBridge.fetchAsync(callbackId, url, method, headers, body);
                                }
                            } catch (e) {
                                delete window.__fetchCallbacks[callbackId];
                                reject(e);
                            }
                        });
                    };
                }
                window.fetch = __makeFetch('long');
                window.__parachordFetchFast = __makeFetch('fast');
                window.nativeFetch = window.fetch;

                // iTunesRateLimiter — applemusic.axe calls
                // `window.iTunesRateLimiter.fetch(url)` for its no-auth iTunes
                // Search lookups. The desktop/Android hosts provide this global;
                // it is NOT defined in any .axe or resolver-loader.js. On Android
                // it never surfaced because the NATIVE applemusic resolver runs
                // (native-first), so the .axe resolve() is never invoked. iOS is
                // .axe-only, so the plugin host must supply it. Passthrough —
                // request throttling is handled a layer up by
                // IosTrackResolverCache's concurrency cap.
                window.iTunesRateLimiter = {
                    fetch: function(url, options) {
                        var fetcher = typeof window.__parachordFetchFast === 'function'
                            ? window.__parachordFetchFast
                            : window.fetch;
                        return fetcher(url, options);
                    }
                };

                // Storage — scoped per-plugin via createPluginStorage; the
                // native side enforces the plugin.* / parachord.* allowlist.
                window.createPluginStorage = function(pluginId) {
                    var prefix = 'plugin.' + pluginId + '.';
                    return {
                        get: function(key) { return NativeBridge.storageGet(prefix + key); },
                        set: function(key, value) { NativeBridge.storageSet(prefix + key, value); }
                    };
                };
                window.nativeStorage = {
                    get: function(key) { return NativeBridge.storageGet('plugin._global.' + key); },
                    set: function(key, value) { NativeBridge.storageSet('plugin._global.' + key, value); }
                };

                // ── Scrobble-telemetry plugin registry ───────────────────────
                // Ported from Android's bootstrap.html (the iOS JSC bootstrap had
                // only the console/fetch/storage polyfills). playbackTelemetry
                // plugins (achordion) self-register here in their init(); without
                // this, registerPlugin is undefined → they never register, and
                // ScrobbleManager's dispatch (window.__scrobbleManagerDispatch) is
                // undefined → a silent no-op. With it, each scrobble / now-playing
                // dispatch runs every registered plugin's hook — achordion POSTs the
                // track's streaming links to /api/track-links/submit.
                window.scrobbleManager = {
                    _plugins: [],
                    registerPlugin: function(plugin) {
                        if (!plugin || !plugin.id) {
                            console.warn('[scrobbleManager] registerPlugin rejected: missing id');
                            return;
                        }
                        window.scrobbleManager._plugins =
                            window.scrobbleManager._plugins.filter(function(p) { return p.id !== plugin.id; });
                        window.scrobbleManager._plugins.push(plugin);
                        console.log('[scrobbleManager] registered plugin:', plugin.id);
                    },
                    unregisterPlugin: function(id) {
                        var before = window.scrobbleManager._plugins.length;
                        window.scrobbleManager._plugins =
                            window.scrobbleManager._plugins.filter(function(p) { return p.id !== id; });
                        if (window.scrobbleManager._plugins.length < before) {
                            console.log('[scrobbleManager] unregistered plugin:', id);
                        }
                    },
                };
                // Native -> JS dispatch. ScrobbleManager calls this per scrobble /
                // now-playing with a desktop-shaped track JSON (id/title/artist/
                // album/duration/mbid/_activeResolver/sources). Fire-and-forget.
                window.__scrobbleManagerDispatch = async function(eventName, trackJson) {
                    try {
                        var track = JSON.parse(trackJson);
                        // <30s duration filter inherited from desktop scrobbleManager.
                        if (track.duration && track.duration < 30) return false;
                        for (var i = 0; i < window.scrobbleManager._plugins.length; i++) {
                            var plugin = window.scrobbleManager._plugins[i];
                            try {
                                var enabled = true;
                                if (typeof plugin.isEnabled === 'function') {
                                    enabled = await plugin.isEnabled();
                                }
                                if (!enabled) continue;
                                if (typeof plugin[eventName] === 'function') {
                                    await plugin[eventName](track);
                                }
                            } catch (e) {
                                console.warn('[scrobbleManager] plugin', plugin.id, eventName,
                                    'threw:', (e && e.message) ? e.message : e);
                            }
                        }
                        return true;
                    } catch (e) {
                        console.warn('[scrobbleManager] dispatch failed:', (e && e.message) ? e.message : e);
                        return false;
                    }
                };

                // ── MBID resolver shim (achordion LOVE path, #215) ───────────
                // window.resolveMbidForLove(track) → Promise<string|null>. The
                // achordion plugin's resolveMbid(track) fallback calls this when
                // a loved track's row carries no MBID. Bridges to
                // NativeBridge.resolveMbidForLove (Swift), which runs the shared
                // MbidEnrichmentService and resumes the promise via
                // __resolveMbidCallbacks. Byte-compatible with Android's
                // bootstrap.html so the same achordion .axe works unmodified.
                window.__resolveMbidCallbacks = {};
                var __resolveMbidIdCounter = 0;
                window.resolveMbidForLove = function(track) {
                    return new Promise(function(resolve, reject) {
                        var callbackId = 'mbid_' + (++__resolveMbidIdCounter);
                        window.__resolveMbidCallbacks[callbackId] = function(mbidOrNull) {
                            delete window.__resolveMbidCallbacks[callbackId];
                            resolve(mbidOrNull || null);
                        };
                        try {
                            NativeBridge.resolveMbidForLove(callbackId, JSON.stringify(track || {}));
                        } catch (e) {
                            delete window.__resolveMbidCallbacks[callbackId];
                            reject(e);
                        }
                    });
                };

                // ── Apple Music hooks ────────────────────────────────────────
                // applemusic.axe asks the host for these before its own iTunes
                // Search / Lookup: appleMusicSearchWithMusicKit (search, and so
                // resolve), appleMusicLookupSong (song URLs),
                // appleMusicLookupAlbum (album URLs and the album-page catalog
                // fallback, #424) and appleMusicLookupPlaylist. Desktop answers
                // them through MusicKit's `api.music(path)` (app.js
                // ~L719-1080); here NativeBridge.appleMusicCatalogGet makes the
                // same catalog read with the app's developer token (shared
                // AppleMusicCatalog, throttled with the native catalog resolve).
                // Ported from Android's bootstrap.html; only __amCatalog
                // differs (JSC hands back the body as a string). iTunes Search
                // lags new releases by days or weeks, so without these a
                // just-released album or song only resolved through iTunes.
                window.__amCatalogCallbacks = {};
                var __amCatalogIdCounter = 0;

                // GET a /v1/catalog/ path; the parsed response, or null (no
                // token, throttled, failed) so the caller falls back to iTunes.
                function __amCatalog(path) {
                    return new Promise(function(resolve) {
                        var callbackId = 'am_' + (++__amCatalogIdCounter);
                        window.__amCatalogCallbacks[callbackId] = function(body) {
                            delete window.__amCatalogCallbacks[callbackId];
                            if (!body) { resolve(null); return; }
                            try { resolve(JSON.parse(body)); } catch (e) { resolve(null); }
                        };
                        try {
                            NativeBridge.appleMusicCatalogGet(callbackId, path);
                        } catch (e) {
                            delete window.__amCatalogCallbacks[callbackId];
                            resolve(null);
                        }
                    });
                }

                function __amArt(artwork) {
                    return artwork && artwork.url ? artwork.url.replace('{w}', '500').replace('{h}', '500') : null;
                }

                function __amSong(song, storefront, albumOverride) {
                    var a = song.attributes || {};
                    return {
                        id: 'applemusic-' + song.id,
                        title: a.name,
                        artist: a.artistName,
                        album: albumOverride || a.albumName || 'Unknown Album',
                        duration: Math.floor((a.durationInMillis || 0) / 1000),
                        sources: ['applemusic'],
                        appleMusicId: String(song.id),
                        appleMusicUrl: a.url || ('https://music.apple.com/' + storefront + '/song/' + song.id),
                        albumArt: __amArt(a.artwork),
                        previewUrl: (a.previews && a.previews[0] && a.previews[0].url) || null,
                        isrc: a.isrc || null,
                        audioTraits: a.audioTraits || [],
                    };
                }

                function __itunesTrack(track) {
                    return {
                        id: 'applemusic-' + track.trackId,
                        title: track.trackName,
                        artist: track.artistName,
                        album: track.collectionName || 'Single',
                        duration: Math.floor((track.trackTimeMillis || 0) / 1000),
                        sources: ['applemusic'],
                        appleMusicId: String(track.trackId),
                        appleMusicUrl: track.trackViewUrl,
                        albumArt: track.artworkUrl100 ? track.artworkUrl100.replace('100x100', '500x500') : null,
                        previewUrl: track.previewUrl,
                        genre: track.primaryGenreName,
                        trackNumber: track.trackNumber,
                        discNumber: track.discNumber,
                    };
                }

                function __byDiscAndTrack(a, b) {
                    return a.discNumber !== b.discNumber ? a.discNumber - b.discNumber : a.trackNumber - b.trackNumber;
                }

                window.appleMusicSearchWithMusicKit = async function(query, storefront, limit) {
                    storefront = storefront || 'us';
                    limit = limit || 20;
                    var data = await __amCatalog('/v1/catalog/' + encodeURIComponent(storefront) +
                        '/search?types=songs&limit=' + Math.min(limit, 25) + '&term=' + encodeURIComponent(query));
                    if (data) {
                        var songs = (data.results && data.results.songs && data.results.songs.data) || [];
                        return songs.map(function(s) { return __amSong(s, storefront); });
                    }
                    var response = await window.iTunesRateLimiter.fetch(
                        'https://itunes.apple.com/search?term=' + encodeURIComponent(query) +
                        '&media=music&entity=song&limit=' + limit + '&country=' + storefront);
                    if (!response.ok) return [];
                    var json = await response.json();
                    return ((json && json.results) || []).map(__itunesTrack);
                };

                window.appleMusicLookupSong = async function(songId, storefront) {
                    storefront = storefront || 'us';
                    var data = await __amCatalog('/v1/catalog/' + encodeURIComponent(storefront) + '/songs/' + encodeURIComponent(songId));
                    var song = data && data.data && data.data[0];
                    if (song) {
                        var t = __amSong(song, storefront);
                        t.album = (song.attributes && song.attributes.albumName) || 'Single';
                        t.genre = song.attributes && song.attributes.genreNames && song.attributes.genreNames[0];
                        return t;
                    }
                    var response = await window.iTunesRateLimiter.fetch(
                        'https://itunes.apple.com/lookup?id=' + songId + '&entity=song&country=' + storefront);
                    if (!response.ok) return null;
                    var json = await response.json();
                    var results = (json && json.results) || [];
                    var track = results.find(function(r) { return r.wrapperType === 'track'; }) || results[0];
                    return track ? __itunesTrack(track) : null;
                };

                window.appleMusicLookupAlbum = async function(albumId, storefront) {
                    storefront = storefront || 'us';
                    var data = await __amCatalog('/v1/catalog/' + encodeURIComponent(storefront) +
                        '/albums/' + encodeURIComponent(albumId) + '?include=tracks');
                    var album = data && data.data && data.data[0];
                    if (album) {
                        var a = album.attributes || {};
                        var albumArt = __amArt(a.artwork);
                        var songs = (album.relationships && album.relationships.tracks && album.relationships.tracks.data) || [];
                        var tracks = songs.map(function(song, idx) {
                            var t = __amSong(song, storefront, a.name);
                            t.albumArt = albumArt;
                            t.trackNumber = (song.attributes && song.attributes.trackNumber) || (idx + 1);
                            t.discNumber = (song.attributes && song.attributes.discNumber) || 1;
                            if (!t.audioTraits.length) t.audioTraits = a.audioTraits || [];
                            return t;
                        });
                        tracks.sort(__byDiscAndTrack);
                        return {
                            id: 'applemusic-album-' + albumId,
                            name: a.name,
                            artist: a.artistName,
                            albumArt: albumArt,
                            releaseDate: a.releaseDate,
                            trackCount: a.trackCount || tracks.length,
                            tracks: tracks,
                            url: a.url,
                        };
                    }
                    var response = await window.iTunesRateLimiter.fetch(
                        'https://itunes.apple.com/lookup?id=' + albumId + '&entity=song&limit=200&country=' + storefront);
                    if (!response.ok) return null;
                    var json = await response.json();
                    var results = (json && json.results) || [];
                    if (!results.length) return null;
                    var info = results.find(function(r) { return r.wrapperType === 'collection'; });
                    var itunesTracks = results.filter(function(r) { return r.wrapperType === 'track'; }).map(__itunesTrack);
                    itunesTracks.sort(__byDiscAndTrack);
                    return {
                        id: 'applemusic-album-' + albumId,
                        name: info ? info.collectionName : 'Unknown Album',
                        artist: info ? info.artistName : (itunesTracks[0] ? itunesTracks[0].artist : 'Unknown Artist'),
                        albumArt: info && info.artworkUrl100 ? info.artworkUrl100.replace('100x100', '500x500') : null,
                        releaseDate: info ? info.releaseDate : null,
                        trackCount: info ? info.trackCount : itunesTracks.length,
                        tracks: itunesTracks,
                    };
                };

                window.appleMusicSearchAlbumsWithMusicKit = async function(term, storefront, limit) {
                    storefront = storefront || 'us';
                    limit = limit || 10;
                    var data = await __amCatalog('/v1/catalog/' + encodeURIComponent(storefront) +
                        '/search?types=albums&limit=' + Math.min(limit, 25) + '&term=' + encodeURIComponent(term));
                    // null: catalog unreachable, so the plugin asks iTunes itself.
                    if (!data) return null;
                    var albums = (data.results && data.results.albums && data.results.albums.data) || [];
                    return albums
                        .filter(function(a) { return a.attributes && a.attributes.name && a.attributes.url; })
                        .map(function(a) {
                            var at = a.attributes;
                            return {
                                id: 'applemusic-album-' + a.id,
                                name: at.name,
                                artist: at.artistName || '',
                                albumArt: __amArt(at.artwork),
                                releaseDate: at.releaseDate || null,
                                trackCount: at.trackCount || null,
                                url: at.url,
                            };
                        });
                };

                // The plugin's personal recommendations (applemusic.axe
                // getRecommendations and the history mixes): GET
                // /v1/me/recommendations, done natively with the developer
                // token and the Music User Token, which never reach JS. A port
                // of desktop's hook. Resolves Apple's JSON; a not-ready answer
                // (no sign-in, a refused token) rejects with notReady = true
                // and a code, so the Recommendations page doesn't cache it as
                // "nothing for you"; any other failure rejects plainly.
                // Android parity: bootstrap.html (JSC hands back a string).
                window.__amRecsCallbacks = {};
                var __amRecsIdCounter = 0;
                window.appleMusicPersonalRecommendations = function(limit) {
                    return new Promise(function(resolve, reject) {
                        var callbackId = 'amr_' + (++__amRecsIdCounter);
                        window.__amRecsCallbacks[callbackId] = function(envelope) {
                            delete window.__amRecsCallbacks[callbackId];
                            var res = null;
                            try { res = JSON.parse(envelope); } catch (e) {}
                            if (res && res.ok !== undefined) { resolve(res.ok); return; }
                            if (res && res.notReady) {
                                var err = new Error('Apple Music not ready: ' + res.notReady);
                                err.notReady = true;
                                err.code = res.notReady;
                                reject(err);
                                return;
                            }
                            reject(new Error('Apple Music recommendations failed: ' + (res && res.failed)));
                        };
                        try {
                            NativeBridge.appleMusicPersonalRecommendations(callbackId, Math.max(1, Math.min(30, Number(limit) || 30)));
                        } catch (e) {
                            delete window.__amRecsCallbacks[callbackId];
                            reject(e);
                        }
                    });
                };

                window.appleMusicLookupPlaylist = async function(playlistId, storefront) {
                    storefront = storefront || 'us';
                    var data = await __amCatalog('/v1/catalog/' + encodeURIComponent(storefront) +
                        '/playlists/' + encodeURIComponent(playlistId) + '?include=tracks');
                    var playlist = data && data.data && data.data[0];
                    if (!playlist) return null;
                    var p = playlist.attributes || {};
                    var playlistArt = __amArt(p.artwork);
                    var rel = (playlist.relationships && playlist.relationships.tracks) || {};
                    var all = rel.data || [];
                    var next = rel.next;
                    while (next) {
                        var page = await __amCatalog(next);
                        if (!page) break;
                        all = all.concat(page.data || []);
                        next = page.next || null;
                    }
                    var tracks = all.map(function(song) {
                        var t = __amSong(song, storefront);
                        t.albumArt = t.albumArt || playlistArt;
                        return t;
                    });
                    return {
                        id: 'applemusic-playlist-' + playlistId,
                        name: p.name,
                        owner: p.curatorName || '',
                        albumArt: playlistArt,
                        trackCount: tracks.length,
                        tracks: tracks,
                        url: p.url,
                    };
                };

                window.__parachordClient = 'ios';
                window.__parachordPlatform = 'ios';

                // <plugin-host-supplier>
                // The plug-in host contract (desktop parachord#1561, docs/architecture/
                // plugins.md "The plug-in host contract"): the resolver-loader builds each
                // plugin a frozen `this.host` from this supplier. The core every plugin gets
                // (platform, appVersion, getConfig, saveConfig, openExternal), plus `bridges`, the host
                // bridges this app has. A bridge is listed in __parachordHostBridges and
                // added to `bridges` (name -> () => object) before plugins load; a plugin
                // whose `requires.hostBridges` this app lacks is never loaded
                // (PluginCompat.missingHostBridges). Identical in Android's bootstrap.html
                // and iOS's IosJsRuntime; a unit test keeps the two copies in step.
                window.__parachordHostBridges = window.__parachordHostBridges || [];
                window.__parachordHostSupplier = {
                    platform: window.__parachordPlatform,
                    // PluginManager sets __parachordAppVersion before it loads plugins.
                    appVersion: function () { return window.__parachordAppVersion || 'dev'; },
                    // The config the app applied to the plugin (PluginManager.applyResolverConfigs).
                    getConfig: function (pluginId) {
                        var r = window.__resolverLoader && window.__resolverLoader.getResolver(pluginId);
                        return (r && r.config) || {};
                    },
                    // Saves the plugin's own settings (desktop parachord#1728): the loader has
                    // checked the patch (ResolverLoader.checkConfigPatch); the host merges it
                    // into what's stored for the plugin (the shared PluginConfigSaver), writes
                    // the result into the running plugin and answers the saved settings.
                    saveConfig: function (pluginId, patch) {
                        var calls = window.__pcSaveConfigCallbacks = window.__pcSaveConfigCallbacks || {};
                        window.__pcSaveConfigSeq = (window.__pcSaveConfigSeq || 0) + 1;
                        var id = 'sc' + window.__pcSaveConfigSeq + '_' + Date.now();
                        return new Promise(function (resolve, reject) {
                            calls[id] = function (ok, value) {
                                delete calls[id];
                                if (ok) resolve(value); else reject(new Error(String(value)));
                            };
                            try {
                                NativeBridge.saveConfig(id, String(pluginId), JSON.stringify(patch));
                            } catch (e) {
                                delete calls[id];
                                reject(e);
                            }
                        });
                    },
                    // The loader admits https links only before this runs.
                    openExternal: function (url) {
                        NativeBridge.openExternal(String(url));
                        return Promise.resolve(true);
                    },
                    // Built from __parachordHostBridges (PluginManager sets it from its
                    // hostBridges before loading plugins): each listed name reads
                    // window.__parachordBridge_<name>, which the app's bootstrap defines.
                    get bridges() {
                        var out = {};
                        (window.__parachordHostBridges || []).forEach(function (name) {
                            out[name] = function () { return window['__parachordBridge_' + name] || null; };
                        });
                        return out;
                    },
                };
                // </plugin-host-supplier>

                // <web-session-bridge>
                // ── webSession host bridge ───────────────────────────────────────
                // `this.host.webSession` for a plugin that declares it (amazonmusic.axe):
                // desktop's preload shape, docs/architecture/web-session.md "The IPC
                // bridge". Each method resolves (never rejects) with the shared
                // WebSessionBridge's JSON answer, delivered by NativeBridge (the shared
                // WebSessionJsCalls) through window.__wsCallbacks. signIn keeps the
                // plugin's decide() here: Kotlin sends each tick to __pcWsSignInTick and
                // waits for the verdict. Identical in Android's bootstrap.html and iOS's
                // IosJsRuntime; a unit test keeps the two copies in step.
                window.__wsCallbacks = {};
                window.__wsDecides = {};
                var __wsIdCounter = 0;
                function __wsCall(method, args, decide) {
                    return new Promise(function (resolve) {
                        var callId = 'ws_' + (++__wsIdCounter);
                        window.__wsCallbacks[callId] = function (result) {
                            delete window.__wsCallbacks[callId];
                            delete window.__wsDecides[callId];
                            resolve(result);
                        };
                        if (decide) window.__wsDecides[callId] = decide;
                        try {
                            NativeBridge.webSessionCall(callId, method, JSON.stringify(args || {}));
                        } catch (e) {
                            delete window.__wsCallbacks[callId];
                            delete window.__wsDecides[callId];
                            resolve({ success: false, reason: 'not-ready', error: String((e && e.message) || e) });
                        }
                    });
                }
                window.__pcWsSignInTick = function (callId, tick) {
                    var decide = window.__wsDecides[callId];
                    var verdict = false;
                    // A throwing decide is the plugin's bug, not a sign-in: false.
                    try { verdict = !!(decide && decide(tick)); } catch (e) { verdict = false; }
                    try { NativeBridge.webSessionDecide(callId, verdict); } catch (e) {}
                };
                window.__parachordBridge_webSession = {
                    load: function (id, url, opts) { return __wsCall('load', { id: id, url: url, opts: opts }); },
                    pageFetch: function (id, request) { return __wsCall('pageFetch', { id: id, request: request }); },
                    fetch: function (id, request) { return __wsCall('fetch', { id: id, request: request }); },
                    state: function (id) { return __wsCall('state', { id: id }); },
                    clear: function (id) { return __wsCall('clear', { id: id }); },
                    signIn: function (id, url, opts) {
                        opts = opts || {};
                        var decide = typeof opts.decide === 'function' ? opts.decide : function () { return false; };
                        return __wsCall('signIn', { id: id, url: url, window: opts.window }, decide);
                    },
                };
                // </web-session-bridge>

                // <musickit-bridge>
                // ── musicKit host bridge ─────────────────────────────────────────
                // `this.hostBridge('musicKit')` for applemusic.axe (its
                // optionalHostBridges): desktop's window.__parachordMusicKit, narrow on
                // purpose. isSignedIn() resolves a boolean; favoriteSong(catalogId)
                // resolves { ok: true } or { ok: false, reason } and rejects a failure
                // (notReady set when not signed in or refused), so the love push retries.
                // The shared MusicKitBridgeCalls answers through NativeBridge, which holds
                // the Music User Token. Identical in Android's bootstrap.html and iOS's
                // IosJsRuntime; a unit test keeps the two copies in step.
                window.__amMusicKitCallbacks = {};
                var __amMusicKitIdCounter = 0;
                function __amMusicKitCall(method, arg) {
                    return new Promise(function (resolve, reject) {
                        var callbackId = 'amk_' + (++__amMusicKitIdCounter);
                        window.__amMusicKitCallbacks[callbackId] = function (res) {
                            delete window.__amMusicKitCallbacks[callbackId];
                            if (typeof res === 'string') {
                                try { res = JSON.parse(res); } catch (e) { res = { failed: 0 }; }
                            }
                            res = res || { failed: 0 };
                            if (method === 'isSignedIn' && res.signedIn !== undefined) { resolve(!!res.signedIn); return; }
                            if (res.ok === true) { resolve({ ok: true }); return; }
                            if (res.ok === false) { resolve({ ok: false, reason: String(res.reason || 'no-match') }); return; }
                            if (res.notReady) {
                                var err = new Error('Apple Music not ready: ' + res.notReady);
                                err.notReady = true;
                                err.code = res.notReady;
                                reject(err);
                                return;
                            }
                            reject(new Error('Apple Music favorite failed: HTTP ' + (res.failed || 0)));
                        };
                        try {
                            NativeBridge.appleMusicMusicKit(callbackId, method, String(arg || ''));
                        } catch (e) {
                            delete window.__amMusicKitCallbacks[callbackId];
                            reject(e);
                        }
                    });
                }
                window.__parachordBridge_musicKit = {
                    isSignedIn: function () { return __amMusicKitCall('isSignedIn', ''); },
                    favoriteSong: function (catalogId) { return __amMusicKitCall('favoriteSong', String(catalogId)); },
                };
                // </musickit-bridge>

                // <plugin-drm>
                // ── The plugin-supplied DRM path (Widevine on Android, FairPlay on iOS) ──
                // desktop docs/architecture/plugins.md "The plugin-supplied Widevine
                // path" and "FairPlay on a host without Widevine" (#1627): a plugin with
                // getPlaybackManifest + relayLicense supplies the stream and the licences,
                // and the host (Android ExoPlayer, app/.../playback/drm/; iOS AVPlayer with
                // an AVContentKeySession) plays them. `accept` says which reply the host
                // plays: 'dash-widevine' (the default) or 'hls-fairplay'. Kotlin reaches
                // these through PluginManager's unique-key poll. The plugin's `context`
                // and its key headers stay HERE, keyed by session, and go back to
                // relayLicense with every challenge; they never cross into Kotlin. Every
                // method answers (never throws): { ok: true, ... } or { ok: false, error:
                // { reason, planKey, licenseDenied, denialReason, message } } (the
                // contract's error fields). Identical in Android's bootstrap.html and
                // iOS's IosJsRuntime; a unit test keeps the two copies in step.
                window.__pcDrm = (function () {
                    var sessions = {};
                    var counter = 0;
                    function str(v) { return typeof v === 'string' && v ? v : null; }
                    function fail(e) {
                        return { ok: false, error: {
                            reason: (e && str(e.reason)) || 'playback-failed',
                            planKey: e ? str(e.planKey) : null,
                            licenseDenied: !!(e && e.licenseDenied === true),
                            denialReason: e ? str(e.denialReason) : null,
                            message: String((e && e.message) || e || '').slice(0, 300),
                            budgetExpired: !!(e && e.budgetExpired === true),
                        } };
                    }
                    function resolver(id) {
                        return window.__resolverLoader && window.__resolverLoader.getResolver(id);
                    }
                    // A plugin hung in its own network code must not leave the play
                    // loading forever: past the budget the call fails as playback-failed.
                    function withBudget(promise, ms, what) {
                        var timer = null;
                        return Promise.race([
                            promise,
                            new Promise(function (_resolve, reject) {
                                timer = setTimeout(function () {
                                    var err = new Error(what + ' timed out');
                                    err.reason = 'playback-failed';
                                    // The host's budget, not the plugin: the call keeps
                                    // running, and a manifest retry joins it.
                                    err.budgetExpired = true;
                                    reject(err);
                                }, ms);
                            }),
                        ]).finally(function () { if (timer) clearTimeout(timer); });
                    }
                    return {
                        open: async function (resolverId, track, budgetMs, accept) {
                            var r = resolver(resolverId);
                            if (!r || typeof r.getPlaybackManifest !== 'function' || typeof r.relayLicense !== 'function') {
                                return fail({ reason: 'playback-failed', message: 'the plugin has no getPlaybackManifest/relayLicense' });
                            }
                            var fairplay = accept === 'hls-fairplay';
                            try {
                                var reply = await withBudget(
                                    Promise.resolve(r.getPlaybackManifest(track, r.config || {})),
                                    budgetMs || 10000, 'getPlaybackManifest');
                                if (!reply || typeof reply !== 'object') {
                                    return fail({ reason: 'playback-failed', message: 'the manifest reply carried no manifest' });
                                }
                                if (fairplay) {
                                    if (reply.type !== 'hls-fairplay' || !str(reply.url) || !str(reply.certificate)) {
                                        return fail({ reason: 'playback-failed', message: 'the manifest reply is not hls/fairplay' });
                                    }
                                } else {
                                    if (typeof reply.manifest !== 'string' || !reply.manifest) {
                                        return fail({ reason: 'playback-failed', message: 'the manifest reply carried no manifest' });
                                    }
                                    if (reply.type !== 'dash' || reply.drm !== 'widevine') {
                                        return fail({ reason: 'playback-failed', message: 'the manifest reply is not dash/widevine' });
                                    }
                                }
                                var sessionId = 'drm_' + (++counter) + '_' + Date.now().toString(36);
                                sessions[sessionId] = { resolverId: resolverId, context: reply.context || null };
                                var headers = reply.headers || {};
                                function pairs(v) {
                                    return (Array.isArray(v) ? v : []).filter(function (h) {
                                        return h && typeof h.name === 'string' && typeof h.value === 'string';
                                    }).map(function (h) { return { name: h.name, value: h.value }; });
                                }
                                return {
                                    ok: true,
                                    sessionId: sessionId,
                                    manifest: fairplay ? null : reply.manifest,
                                    // The stream's URL, certificate and the headers its manifest and
                                    // segments need; the key's headers stay with the plugin.
                                    fairplay: fairplay ? {
                                        url: reply.url,
                                        certificate: reply.certificate,
                                        manifestHeaders: pairs(headers.manifest),
                                        segmentHeaders: pairs(headers.segments),
                                    } : null,
                                    extras: {
                                        asin: str(reply.asin),
                                        substituteAsin: str(reply.substituteAsin),
                                        cdnType: str(reply.cdnType),
                                    },
                                };
                            } catch (e) {
                                return fail(e);
                            }
                        },
                        license: async function (sessionId, challengeB64, budgetMs) {
                            var s = sessions[sessionId];
                            var r = s && resolver(s.resolverId);
                            if (!r || typeof r.relayLicense !== 'function') {
                                return fail({ reason: 'playback-failed', message: 'no live plugin license relay for this session' });
                            }
                            try {
                                var license = await withBudget(
                                    Promise.resolve(r.relayLicense(challengeB64, s.context)),
                                    budgetMs || 15000, 'relayLicense');
                                if (typeof license !== 'string' || !license) {
                                    return fail({ reason: 'playback-failed', message: 'the plugin’s relayLicense answered empty' });
                                }
                                return { ok: true, license: license };
                            } catch (e) {
                                return fail(e);
                            }
                        },
                        // The plugin's telemetry (handlePlayerEvent): never reaches playback.
                        event: function (sessionId, event) {
                            var s = sessions[sessionId];
                            var r = s && resolver(s.resolverId);
                            if (!r || typeof r.handlePlayerEvent !== 'function') return { ok: true, handled: false };
                            var ev = Object.assign({}, event || {}, { sessionId: sessionId });
                            try { Promise.resolve(r.handlePlayerEvent(ev)).catch(function () {}); } catch (e) {}
                            return { ok: true, handled: true };
                        },
                        close: function (sessionId) {
                            delete sessions[sessionId];
                            return { ok: true };
                        },
                    };
                })();
                // </plugin-drm>
            })();
        """.trimIndent()
    }
}
