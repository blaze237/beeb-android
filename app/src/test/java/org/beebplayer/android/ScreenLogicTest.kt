// SPDX-License-Identifier: GPL-3.0-or-later
package org.beebplayer.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenLogicTest {
    private fun ep(series: Int, number: Int) =
        Programme("s${series}e$number", "Show", showId = "show", series = "Series $series", position = number)
    private fun series(number: Int, count: Int) = (1..count).map { ep(number, it) }
    private fun record(p: Programme, completed: Boolean = false, next: Programme? = null, updated: Long = 1) =
        Progress(p, next, 1000, 2000, completed, updated)
    private val episodes = series(1, 3) + series(2, 65)

    @Test fun nextIsNeverTheEpisodeBeingPlayed() {
        assertNull(cardNext(record(ep(1, 1), completed = true, next = ep(1, 2))))
        assertEquals(ep(1, 2), cardNext(record(ep(1, 1), next = ep(1, 2))))
        assertNull(cardNext(record(ep(1, 1), next = ep(1, 1))))
        assertNull(nextAfter(ep(1, 1), null))
    }

    @Test fun followingEpisodeCrossesSeriesAndNeedsAnOrder() {
        assertEquals("s2e1", followingEpisode(episodes, ep(1, 3))?.id)
        assertNull(followingEpisode(episodes, ep(2, 65)))
        assertNull(followingEpisode(episodes, ep(9, 9)))
        val unordered = listOf(Programme("a", "Show"), Programme("b", "Show"))
        assertNull(followingEpisode(unordered, unordered[0]))
    }

    @Test fun opensAtTheEpisodeInProgress() {
        val history = listOf(record(ep(1, 1), updated = 5), record(ep(2, 31), updated = 9))
        assertEquals(EpisodeSpot("Series 2", 2, "s2e31"), openingSpot("show", episodes, history, false))
        assertEquals(1, openingSpot("show", episodes, listOf(record(ep(2, 60))), true)?.page)
        assertEquals(3, openingSpot("show", episodes, listOf(record(ep(2, 1))), true)?.page)
    }

    @Test fun finishedEpisodeOpensAtTheOneAfterIt() {
        val spot = EpisodeSpot("Series 2", 1, "s2e1")
        assertEquals(spot, openingSpot("show", episodes, listOf(record(ep(1, 3), true, ep(2, 1))), false))
        // No next was known when it finished: use the natural order.
        assertEquals(spot, openingSpot("show", episodes, listOf(record(ep(1, 3), true)), false))
        val last = listOf(record(ep(2, 65), true))
        assertEquals(EpisodeSpot("Series 2", 3, "s2e65"), openingSpot("show", episodes, last, false))
    }

    @Test fun openingSpotCopesWithMissingEpisodesAndOtherShows() {
        assertNull(openingSpot("show", episodes, emptyList(), false))
        val other = Programme("zz", "Other", showId = "other", series = "Series 2")
        assertNull(openingSpot("show", episodes, listOf(record(other)), false))
        assertEquals(EpisodeSpot("Series 2", 1, null), openingSpot("show", episodes, listOf(record(ep(2, 99))), false))
        assertNull(openingSpot("show", episodes, listOf(record(ep(7, 1))), false))
        assertNull(openingSpot("show", emptyList(), listOf(record(ep(1, 1))), false))
    }

    @Test fun displayOrderReversesTheWholeSeries() {
        assertEquals(listOf("s1e3", "s1e2", "s1e1"), displayOrder(series(1, 3), true).map { it.id })
        assertEquals(series(1, 3), displayOrder(series(1, 3), false))
    }

    @Test fun savedShowsTakeEpisodeArtOnlyWhenTheyHaveNone() {
        val episode = Programme("e", "Show", summary = "episode", image = "episode.jpg", showId = "show")
        val blank = Programme("show", "Show")
        val full = blank.copy(summary = "show", image = "show.jpg")
        assertEquals(blank.copy(summary = "episode", image = "episode.jpg"), completeShow(blank, episode))
        assertEquals(full, completeShow(full, episode))
        assertEquals(blank, completeShow(blank, null))
        assertEquals(full, repairedSave(listOf(blank), full))
        assertNull(repairedSave(listOf(full), full.copy(image = "new.jpg")))
        assertNull(repairedSave(listOf(blank), blank))
        assertNull(repairedSave(emptyList(), full))
    }

    @Test fun subtitleSettingCyclesThroughAllThree() {
        assertEquals(true, nextSubtitleSetting(null))
        assertEquals(false, nextSubtitleSetting(true))
        assertNull(nextSubtitleSetting(false))
        assertEquals("Subtitles: Follow TV setting", subtitleSettingText(null))
    }

    @Test fun homeRefreshesWhenOldOrOfflineWithoutHammering() {
        val start = 1_000_000L
        assertFalse(homeRefreshDue(start + HOME_MAX_AGE_MS, start, start, false))
        assertTrue(homeRefreshDue(start + HOME_MAX_AGE_MS + 1, start, start, false))
        assertFalse(homeRefreshDue(start + 1000, start, start, true))
        assertTrue(homeRefreshDue(start + HOME_RETRY_MS, start, start, true))
        assertTrue(homeRefreshDue(start + 1000, start, 0, true))
        assertFalse(homeRefreshDue(start + 1000, start, 0, false))
        val old = start + HOME_MAX_AGE_MS + 5000
        assertFalse(homeRefreshDue(old, start, old - 1000, false))
    }
}
