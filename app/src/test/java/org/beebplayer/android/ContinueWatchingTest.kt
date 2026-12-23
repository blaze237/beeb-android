// SPDX-License-Identifier: GPL-3.0-or-later
package org.beebplayer.android

import org.junit.Assert.assertEquals
import org.junit.Test

class ContinueWatchingTest {
    private val day = 24 * 60 * 60_000L
    private val now = 100 * day
    private fun record(id: String, completed: Boolean, next: Programme?, ageDays: Long) =
        Progress(Programme(id, "Show"), next, 1000, 2000, completed, now - ageDays * day)

    @Test fun keepsUnfinishedEpisodesWhateverTheirAge() {
        val old = record("a", completed = false, next = null, ageDays = 365)
        assertEquals(listOf(old), continueWatching(listOf(old), now))
    }

    @Test fun keepsRecentUpNextButDropsStaleOrDeadEnds() {
        val recentUpNext = record("a", completed = true, next = Programme("n", "Show"), ageDays = 3)
        val staleUpNext = record("b", completed = true, next = Programme("m", "Show"), ageDays = UP_NEXT_DAYS + 1)
        val nothingNext = record("c", completed = true, next = null, ageDays = 1)
        assertEquals(listOf(recentUpNext), continueWatching(listOf(recentUpNext, staleUpNext, nothingNext), now))
    }

    @Test fun showsAtMostFortyNewestFirst() {
        val all = (1..60).map { record("e$it", completed = false, next = null, ageDays = it.toLong()) }
        assertEquals(all.take(CONTINUE_WATCHING_LIMIT), continueWatching(all.shuffled(), now))
    }
}
