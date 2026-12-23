package org.beebplayer.android

import androidx.media3.exoplayer.source.MediaPeriod
import org.junit.Assert.*
import org.junit.Test

class PlaybackMemoryTest {
    @Test fun buffersStayWithinLowMemoryBudget() {
        assertTrue(PlaybackMemory.MIN_BUFFER_MS <= 20_000)
        assertTrue(PlaybackMemory.MAX_BUFFER_MS <= 30_000)
        assertTrue(PlaybackMemory.MIN_BUFFER_MS <= PlaybackMemory.MAX_BUFFER_MS)
        assertTrue(PlaybackMemory.TARGET_BUFFER_BYTES <= 32 * 1024 * 1024)
    }

    @Test fun backBufferCoversOneRewindInsideTheSameByteTarget() {
        assertTrue(PlaybackMemory.BACK_BUFFER_MS > SEEK_BAR_STEP_MS)
        // HD at 8 Mbps: the back buffer, one 4s GOP before it and the forward floor together stay under the target.
        val held = PlaybackMemory.BACK_BUFFER_MS + 4_000 + PlaybackMemory.MIN_BUFFER_MS
        assertTrue(PlaybackMemory.bytesFor(8_000_000, held) <= PlaybackMemory.TARGET_BUFFER_BYTES)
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

    @Test fun uhdPeriodDiscardsUpToThePlayingPosition() {
        val calls = mutableListOf<Pair<Long, Boolean>>()
        val child = java.lang.reflect.Proxy.newProxyInstance(javaClass.classLoader, arrayOf(MediaPeriod::class.java)) { _, method, args ->
            if (method.name == "discardBuffer") calls += args[0] as Long to args[1] as Boolean
            null
        } as MediaPeriod
        val backBufferUs = PlaybackMemory.BACK_BUFFER_MS * 1000L
        val period = NoBackBufferSource.Period(child, backBufferUs)
        // The player's regular trim already has its back buffer taken off; its emergency trim has not.
        period.discardBuffer(60_000_000 - backBufferUs, true)
        period.discardBuffer(60_000_000, false)
        assertEquals(listOf(60_000_000L to false, 60_000_000L to false), calls)
    }
}
