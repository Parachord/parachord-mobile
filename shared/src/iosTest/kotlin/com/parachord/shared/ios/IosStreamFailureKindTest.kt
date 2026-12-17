package com.parachord.shared.ios

import kotlin.test.Test
import kotlin.test.assertEquals

/** AVPlayer's failures of a plug-in stream as the shared kinds (#980). */
class IosStreamFailureKindTest {
    private fun kind(
        status: Int = 0,
        domain: String? = null,
        code: Long = 0,
        underlyingDomain: String? = null,
        underlyingCode: Long = 0,
    ) = iosStreamFailureKind(status, domain, code, underlyingDomain, underlyingCode)

    @Test
    fun `a 404 or 410 is gone`() {
        assertEquals("GONE", kind(status = 404, domain = "AVFoundationErrorDomain", code = -11800))
        assertEquals("GONE", kind(status = 410))
    }

    @Test
    fun `AVPlayer's own 404 with no status is gone`() {
        assertEquals("GONE", kind(domain = "NSURLErrorDomain", code = -1100, underlyingDomain = "NSOSStatusErrorDomain", underlyingCode = -12938))
        assertEquals("GONE", kind(domain = "NSURLErrorDomain", code = -1100))
    }

    @Test
    fun `a 401 or 403 is the plug-in's settings`() {
        assertEquals("AUTH", kind(status = 401))
        assertEquals("AUTH", kind(status = 403, domain = "AVFoundationErrorDomain", code = -11800))
    }

    @Test
    fun `a format AVFoundation doesn't recognize is not audio`() {
        assertEquals("NOT_AUDIO", kind(domain = "AVFoundationErrorDomain", code = -11828))
    }

    @Test
    fun `a body AVFoundation fails to parse is not audio`() {
        assertEquals("NOT_AUDIO", kind(domain = "AVFoundationErrorDomain", code = -11829))
    }

    @Test
    fun `a not-audio code under an unknown error is not audio`() {
        assertEquals(
            "NOT_AUDIO",
            kind(domain = "AVFoundationErrorDomain", code = -11800, underlyingDomain = "AVFoundationErrorDomain", underlyingCode = -11828),
        )
    }

    @Test
    fun `a server that can't serve byte ranges is not audio only with no status`() {
        assertEquals("NOT_AUDIO", kind(domain = "AVFoundationErrorDomain", code = -11850, underlyingDomain = "NSOSStatusErrorDomain", underlyingCode = -12939))
        assertEquals("OTHER", kind(status = 500, domain = "AVFoundationErrorDomain", code = -11850))
    }

    @Test
    fun `a URL loading error is the network`() {
        assertEquals("NETWORK", kind(domain = "NSURLErrorDomain", code = -1009))
        assertEquals("NETWORK", kind(domain = "AVFoundationErrorDomain", code = -11800, underlyingDomain = "NSURLErrorDomain", underlyingCode = -1001))
    }

    @Test
    fun `anything else is other`() {
        assertEquals("OTHER", kind(domain = "AVFoundationErrorDomain", code = -11800))
        assertEquals("OTHER", kind(status = 500, domain = "CoreMediaErrorDomain", code = -12938))
        assertEquals("OTHER", kind())
    }
}
