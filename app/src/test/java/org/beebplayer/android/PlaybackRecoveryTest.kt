package org.beebplayer.android

import androidx.media3.common.PlaybackException
import androidx.media3.exoplayer.ExoTimeoutException
import org.junit.Assert.*
import org.junit.Test

class PlaybackRecoveryTest {
    @Test fun behindLiveWindowRejoinsLiveEdgeSilently() {
        assertEquals(PlayerRecovery.REJOIN_LIVE_EDGE, playerRecovery(PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW, null, 0))
        assertEquals(PlayerRecovery.REJOIN_LIVE_EDGE, playerRecovery(PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW, null, MAX_AUTO_RETRIES))
    }

    @Test fun transientNetworkErrorsAutoRetryThenShowError() {
        for (code in listOf(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT, PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS)) {
            for (attempt in 0 until MAX_AUTO_RETRIES) assertEquals(PlayerRecovery.AUTO_RETRY, playerRecovery(code, null, attempt))
            assertEquals(PlayerRecovery.SHOW_ERROR, playerRecovery(code, null, MAX_AUTO_RETRIES))
        }
    }

    @Test fun networkCausesAreTransient() {
        val other = PlaybackException.ERROR_CODE_UNSPECIFIED
        assertEquals(PlayerRecovery.AUTO_RETRY, playerRecovery(other, RuntimeException(java.net.UnknownHostException("x")), 0))
        assertEquals(PlayerRecovery.AUTO_RETRY, playerRecovery(other, java.net.SocketTimeoutException(), 2))
    }

    @Test fun decoderAndUnknownErrorsShowErrorImmediately() {
        assertEquals(PlayerRecovery.SHOW_ERROR, playerRecovery(PlaybackException.ERROR_CODE_DECODER_INIT_FAILED, null, 0))
        assertEquals(PlayerRecovery.SHOW_ERROR, playerRecovery(PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED, null, 0))
        assertEquals(PlayerRecovery.SHOW_ERROR, playerRecovery(PlaybackException.ERROR_CODE_UNSPECIFIED, RuntimeException(), 0))
    }

    @Test fun backoffDoubles() {
        assertEquals(listOf(1000L, 2000L, 4000L), (0 until MAX_AUTO_RETRIES).map(::autoRetryDelayMs))
    }

    private val networkFailed = PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
    private val badStatus = PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS

    @Test fun uhdSurvivesTransientErrorsAndFallsBackOnlyWhenRetriesRunOut() {
        val timeout = java.net.SocketTimeoutException()
        for (attempt in 0 until MAX_AUTO_RETRIES) assertEquals(PlayerRecovery.AUTO_RETRY, playerRecovery(networkFailed, timeout, attempt, uhd = true))
        assertEquals(PlayerRecovery.FALL_BACK_TO_HD, playerRecovery(networkFailed, timeout, MAX_AUTO_RETRIES, uhd = true))
        assertEquals(PlayerRecovery.SHOW_ERROR, playerRecovery(networkFailed, timeout, MAX_AUTO_RETRIES))
    }

    @Test fun offlineKeepsUhdForRetry() {
        assertEquals(PlayerRecovery.SHOW_ERROR, playerRecovery(networkFailed, java.net.UnknownHostException(), MAX_AUTO_RETRIES, uhd = true))
        assertEquals(PlayerRecovery.SHOW_ERROR, playerRecovery(networkFailed, java.net.SocketTimeoutException(), MAX_AUTO_RETRIES, uhd = true, offline = true))
    }

    @Test fun decoderErrorsFallBackToHdAtOnce() {
        assertEquals(PlayerRecovery.FALL_BACK_TO_HD, playerRecovery(PlaybackException.ERROR_CODE_DECODER_INIT_FAILED, null, 0, uhd = true))
        assertEquals(PlayerRecovery.FALL_BACK_TO_HD, playerRecovery(PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES, null, 0, uhd = true, offline = true))
    }

    @Test fun rejectedUrlIsResolvedAgainOnce() {
        for (status in listOf(401, 403, 404, 410)) {
            assertEquals(PlayerRecovery.RE_RESOLVE, playerRecovery(badStatus, null, 0, uhd = true, httpStatus = status))
            assertEquals(PlayerRecovery.RE_RESOLVE, playerRecovery(badStatus, null, MAX_AUTO_RETRIES, httpStatus = status))
            assertEquals(PlayerRecovery.FALL_BACK_TO_HD, playerRecovery(badStatus, null, 0, uhd = true, reResolved = true, httpStatus = status))
            assertEquals(PlayerRecovery.SHOW_ERROR, playerRecovery(badStatus, null, 0, reResolved = true, httpStatus = status))
        }
        for (status in listOf(408, 429, 500, 503)) assertEquals(PlayerRecovery.AUTO_RETRY, playerRecovery(badStatus, null, 0, uhd = true, httpStatus = status))
    }

    @Test fun playerTimeoutIsNotANetworkErrorAndGetsOneRetry() {
        val timeout = ExoTimeoutException(ExoTimeoutException.TIMEOUT_OPERATION_DETACH_SURFACE)
        val code = PlaybackException.ERROR_CODE_TIMEOUT
        assertFalse(isTransientNetworkError(code, timeout))
        assertEquals(PlayerRecovery.AUTO_RETRY, playerRecovery(code, timeout, 0, uhd = true))
        assertEquals(PlayerRecovery.FALL_BACK_TO_HD, playerRecovery(code, timeout, 1, uhd = true))
        assertEquals(PlayerRecovery.SHOW_ERROR, playerRecovery(code, timeout, 1))
    }

    @Test fun recoveryContinuesWherePlaybackFailed() {
        assertEquals(900_000, recoveryPosition(true, 900_000, 60_000))
        assertEquals("a rewind to the start counts", 0, recoveryPosition(true, 0, 60_000))
        assertEquals("nothing played yet", 60_000, recoveryPosition(false, 0, 60_000))
        assertEquals("a seek before the first frame counts", 70_000, recoveryPosition(false, 70_000, 60_000))
    }

    @Test fun streamsGoStaleAfterHalfAnHour() {
        assertFalse(streamIsStale(1_000, 1_000 + 30 * 60_000L))
        assertTrue(streamIsStale(1_000, 1_001 + 30 * 60_000L))
    }
}
