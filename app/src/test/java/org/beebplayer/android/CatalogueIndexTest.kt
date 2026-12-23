package org.beebplayer.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class CatalogueIndexTest {
    private fun show(id: String, uhd: Boolean = false, hdr: Boolean = false) = Programme(id, "Title $id", uhd = uhd, hdr = hdr)
    private fun seed() = JSONObject().put("shows", JSONArray(listOf(show("s1", uhd = true), show("s2")).map { it.json() }))

    @Test fun storedKnownUhdAvoidsParsingSeed() {
        val snapshot = JSONObject().put("knownUhd", JSONArray(listOf("gone", "a")))
        val items = listOf(show("a", uhd = true), show("b", uhd = true), show("c"))
        val known = CatalogueIndex.knownUhd(snapshot, items) { fail("seed must not be parsed"); error("unreachable") }
        assertEquals(setOf("gone", "a", "b"), known)
    }

    @Test fun legacySnapshotFallsBackToSeedUhdIds() {
        var parsed = 0
        val known = CatalogueIndex.knownUhd(JSONObject(), listOf(show("a", uhd = true), show("c"))) { parsed++; seed() }
        assertEquals(1, parsed)
        assertEquals(setOf("s1", "a"), known)
    }

    @Test fun discoverChangesOnlyWhenUhdOrHdrDiffers() {
        val items = listOf(show("a"), show("b", uhd = true, hdr = false))
        val uhdEpisode = listOf(Programme("e1", "Ep", uhd = true))
        val hdrEpisode = listOf(Programme("e1", "Ep", uhd = true, hdr = true))
        assertNull(CatalogueIndex.discovered(items, show("a"), listOf(Programme("e1", "Ep"))))
        assertNull(CatalogueIndex.discovered(items, show("b"), uhdEpisode))
        assertEquals(listOf(show("a"), show("b", uhd = true, hdr = true)), CatalogueIndex.discovered(items, show("b"), hdrEpisode))
        assertEquals(listOf(show("a", uhd = true), items[1]), CatalogueIndex.discovered(items, show("a"), uhdEpisode))
        val added = CatalogueIndex.discovered(items, show("new"), uhdEpisode)!!
        assertEquals(show("new", uhd = true), added.last())
        assertEquals(3, added.size)
        assertNull(CatalogueIndex.discovered(added, show("new"), uhdEpisode))
    }

    private fun page(letter: String, vararg shows: String) = JSONObject().put("atoz_programmes", JSONObject().put("count", shows.size)
        .put("per_page", 200).put("page", 1).put("elements", JSONArray(shows.map { JSONObject().put("id", it).put("title", "Title $it") }))).toString()
    private fun letterOf(url: String) = url.substringAfter("/atoz/").substringBefore('/')

    @Test fun crawlBlocksNobodyAndKeepsWhatWasDiscoveredMeanwhile() {
        val saved = JSONObject().put("knownUhd", JSONArray()).put("shows", JSONArray(listOf(show("a1"), show("h1", uhd = true, hdr = true)).map { it.json() }))
        val writes = java.util.concurrent.atomic.AtomicInteger(); var last = ""
        val index = CatalogueIndex(saved, { error("seed not needed") }) { writes.incrementAndGet(); last = String(it) }
        val crawling = CountDownLatch(1); val release = CountDownLatch(1)
        val crawl = java.util.concurrent.FutureTask {
            index.refresh { url ->
                val letter = letterOf(url)
                if (letter == "b") { crawling.countDown(); check(release.await(20, TimeUnit.SECONDS)) }
                when (letter) { "a" -> page(letter, "a1"); "h" -> page(letter, "h1"); else -> page(letter) }
            }
        }
        Thread(crawl).start(); assertTrue(crawling.await(5, TimeUnit.SECONDS))
        val others = java.util.concurrent.FutureTask {
            assertFalse(index.refresh { error("no second crawl") })
            val uhd = listOf(Programme("e", "Ep", uhd = true))
            index.discover(show("a1"), uhd); index.discover(show("new"), uhd); index.discover(show("a1"), uhd)
        }
        Thread(others).start(); others.get(5, TimeUnit.SECONDS) // would time out if the crawl held the lock
        assertEquals(2, writes.get())
        release.countDown(); assertTrue(crawl.get(5, TimeUnit.SECONDS))
        assertEquals(setOf("a1", "h1", "new"), index.allUhd().map { it.id }.toSet())
        assertTrue(index.allUhd().first { it.id == "h1" }.hdr)
        assertEquals(setOf("a1", "h1", "new"), JSONObject(last).getJSONArray("knownUhd").let { a -> List(a.length(), a::getString) }.toSet())
        assertFalse(index.needsRefresh())
    }

    @Test fun failedCrawlKeepsTheCatalogueAndAllowsAnother() {
        val index = CatalogueIndex(null, ::seed) { fail("nothing to save") }
        assertTrue(runCatching { index.refresh { error("offline") } }.isFailure)
        assertEquals(listOf("s1"), index.allUhd().map { it.id })
        assertTrue(runCatching { index.refresh { error("offline") } }.exceptionOrNull()?.message == "offline")
    }
}
