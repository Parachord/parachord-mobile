package com.parachord.shared.websession

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * Verifies [IosWebSessionPlatform.loadUrl] calls [IosWebSessionView.cancelLoad]
 * on both timeout and coroutine cancellation so the Swift view stops loading
 * and ends any active iOS background task.
 */
class IosWebSessionPlatformTest {

    private class FakeWebSessionView : IosWebSessionView {
        override val isAvailable: Boolean = true
        var cancelCalls: Int = 0
        var lastCompletion: ((String?, String?) -> Unit)? = null

        override fun load(
            url: String,
            captureScript: String,
            userAgent: String?,
            completion: (String?, String?) -> Unit,
        ) {
            lastCompletion = completion
        }

        override fun cancelLoad() {
            cancelCalls++
        }

        override fun callAsync(
            functionBody: String,
            argumentsJson: String,
            completion: (String?, String?) -> Unit,
        ) = completion(null, "not implemented")

        override fun currentUrl(): String? = null
        override fun park() {}
        override fun destroy() {}
        override fun allCookies(completion: (List<WebCookie>) -> Unit) = completion(emptyList())
        override fun setCookies(url: String, setCookieLines: List<String>, completion: () -> Unit) = completion()
        override fun deleteCookies(cookies: List<WebCookie>, completion: (Boolean) -> Unit) = completion(true)
        override fun setCaptureHandler(handler: ((String) -> Unit)?) {}
        override fun openSignIn(url: String, title: String, userAgent: String?): SignInWindow =
            object : SignInWindow {
                override fun currentUrl(): String? = null
                override val isClosed: Boolean = true
                override fun close() {}
            }
    }

    private val config = WebSessionConfig(
        id = "test",
        cookieDomains = listOf("example.com"),
        allowedHosts = listOf("music.example.com"),
        signInTitle = "Test Sign In",
    )

    @Test
    fun `loadUrl calls cancelLoad when timeout elapses`() = runTest {
        val view = FakeWebSessionView()
        val platform = IosWebSessionPlatform(config = config, view = view)

        assertFailsWith<WebSessionLoadTimeout> {
            platform.loadUrl("https://music.example.com/", timeoutMs = 100L)
        }
        assertEquals(1, view.cancelCalls)
    }

    @Test
    fun `loadUrl calls cancelLoad when caller coroutine is cancelled`() = runTest {
        val view = FakeWebSessionView()
        val platform = IosWebSessionPlatform(config = config, view = view)
        var caughtCancellation = false

        val job = launch {
            try {
                platform.loadUrl("https://music.example.com/", timeoutMs = 10_000L)
            } catch (e: CancellationException) {
                caughtCancellation = true
                throw e
            }
        }
        runCurrent()
        job.cancel()
        job.join()

        assertEquals(true, caughtCancellation)
        assertEquals(1, view.cancelCalls)
    }
}
