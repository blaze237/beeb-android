package org.beebplayer.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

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
}
