// SPDX-License-Identifier: GPL-3.0-or-later
package org.beebplayer.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncMergeTest {
    private val now = 1_000_000_000_000L
    private fun ep(id: String) = Programme(id, "Show", "Episode $id")
    private fun watched(id: String, position: Long, at: Long) = Progress(ep(id), null, position, 3_600_000, false, at)

    @Test fun newestProgressPerEpisodeWinsFromEitherSide() {
        val tv1 = SyncState(history = listOf(watched("a", 100_000, now - 10), watched("b", 500_000, now - 1)))
        val tv2 = SyncState(history = listOf(watched("a", 900_000, now - 5), watched("c", 50_000, now - 20)))
        val merged = SyncMerge.merge(tv1, tv2, now)
        assertEquals(listOf("b", "a", "c"), merged.history.map { it.episode.id })
        assertEquals(900_000, merged.history.first { it.episode.id == "a" }.position)
    }

    @Test fun removalBeatsOlderCopyButNotALaterRewatch() {
        val other = SyncState(history = listOf(watched("a", 100_000, now - 100), watched("b", 100_000, now - 1)))
        val here = SyncState(historyRemoved = mapOf("a" to now - 50, "b" to now - 50))
        val merged = SyncMerge.merge(here, other, now)
        assertEquals(listOf("b"), merged.history.map { it.episode.id })
        assertEquals(setOf("a", "b"), merged.historyRemoved.keys)
    }

    @Test fun unsavedOnOneTvStaysUnsavedButReSavingWins() {
        val show = Programme("s", "Show")
        val legacy = SyncState(saved = listOf(SavedEntry(show, 0)))
        val unsaved = SyncState(savedRemoved = mapOf("s" to now - 10))
        assertTrue(SyncMerge.merge(legacy, unsaved, now).saved.isEmpty())
        val resaved = SyncState(saved = listOf(SavedEntry(show, now - 1)))
        assertEquals(listOf("s"), SyncMerge.merge(resaved, unsaved, now).saved.map { it.show.id })
    }

    @Test fun oldTombstonesArePrunedAndHistoryIsCapped() {
        val old = SyncState(historyRemoved = mapOf("gone" to now - (SyncMerge.TOMBSTONE_DAYS + 1) * 86_400_000L))
        assertTrue(SyncMerge.merge(old, SyncState(), now).historyRemoved.isEmpty())
        val many = SyncState(history = (1..SyncMerge.HISTORY_LIMIT + 20).map { watched("e$it", 10_000, now - it) })
        assertEquals(SyncMerge.HISTORY_LIMIT, SyncMerge.merge(many, SyncState(), now).history.size)
    }

    @Test fun roundTripsThroughJsonAndIsIdempotent() {
        val state = SyncState(listOf(watched("a", 1, now)), mapOf("z" to now, "y" to now - 1), listOf(SavedEntry(Programme("s", "Show"), now)), mapOf("t" to now))
        val parsed = SyncMerge.parse(JSONObject(state.json().toString()))
        assertTrue(SyncMerge.same(state, parsed))
        assertTrue(SyncMerge.same(state, SyncMerge.merge(state, parsed, now)))
    }

    @Test(expected = SyncMerge.NewerFormatException::class) fun refusesNewerFormat() { SyncMerge.parse(JSONObject().put("version", SyncMerge.VERSION + 1)) }

    @Test fun githubResponses() {
        assertEquals(GitHubSync.Poll.Pending, GitHubSync.parsePoll(JSONObject().put("error", "authorization_pending")))
        assertEquals(GitHubSync.Poll.SlowDown, GitHubSync.parsePoll(JSONObject().put("error", "slow_down")))
        assertEquals(GitHubSync.Poll.Token("t"), GitHubSync.parsePoll(JSONObject().put("access_token", "t")))
        assertTrue(GitHubSync.parsePoll(JSONObject().put("error", "access_denied")) is GitHubSync.Poll.Failed)
        val code = GitHubSync.parseDeviceCode(JSONObject().put("device_code", "d").put("user_code", "ABCD-1234").put("verification_uri", "https://github.com/login/device").put("interval", 5).put("expires_in", 899))
        assertEquals("ABCD-1234", code.userCode)
        val gists = JSONArray().put(JSONObject().put("id", "x").put("files", JSONObject().put("notes.txt", JSONObject())))
            .put(JSONObject().put("id", "y").put("files", JSONObject().put(GitHubSync.FILE, JSONObject())))
        assertEquals("y", GitHubSync.findSyncGist(gists))
        assertNull(GitHubSync.findSyncGist(JSONArray()))
    }

    @Test fun olderVersionTrimmingTheGistLosesNothingHere() {
        val here = SyncState(history = (1..120).map { watched("e$it", 10_000, now - it) })
        val trimmed = SyncState(history = here.history.take(39) + watched("other", 5_000, now - 60))
        val merged = SyncMerge.merge(here, trimmed, now)
        assertEquals(121, merged.history.size)
        assertTrue(merged.history.containsAll(here.history))
        assertTrue(SyncMerge.needsUpload(trimmed, merged)) // the full list goes back to the gist
        assertTrue(SyncMerge.same(merged, SyncMerge.merge(merged, trimmed, now)))
    }

    @Test fun selfNextIsRepairedFromTheGistAndInMerges() {
        val poisoned = Progress(ep("a"), ep("a"), 100, 100, true, now)
        val state = SyncState(history = listOf(poisoned))
        assertNull(SyncMerge.parse(JSONObject(state.json().toString())).history.single().next)
        assertNull(SyncMerge.merge(state, SyncState(), now).history.single().next)
        val good = poisoned.copy(next = ep("b"))
        assertEquals(good, SyncMerge.merge(SyncState(history = listOf(good)), SyncState(), now).history.single())
    }

    @Test fun refreshedSavedDetailsAloneAreNotUploaded() {
        val gist = SyncState(saved = listOf(SavedEntry(Programme("s", "Show"), 5)))
        val here = SyncState(saved = listOf(SavedEntry(Programme("s", "Show", summary = "Fresh"), 5)))
        val merged = SyncMerge.merge(here, gist, now)
        assertEquals("Fresh", merged.saved.single().show.summary)
        assertEquals(false, SyncMerge.needsUpload(gist, merged))
        assertTrue(SyncMerge.needsUpload(gist, merged.copy(savedRemoved = mapOf("x" to now))))
        assertTrue(SyncMerge.needsUpload(gist, SyncState(saved = listOf(SavedEntry(Programme("s", "Show"), 6)))))
    }
}
