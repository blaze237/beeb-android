package org.beebplayer.android

import org.junit.Assert.*
import org.junit.Test

class PlayerInputTest {
    @Test fun tapSeeksTenSecondsAndAHoldAccelerates() {
        assertEquals(10_000, seekStepMs(0))
        val steps = (0..200).map(::seekStepMs)
        assertEquals(listOf(10_000L, 20_000L, 30_000L, 60_000L), steps.distinct())
        assertEquals(steps.sorted(), steps)
    }

    @Test fun seekTargetStaysInsideTheProgramme() {
        assertEquals(70_000, seekTarget(60_000, true, 10_000, 100_000))
        assertEquals(50_000, seekTarget(60_000, false, 10_000, 100_000))
        assertEquals(100_000, seekTarget(60_000, true, 60_000, 100_000))
        assertEquals(0, seekTarget(5_000, false, 10_000, 100_000))
        // Media3 reports an unknown duration as a large negative value.
        assertEquals(70_000, seekTarget(60_000, true, 10_000, Long.MIN_VALUE + 1))
    }

    @Test fun autoplayStopsWhenDisabledDeclinedOrUnattended() {
        assertTrue(autoplayAllowed(enabled = true, hasNext = true, consecutive = 0, cancelled = false))
        assertTrue(autoplayAllowed(enabled = true, hasNext = true, consecutive = MAX_AUTOPLAYS - 1, cancelled = false))
        assertFalse(autoplayAllowed(enabled = true, hasNext = true, consecutive = MAX_AUTOPLAYS, cancelled = false))
        assertFalse(autoplayAllowed(enabled = false, hasNext = true, consecutive = 0, cancelled = false))
        assertFalse(autoplayAllowed(enabled = true, hasNext = false, consecutive = 0, cancelled = false))
        assertFalse(autoplayAllowed(enabled = true, hasNext = true, consecutive = 0, cancelled = true))
    }

    @Test fun channelsWrapAround() {
        assertEquals(1, wrapChannel(0, 1, 5))
        assertEquals(4, wrapChannel(0, -1, 5))
        assertEquals(0, wrapChannel(4, 1, 5))
        assertEquals(2, wrapChannel(1, 11, 5))
        // The current channel is not in the list: up starts at the first, down at the last.
        assertEquals(0, wrapChannel(-1, 1, 5))
        assertEquals(4, wrapChannel(-1, -1, 5))
        assertEquals(-1, wrapChannel(0, 1, 0))
    }

    @Test fun liveHeadingNamesProgrammeAndChannelOnce() {
        assertEquals("News at Ten · BBC One", liveHeading("News at Ten", "BBC One"))
        assertEquals("BBC One", liveHeading("BBC One", "BBC One"))
        assertEquals("BBC One", liveChannelName(liveHeading("Sport · Final", "BBC One")))
        assertEquals("", liveChannelName("BBC Live"))
    }
}
