package com.parachord.android.playback.handlers

import com.parachord.shared.playback.StaleSourceAttempts
import com.parachord.shared.playback.StaleStreamRecovery
import com.parachord.shared.playback.StreamUrlProbe
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf

/** A [StaleStreamRecovery] whose probe always hears audio: the check before play lets every URL through. */
internal fun audioOnlyRecovery() = StaleStreamRecovery(
    probe = StreamUrlProbe(
        HttpClient(MockEngine { respond("", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "audio/mpeg")) }),
    ),
    attempts = StaleSourceAttempts(),
    resolveSingle = { _, _, _, _ -> null },
    saveRecovered = { _, _, _ -> },
)
