import java.util.Base64
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.play.publisher)
}

val localProps = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}

fun localProp(key: String): String =
    (localProps.getProperty(key) ?: System.getenv(key) ?: "").trim()

/**
 * Unverified `exp` claim of a JWT, in epoch seconds. Null when absent or
 * unparseable — we never *block* on a token we merely failed to read.
 */
fun jwtExpirySeconds(token: String): Long? = runCatching {
    val payload = token.split(".").getOrNull(1) ?: return null
    val padded = payload.padEnd(payload.length + (4 - payload.length % 4) % 4, '=')
    val json = String(Base64.getUrlDecoder().decode(padded))
    Regex("\"exp\"\\s*:\\s*(\\d+)").find(json)?.groupValues?.get(1)?.toLong()
}.getOrNull()

/**
 * The Apple Music developer token, auto-rotated before it can lapse.
 *
 * Apple caps this ES256 JWT at 180 days. It used to be hand-pasted with
 * nothing watching its expiry, so in Sept 2026 it silently died and took
 * Apple Music down across the app — surfacing as a "Sign in to Apple Music"
 * loop that no user action could clear. The build now mints a fresh one
 * whenever the current token is inside its renewal window and the signing
 * key is configured (`APPLE_MUSIC_AUTHKEY_P8` in local.properties).
 *
 * Degrades quietly rather than breaking unrelated work:
 * - no `.p8` configured (CI, fresh clone) → use whatever value is supplied
 * - token expired and unrotatable → loud warning, build continues
 */
fun appleMusicDeveloperToken(): String {
    val key = "APPLE_MUSIC_DEVELOPER_TOKEN"
    val current = localProp(key)
    val renewWithinSec = 30L * 24 * 60 * 60
    val nowSec = System.currentTimeMillis() / 1000
    val exp = jwtExpirySeconds(current)
    val needsRotation = current.isBlank() || exp == null || exp - nowSec < renewWithinSec

    if (needsRotation && localProp("APPLE_MUSIC_AUTHKEY_P8").isNotBlank()) {
        val script = rootProject.file("scripts/apple-music-token.py")
        if (script.exists()) {
            runCatching {
                providers.exec {
                    commandLine("python3", script.absolutePath, "--ensure")
                }.standardOutput.asText.get().trim().let { if (it.isNotBlank()) logger.lifecycle(it) }
                // The script rewrote local.properties — re-read it.
                rootProject.file("local.properties").inputStream().use { localProps.load(it) }
            }.onFailure { logger.warn("w: Apple Music token auto-rotation failed: ${it.message}") }
        }
    }

    val token = localProp(key)
    val finalExp = jwtExpirySeconds(token)
    if (token.isBlank()) {
        logger.warn("w: APPLE_MUSIC_DEVELOPER_TOKEN is not set — Apple Music will be unavailable.")
    } else if (finalExp != null && finalExp <= nowSec) {
        logger.warn(
            "w: APPLE_MUSIC_DEVELOPER_TOKEN EXPIRED — Apple Music will fail in this build. " +
                "Run ./scripts/apple-music-token.py --write (and rotate the CI secret).",
        )
    }
    return token
}

// The Play API name of the Android Automotive OS closed testing track, which
// the Console shows as "Parachord AAOS (closed testing)". List the app's tracks
// with the "List Play tracks" workflow (.github/workflows/play-tracks.yml).
val AUTOMOTIVE_PLAY_TRACK = "automotive:Parachord AAOS (closed testing)"

