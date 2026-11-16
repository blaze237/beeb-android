package org.beebplayer.android

import androidx.media3.common.PlaybackException

/** What to do when the player reports an error (UHD->HD fallback is decided by the caller first). */
internal enum class PlayerRecovery { REJOIN_LIVE_EDGE, AUTO_RETRY, SHOW_ERROR }

internal const val MAX_AUTO_RETRIES = 3

/** Backoff before auto-retry number [attempt] (0-based): 1s, 2s, 4s. */
internal fun autoRetryDelayMs(attempt: Int): Long = 1000L shl attempt.coerceIn(0, 4)

/**
 * Decide how to recover from a player error. [attempts] is how many auto-retries have already been made
 * since playback last started playing.
 */
internal fun playerRecovery(errorCode: Int, cause: Throwable?, attempts: Int): PlayerRecovery = when {
    errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW -> PlayerRecovery.REJOIN_LIVE_EDGE
    attempts < MAX_AUTO_RETRIES && isTransientNetworkError(errorCode, cause) -> PlayerRecovery.AUTO_RETRY
    else -> PlayerRecovery.SHOW_ERROR
}

/** Network failures worth retrying silently: offline/timeouts/5xx. 4xx (blocked/expired) and decoder errors are not. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun isTransientNetworkError(errorCode: Int, cause: Throwable?): Boolean {
    var c = cause
    while (c != null) {
        if (c is java.net.UnknownHostException || c is java.net.ConnectException || c is java.net.NoRouteToHostException ||
            c is java.net.SocketTimeoutException || c is androidx.media3.exoplayer.ExoTimeoutException) return true
        if (c is androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException) return c.responseCode >= 500
        c = c.cause
    }
    return errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
        errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ||
        errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS
}
