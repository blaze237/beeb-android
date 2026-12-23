package org.beebplayer.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class LocalStoreTest {
    private val prefs = FakePreferences()
    private val store = LocalStore(prefs)
    private fun ep(id: String) = Programme(id, "Show", "Episode $id", summary = "About $id")
    private val hour = 3_600_000L

    @After fun tearDown() { LocalStore.onUserChange = null }

    @Test fun selfNextIsDroppedOnUpdateAndOnRead() {
        store.update(ep("a"), ep("a"), hour, hour, true)
        assertNull(store.history().single().next)
        val poisoned = JSONObject().put("episode", ep("b").json()).put("next", ep("b").json()).put("position", 1).put("duration", 2)
            .put("completed", true).put("updated", 5)
        prefs.values["history"] = JSONArray(listOf(poisoned)).toString()
        assertNull(store.history().single().next)
        assertTrue(continueWatching(store.history(), 6).isEmpty())
    }

    @Test fun externalChangesAreNoticedAndInstancesShareData() {
        store.update(ep("a"), null, 60_000, hour)
        assertEquals(60_000, LocalStore(prefs).resume(ep("a")))
        val other = FakePreferences()
        assertTrue(LocalStore(other).history().isEmpty())
        LocalStore(other).update(ep("z"), null, 70_000, hour)
        assertEquals(listOf("a"), store.history().map { it.episode.id })
        prefs.values.remove("history")
        assertTrue(store.history().isEmpty())
        prefs.values["history"] = "not json"
        assertTrue(store.history().isEmpty())
    }

    @Test fun cachedListIsReusedUntilTheJsonChanges() {
        store.update(ep("a"), null, 60_000, hour)
        val first = store.history()
        assertSame(first, LocalStore(prefs).history())
        store.update(ep("a"), null, 65_000, hour)
        assertEquals(65_000, store.history().single().position)
    }

    @Test fun unchangedUpdateDoesNotRewrite() {
        store.update(ep("a"), ep("n"), 60_000, hour)
        store.update(ep("b"), ep("n"), 60_000, hour)
        val writes = prefs.writes
        store.update(ep("b"), ep("n"), 60_000, hour)
        assertEquals(writes, prefs.writes)
        store.update(ep("a"), ep("n"), 60_000, hour) // same state, but it is no longer the newest
        assertEquals(writes + 1, prefs.writes)
        store.update(ep("a"), ep("n"), hour, hour, true)
        val ended = prefs.writes
        store.update(ep("a"), ep("n"), hour, hour, true)
        assertEquals(ended, prefs.writes)
        assertEquals(ep("n"), store.history().first { it.episode.id == "a" }.target)
    }

    @Test fun historyKeepsTheLimitAndHomeShowsForty() {
        repeat(SyncMerge.HISTORY_LIMIT + 5) { store.update(ep("e$it"), null, 60_000, hour) }
        assertEquals(SyncMerge.HISTORY_LIMIT, store.history().size)
        assertEquals(CONTINUE_WATCHING_LIMIT, continueWatching(store.history(), System.currentTimeMillis()).size)
        assertTrue(store.history().any { it.episode.id == "e${SyncMerge.HISTORY_LIMIT + 4}" })
        assertFalse(store.history().any { it.episode.id == "e0" })
    }

    @Test fun updateSavedReplacesDetailsInPlace() {
        store.toggle(Programme("a", "A")); store.toggle(Programme("b", "B"))
        val stamps = prefs.values["savedUpdated"]
        var changes = 0; LocalStore.onUserChange = { changes++ }
        store.updateSaved(Programme("a", "A", summary = "New"))
        assertEquals(listOf("b", "a"), store.saved().map { it.id })
        assertEquals("New", store.saved().last().summary)
        assertEquals(stamps, prefs.values["savedUpdated"])
        val writes = prefs.writes
        store.updateSaved(Programme("a", "A", summary = "New"))
        store.updateSaved(Programme("c", "C"))
        assertEquals(writes, prefs.writes); assertEquals(0, changes); assertFalse(store.isSaved(Programme("c", "C")))
    }

    @Test fun subtitlesChoiceCanBeForgotten() {
        store.subtitles(true); assertEquals(true, store.subtitles())
        store.clearSubtitles(); assertNull(store.subtitles())
    }

    @Test fun concurrentUpdatesAreNotLost() {
        val threads = (0 until 4).map { t -> Thread { repeat(20) { LocalStore(prefs).update(ep("t$t-$it"), null, 60_000, hour) } } }
        threads.forEach { it.start() }; threads.forEach { it.join() }
        assertEquals(80, store.history().size)
    }
}
