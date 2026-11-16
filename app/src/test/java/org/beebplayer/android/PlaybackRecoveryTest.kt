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
        assertEquals(PlayerRecovery.AUTO_RETRY, playerRecovery(other, ExoTimeoutException(ExoTimeoutException.TIMEOUT_OPERATION_RELEASE), 1))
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
}
