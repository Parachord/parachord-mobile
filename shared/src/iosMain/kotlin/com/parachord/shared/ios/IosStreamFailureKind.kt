package com.parachord.shared.ios

import com.parachord.shared.playback.StreamFailureKind

/** AVFoundation's "file format not recognized" (`AVErrorFileFormatNotRecognized`). */
const val AV_ERROR_FILE_FORMAT_NOT_RECOGNIZED = -11828L

/** AVFoundation's "failed to parse" (`AVErrorFailedToParse`). */
const val AV_ERROR_FAILED_TO_PARSE = -11829L

/**
 * AVFoundation's "server not correctly configured" (`AVErrorServerIncorrectlyConfigured`):
 * what AVPlayer reports for a 200 error page from a server that doesn't serve
 * byte ranges. Such a server can't play on AVPlayer anyway, so it's read as not
 * audio (one re-ask per track and plug-in at most), but only with no HTTP status.
 */
const val AV_ERROR_SERVER_INCORRECTLY_CONFIGURED = -11850L

/**
 * How AVPlayer reports a 404 for a plain URL: `NSURLErrorFileDoesNotExist`
 * over CoreMedia's `-12938`, with no status in the item's error log (seen on
 * AVFoundation against a local server, Dec 2026).
 */
const val NS_URL_ERROR_FILE_DOES_NOT_EXIST = -1100L
const val CORE_MEDIA_HTTP_404 = -12938L

private const val AV_FOUNDATION_ERROR_DOMAIN = "AVFoundationErrorDomain"
private const val NS_URL_ERROR_DOMAIN = "NSURLErrorDomain"
private const val NS_OS_STATUS_ERROR_DOMAIN = "NSOSStatusErrorDomain"

/**
 * An AVPlayer failure of a plug-in stream as the shared [StreamFailureKind]'s
 * name (#980), which `IosContainer.staleStreamFailure` reads; Android's
 * `streamFailureKind` does the same for ExoPlayer. [httpStatus] is the status
 * the item's error log (or the stream cache's loader) recorded, 0 for none;
 * [domain] / [code] are the failure's `NSError`, [underlyingDomain] /
 * [underlyingCode] its `NSUnderlyingErrorKey` error, when it has one.
 *
 * A 404 / 410 is a song id the server no longer has (AVPlayer's own 404 error
 * too, since its error log carries no status for a plain URL); a body AVFoundation can't
 * read (a server answering a 200 with an error page) is a server that answered
 * without audio; a 401 / 403 is the plug-in's settings.
 */
fun iosStreamFailureKind(
    httpStatus: Int,
    domain: String?,
    code: Long,
    underlyingDomain: String?,
    underlyingCode: Long,
): String {
    val kind = when {
        httpStatus == 404 || httpStatus == 410 -> StreamFailureKind.GONE
        httpStatus == 401 || httpStatus == 403 -> StreamFailureKind.AUTH
        (domain == NS_URL_ERROR_DOMAIN && code == NS_URL_ERROR_FILE_DOES_NOT_EXIST) ||
            (underlyingDomain == NS_OS_STATUS_ERROR_DOMAIN && underlyingCode == CORE_MEDIA_HTTP_404) ->
            StreamFailureKind.GONE
        isNotAudio(domain, code) || isNotAudio(underlyingDomain, underlyingCode) -> StreamFailureKind.NOT_AUDIO
        httpStatus == 0 && domain == AV_FOUNDATION_ERROR_DOMAIN && code == AV_ERROR_SERVER_INCORRECTLY_CONFIGURED ->
            StreamFailureKind.NOT_AUDIO
        domain == NS_URL_ERROR_DOMAIN || underlyingDomain == NS_URL_ERROR_DOMAIN -> StreamFailureKind.NETWORK
        else -> StreamFailureKind.OTHER
    }
    return kind.name
}

private fun isNotAudio(domain: String?, code: Long): Boolean =
    domain == AV_FOUNDATION_ERROR_DOMAIN &&
        (code == AV_ERROR_FILE_FORMAT_NOT_RECOGNIZED || code == AV_ERROR_FAILED_TO_PARSE)
