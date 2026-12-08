package com.parachord.shared.platform

actual object Log {
    /**
     * Android prints no stack trace at all for an exception caused by an
     * `UnknownHostException` (`Log.getStackTraceString` returns ""), so a sync
     * that lost its network logged a bare "failed" (#957). Then the exception
     * itself goes on the message, credentials redacted.
     */
    internal fun withCause(msg: String, throwable: Throwable?): String {
        if (throwable == null || !causedByUnknownHost(throwable)) return msg
        return "$msg: " + com.parachord.shared.api.SecretRedaction.redactSecrets(throwable.toString())
    }

    private fun causedByUnknownHost(throwable: Throwable): Boolean =
        generateSequence(throwable) { it.cause }.take(16).any { it is java.net.UnknownHostException }

    actual fun d(tag: String, msg: String) { android.util.Log.d(tag, msg) }
    actual fun d(tag: String, msg: String, throwable: Throwable?) { android.util.Log.d(tag, withCause(msg, throwable), throwable) }
    actual fun i(tag: String, msg: String) { android.util.Log.i(tag, msg) }
    actual fun i(tag: String, msg: String, throwable: Throwable?) { android.util.Log.i(tag, withCause(msg, throwable), throwable) }
    actual fun w(tag: String, msg: String) { android.util.Log.w(tag, msg) }
    actual fun w(tag: String, msg: String, throwable: Throwable?) { android.util.Log.w(tag, withCause(msg, throwable), throwable) }
    actual fun e(tag: String, msg: String) { android.util.Log.e(tag, msg) }
    actual fun e(tag: String, msg: String, throwable: Throwable?) { android.util.Log.e(tag, withCause(msg, throwable), throwable) }
}

actual fun randomUUID(): String = java.util.UUID.randomUUID().toString()

actual fun currentTimeMillis(): Long = System.currentTimeMillis()

actual fun nfkd(s: String): String = java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFKD)
