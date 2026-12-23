package org.beebplayer.android

import org.junit.Assert.*
import org.junit.Test

class LiveHomeBackoffTest {
    private val minute = 60_000L
    @Test fun failuresBackOffAndAreCapped() {
        val at = 1_000_000L
        fun due(afterMinutes: Long, failures: Int) = LiveHomeChannels.attemptDue(at + afterMinutes * minute, at, failures)
        assertTrue(due(0, 0))
        assertFalse(due(14, 1)); assertTrue(due(15, 1))
        assertFalse(due(29, 2)); assertTrue(due(30, 2))
        assertFalse(due(479, 50)); assertTrue(due(480, 50))
        assertTrue("a clock set back must not block", due(-5, 3))
    }
}