android {
    namespace = "com.parachord.android"
    compileSdk = 36
    // Optional AAOS system library (CarUxRestrictionsManager) so parked-only
    // settings/sign-in activities exit cleanly when driving begins. Not bundled
    // in the APK and never loaded on phones (gated behind FEATURE_AUTOMOTIVE).
    useLibrary("android.car", false)

    defaultConfig {
        applicationId = "com.parachord.android"
        minSdk = 26
        targetSdk = 36
        versionCode = 29
        versionName = "0.9.15"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // API keys — loaded from local.properties or environment variables
        buildConfigField("String", "ACHORDION_BEARER_TOKEN", "\"${localProp("ACHORDION_BEARER_TOKEN")}\"")
        buildConfigField("String", "LASTFM_API_KEY", "\"${localProp("LASTFM_API_KEY")}\"")
        buildConfigField("String", "LASTFM_SHARED_SECRET", "\"${localProp("LASTFM_SHARED_SECRET")}\"")
        buildConfigField("String", "SPOTIFY_CLIENT_ID", "\"${localProp("SPOTIFY_CLIENT_ID")}\"")
        buildConfigField("String", "SOUNDCLOUD_CLIENT_ID", "\"${localProp("SOUNDCLOUD_CLIENT_ID")}\"")
        buildConfigField("String", "SOUNDCLOUD_CLIENT_SECRET", "\"${localProp("SOUNDCLOUD_CLIENT_SECRET")}\"")
        buildConfigField("String", "APPLE_MUSIC_DEVELOPER_TOKEN", "\"${appleMusicDeveloperToken()}\"")
        buildConfigField("String", "TICKETMASTER_API_KEY", "\"${localProp("TICKETMASTER_API_KEY")}\"")
        buildConfigField("String", "SEATGEEK_CLIENT_ID", "\"${localProp("SEATGEEK_CLIENT_ID")}\"")
    }

    signingConfigs {
        // Release builds require a keystore supplied via environment variables.
        // If CI_KEYSTORE_PATH is unset, no `ciRelease` config is registered and
        // the release buildType's signingConfig is null — causing the release
        // package task to fail with "APK must be signed" rather than silently
        // using the debug keystore (which would break updates for anyone who
        // installed a legitimately-signed build).
        val ciKeystorePath = System.getenv("CI_KEYSTORE_PATH")
        if (ciKeystorePath != null) {
            val ciKeystorePassword = System.getenv("CI_KEYSTORE_PASSWORD")
                ?: error("CI_KEYSTORE_PASSWORD must be set when CI_KEYSTORE_PATH is set")
            create("ciRelease") {
                storeFile = file(ciKeystorePath)
                storePassword = ciKeystorePassword
                keyAlias = System.getenv("CI_KEYSTORE_ALIAS") ?: "ci-release"
                keyPassword = ciKeystorePassword
            }
        }
        named("debug")
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            ndk {
                debugSymbolLevel = "FULL"
            }
            // No debug-keystore fallback — release builds without CI_KEYSTORE_PATH
            // fail loudly at package time (security: H8).
            signingConfig = signingConfigs.findByName("ciRelease")
            isDebuggable = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            applicationIdSuffix = ".debug"
            isDebuggable = true
        }
        // The Android Automotive bundle for Play's "Android Automotive OS only"
        // track: the release build with src/automotiveRelease/AndroidManifest.xml
        // laid over it (the automotive feature required, `com.android.automotive`
        // declared, Android Auto's entry removed) and its own version code
        // (automotiveVersionCode below). Same package and signing as release.
        // Play wants a car-only artifact on that track. Only this bundle declares
        // the automotive feature: Play refuses a phone bundle that declares it,
        // even as optional, beside Android Auto's metadata (CarManifestTest).
        create("automotiveRelease") {
            initWith(getByName("release"))
            matchingFallbacks += listOf("release")
        }
    }

    // CI's `publishBundle` uploads each variant's bundle: the phone's to the
    // track `play { }` below picks, the car's to the Android Automotive OS
    // closed track. Form factor tracks carry their form factor as a prefix in
    // Play's API (`automotive:<track>`); override with -Pplay.automotiveTrack.
    // A prerelease tag doesn't upload a car bundle.
    playConfigs {
        register("automotiveRelease") {
            val isPrerelease = defaultConfig.versionName?.contains("-") == true
            enabled.set(!isPrerelease)
            track.set(
                project.findProperty("play.automotiveTrack")?.toString()
                    ?: AUTOMOTIVE_PLAY_TRACK,
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    testOptions {
        unitTests {
            // Return defaults instead of throwing for unmocked Android framework
            // methods (e.g. Log.d, Uri.parse). Without this, any production code
            // that calls into android.util.Log fails the test — and mocking
            // every such call-site in every test is not worth the churn.
            isReturnDefaultValues = true
            // Robolectric needs Android resources to be available in unit tests.
            isIncludeAndroidResources = true
        }
    }
}

dependencies {
    // KMP shared module
    implementation(project(":shared"))

    // Android for Cars App Library — the AAOS drive UI (media templates).
    // AndroidX Core
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.webkit)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.activity.compose)

    // Compose
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)

    // Navigation
    implementation(libs.androidx.navigation.compose)

    // DataStore + encrypted storage
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.security.crypto)

    // WorkManager
    implementation(libs.androidx.work.runtime.ktx)

    // Browser (Custom Tabs for OAuth)
    implementation(libs.androidx.browser)

    // Media3 (ExoPlayer)
    implementation(libs.androidx.media3.exoplayer)
    // DASH + Widevine for plugin-supplied DRM streams (capabilities.widevine).
    implementation(libs.androidx.media3.exoplayer.dash)
    implementation(libs.androidx.media3.datasource)
    implementation(libs.androidx.media3.database)
    implementation(libs.androidx.media3.session)
    implementation(libs.androidx.media3.ui)
    implementation(libs.androidx.media) // MediaStyle notification for external playback

    // Note: Spotify App Remote SDK + Spotify Auth SDK removed — we use
    // Spotify Web API (Connect) via OkHttp for all Spotify interactions.
    // Removing them also removes the libraries' intent-filter injections
    // that conflicted with our OAuth redirect receiver.

    // Koin DI
    implementation(libs.koin.android)
    implementation(libs.koin.compose)

    // Networking — Retrofit was dropped in the Smart Links Ktor cutover.
    // OkHttp stays: directly used by scrobblers, AI providers, the JS bridge,
    // OAuth flows, and the still-Retrofit-free `MbidEnrichmentService` (~20
    // files). The shared Ktor clients use OkHttp under the hood as their
    // engine, so dropping OkHttp itself isn't a goal.
    implementation(libs.okhttp)
    implementation(libs.okhttp.logging)
    implementation(libs.kotlinx.serialization.json)
    // Today's date for the Recommendations page's "Coming …" pills (shared upcomingLabel).
    implementation(libs.kotlinx.datetime)

    // Image Loading
    implementation(libs.coil.compose)

    // ML Kit (face detection for artist image centering)
    implementation(libs.mlkit.face.detection)
    implementation(libs.kotlinx.coroutines.play.services)

    // Google Play Services Location (GPS device location for concerts)
    implementation(libs.play.services.location)

    // Testing
    testImplementation(libs.junit)
    testImplementation(libs.mockk)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.kotlinx.datetime)
    testImplementation(libs.turbine)
    testImplementation(libs.sqldelight.sqlite.driver)
    testImplementation(libs.sqlite.jdbc)
    testImplementation(libs.multiplatform.settings.test) // in-memory KvStore (MapSettings)
    testImplementation(libs.ktor.client.mock)
    testImplementation(libs.ktor.client.content.negotiation)
    testImplementation(libs.ktor.serialization.kotlinx.json)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.robolectric)
    androidTestImplementation(libs.androidx.test.ext)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
}

