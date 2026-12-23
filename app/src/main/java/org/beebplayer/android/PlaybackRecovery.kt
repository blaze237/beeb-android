package org.beebplayer.android

import androidx.media3.common.PlaybackException
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoTimeoutException

/** What to do when the player reports an error. */
internal enum class PlayerRecovery { REJOIN_LIVE_EDGE, AUTO_RETRY, RE_RESOLVE, FALL_BACK_TO_HD, SHOW_ERROR }

internal const val MAX_AUTO_RETRIES = 3
/** A slow device can exceed a player-internal timeout once; a second one means this stream is too much for it. */
internal const val MAX_PLAYER_TIMEOUT_RETRIES = 1
/** Playing time after which a recovery counts as successful and the retry budgets start again. */
internal const val RECOVERED_AFTER_MS = 10_000L
/** Signed BBC media URLs expire; one older than this is looked up again rather than reused after a stop. */
internal const val STREAM_FRESH_MS = 30 * 60_000L

/** Backoff before auto-retry number [attempt] (0-based): 1s, 2s, 4s. */
internal fun autoRetryDelayMs(attempt: Int): Long = 1000L shl attempt.coerceIn(0, 4)

/**
 * Decide how to recover from a player error.
 *
 * [attempts] and [reResolved] say what has been tried since playback last made real progress, [uhd] whether the
 * failing stream is UHD, and [offline] whether the device itself has no network. [httpStatus] is the server response behind the error, if any. A network problem never costs the
 * viewer UHD while the device is offline: HD would fail just the same.
 */
internal fun playerRecovery(errorCode: Int, cause: Throwable?, attempts: Int, uhd: Boolean = false,
                            reResolved: Boolean = false, offline: Boolean = false,
                            httpStatus: Int? = httpStatusOf(cause)): PlayerRecovery {
    val lastResort = if (uhd) PlayerRecovery.FALL_BACK_TO_HD else PlayerRecovery.SHOW_ERROR
    return when {
        errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW -> PlayerRecovery.REJOIN_LIVE_EDGE
        isPlayerTimeout(cause) -> if (attempts < MAX_PLAYER_TIMEOUT_RETRIES) PlayerRecovery.AUTO_RETRY else lastResort
        isRejected(httpStatus) -> if (reResolved) lastResort else PlayerRecovery.RE_RESOLVE
        isTransientNetworkError(errorCode, cause, httpStatus) -> when {
            attempts < MAX_AUTO_RETRIES -> PlayerRecovery.AUTO_RETRY
            offline || isOfflineCause(cause) -> PlayerRecovery.SHOW_ERROR
            else -> lastResort
        }
        else -> lastResort
    }
}

/**
 * Where to resume after a failure. Before the media has ever been ready, a reported 0 only means "nothing loaded yet",
 * so the position the session was meant to start from stands.
 */
internal fun recoveryPosition(everReady: Boolean, current: Long, resume: Long): Long =
    if (everReady || current > 0) current.coerceAtLeast(0) else resume

internal fun streamIsStale(resolvedAt: Long, now: Long): Boolean = now - resolvedAt > STREAM_FRESH_MS

private fun causes(error: Throwable?): Sequence<Throwable> = generateSequence(error) { it.cause }.take(10)

/** Media3 giving up on one of its own operations (releasing a codec, detaching a surface), not a network timeout. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun isPlayerTimeout(cause: Throwable?): Boolean = causes(cause).any { it is ExoTimeoutException }

internal fun isOfflineCause(cause: Throwable?): Boolean = causes(cause).any {
    it is java.net.UnknownHostException || it is java.net.ConnectException || it is java.net.NoRouteToHostException
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
private fun httpStatusOf(cause: Throwable?): Int? =
    causes(cause).filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()?.responseCode

/** 408 and 429 ask for a later retry of the same request; any other 4xx means this URL is no longer accepted. */
private fun isRejected(status: Int?): Boolean = status != null && status in 400..499 && status != 408 && status != 429

/** Network failures worth retrying silently: offline, timeouts, 5xx. Rejected URLs and decoder errors are not. */
internal fun isTransientNetworkError(errorCode: Int, cause: Throwable?, httpStatus: Int? = httpStatusOf(cause)): Boolean {
    if (isOfflineCause(cause) || causes(cause).any { it is java.net.SocketTimeoutException }) return true
    if (httpStatus != null) return !isRejected(httpStatus)
    return errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
        errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ||
        errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS
}
