package org.beebplayer.android

import org.junit.Assert.*
import org.junit.Test

class PlaybackMemoryTest {
    @Test fun buffersStayWithinLowMemoryBudget() {
        assertTrue(PlaybackMemory.MIN_BUFFER_MS <= 20_000)
        assertTrue(PlaybackMemory.MAX_BUFFER_MS <= 30_000)
        assertTrue(PlaybackMemory.MIN_BUFFER_MS <= PlaybackMemory.MAX_BUFFER_MS)
        assertEquals(0, PlaybackMemory.BACK_BUFFER_MS)
        assertTrue(PlaybackMemory.TARGET_BUFFER_BYTES <= 32 * 1024 * 1024)
    }

    @Test fun minimumBufferIsHonouredAtRealisticBitrates() {
        // Time wins over size, so the 15s floor is never cut short by the byte target.
        assertTrue(PlaybackMemory.PRIORITIZE_TIME)
        // HD at 8 Mbps fills the whole 30s window inside the byte target.
        assertTrue(PlaybackMemory.bytesFor(8_000_000, PlaybackMemory.MAX_BUFFER_MS) <= PlaybackMemory.TARGET_BUFFER_BYTES)
        // Worst-case UHD (40 Mbps) only buffers to the floor: bounded well under the stock ~50s window.
        val uhdFloor = PlaybackMemory.bytesFor(40_000_000, PlaybackMemory.MIN_BUFFER_MS)
        assertTrue(uhdFloor <= 80L * 1024 * 1024)
        assertTrue(uhdFloor < PlaybackMemory.bytesFor(40_000_000, 50_000) / 2)
    }

    @Test fun loadControlFactoryBuilds() {
        assertNotNull(PlaybackMemory.createLoadControl())
    }
}