// The automotive bundle's version code: 1,000,000 + the phone's × 10 + a car
// build number, so the two never collide on Play and the car's is always the
// higher one (Google's rule for a car artifact released beside a phone one).
// Play burns a version code once anything with it is uploaded, so a car build
// that has to be uploaded again before the next phone release raises
// AUTOMOTIVE_BUILD (0–9); a phone release (versionCode + 1) outranks every
// car build of the one before, so set it back to 0 then.
val AUTOMOTIVE_VERSION_CODE_BASE = 1_000_000
val AUTOMOTIVE_BUILD = 0

fun automotiveVersionCode(phoneVersionCode: Int): Int {
    require(AUTOMOTIVE_BUILD in 0..9) { "AUTOMOTIVE_BUILD must be 0–9" }
    return AUTOMOTIVE_VERSION_CODE_BASE + phoneVersionCode * 10 + AUTOMOTIVE_BUILD
}

androidComponents {
    onVariants(selector().withBuildType("automotiveRelease")) { variant ->
        variant.outputs.forEach { output ->
            output.versionCode.set(automotiveVersionCode(android.defaultConfig.versionCode!!))
        }
    }
}

// ── Play Store publishing (Triple-T gradle-play-publisher) ────────────
// Only usable when the service-account JSON is available via the
// ANDROID_PUBLISHER_CREDENTIALS env var (set in CI). Local dev builds
// don't need this — tasks simply fail with "missing credentials" if
// run without the env var pointing at a readable JSON.
//
// Upload track is `internal` by default — safest for beta testing.
// Promote internal → closed → open → production via the Play Console
// web UI, or override per-build with `-Pplay.track=beta`.
//
// Prerelease version names (anything containing a hyphen, e.g.
// 0.4.0-beta.1) auto-route to `internal` even if the flag says
// `production`, so stable CLI invocations can't accidentally push a
// beta to prod.
//
// resolutionStrategy = IGNORE makes re-pushing the same tag a no-op
// instead of an error when the versionCode is already live on Play.
play {
    serviceAccountCredentials.set(
        System.getenv("ANDROID_PUBLISHER_CREDENTIALS")?.let { rootProject.file(it) }
            ?: rootProject.file("play-service-account.json"),
    )
    defaultToAppBundles.set(true)
    releaseStatus.set(com.github.triplet.gradle.androidpublisher.ReleaseStatus.COMPLETED)
    resolutionStrategy.set(com.github.triplet.gradle.androidpublisher.ResolutionStrategy.IGNORE)
    val isPrerelease = android.defaultConfig.versionName?.contains("-") == true
    val requested = project.findProperty("play.track")?.toString() ?: "internal"
    track.set(if (isPrerelease) "internal" else requested)
}
