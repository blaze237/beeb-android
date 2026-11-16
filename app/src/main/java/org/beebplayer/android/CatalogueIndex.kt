// SPDX-License-Identifier: GPL-3.0-or-later
package org.beebplayer.android

import android.content.Context
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject

/**
 * Full title index shared with the tvOS port. Refreshes are transactional and never replace it with an incomplete crawl.
 *
 * Loading parses a multi-megabyte JSON file, so construction must never happen on the main thread: use [get] from a
 * background thread (it is cached per process) and [peek] on the main thread to check whether it is ready.
 */
class CatalogueIndex private constructor(context: Context) {
    private val file = AtomicFile(context.filesDir.resolve("catalogue-v1.json"))
    private val knownUhd: MutableSet<String>
    @Volatile private var items: List<Programme>
    @Volatile private var updated: Long
    init {
        val saved = runCatching { file.openRead().bufferedReader().use { JSONObject(it.readText()) }.also { require(it.list("shows").isNotEmpty()) } }.getOrNull()
        // The 1.1 MB bundled seed is only parsed when there is no usable snapshot, or an older snapshot without its own UHD list.
        var seed: JSONObject? = null
        fun seed() = seed ?: context.assets.open("catalogue-seed.json").bufferedReader().use { JSONObject(it.readText()) }.also { seed = it }
        val snapshot = saved ?: seed()
        items = snapshot.list("shows").map(Programme::restore)
        updated = snapshot.optLong("updated")
        knownUhd = knownUhd(snapshot, items, ::seed)
    }
    fun needsRefresh() = System.currentTimeMillis()-updated > 24*60*60_000L
    fun allUhd() = items.filter { it.uhd }.sortedBy { normal(it.title) }
    @Volatile private var searchSource: List<Programme>? = null
    @Volatile private var searchEntries = emptyList<CatalogueSearch.Entry>()
    private val searchLock = Any()
    private fun indexed(): List<CatalogueSearch.Entry> = synchronized(searchLock) {
        val current=items
        if(searchSource !== current) {
            val next=CatalogueSearch.index(current)
            searchEntries=next; searchSource=current
        }
        searchEntries
    }
    fun search(query: String): List<Programme> = CatalogueSearch.search(indexed(), query)
    /** Records a show found to have UHD episodes. Only rewrites the saved catalogue when the show's UHD/HDR state actually changed. */
    @Synchronized fun discover(show: Programme, episodes: List<Programme>) {
        val next=discovered(items,show,episodes) ?: return
        val newId=knownUhd.add(show.id)
        try { save(next,updated) } catch(e: Exception) { if(newId) knownUhd.remove(show.id); throw e }
        items=next
    }
    @Synchronized fun refresh(api: BbcApi) {
        val result=linkedMapOf<String,Programme>()
        for(letter in listOf("0-9")+('a'..'z').map(Char::toString)) {
            var number=1; var total: Int?=null; val seen=mutableSetOf<String>()
            while(true) {
                check(number<=100) { "Catalogue paging limit reached" }
                val page=JSONObject(api.get("https://ibl.api.bbc.co.uk/ibl/v1/atoz/$letter/programmes?page=$number&per_page=200")).getJSONObject("atoz_programmes")
                val count=page.getInt("count"); val per=page.getInt("per_page")
                check(page.getInt("page")==number && per in 1..200 && (total==null || total==count)) { "BBC catalogue changed; saved catalogue retained" }
                total=count
                val entries=page.list("elements").map(Programme::show)
                check(entries.size<=per)
                val fresh=entries.filter { seen.add(it.id) }
                fresh.forEach { result[it.id]=it.copy(uhd=it.uhd || it.id in knownUhd) }
                if(number*per>=count) { check(seen.size==count) { "Incomplete BBC catalogue; saved catalogue retained" }; break }
                check(fresh.isNotEmpty()) { "BBC catalogue stopped early" }; number++
            }
        }
        check(result.isNotEmpty()) { "Empty catalogue; saved catalogue retained" }
        val next=result.values.toList(); val now=System.currentTimeMillis()
        knownUhd.addAll(next.filter { it.uhd }.map { it.id })
        save(next,now); items=next; updated=now
    }
    private fun save(shows: List<Programme>, time: Long) {
        val bytes=JSONObject().put("updated",time).put(KNOWN_UHD,JSONArray(knownUhd.sorted())).put("shows",JSONArray(shows.map { it.json() })).toString().toByteArray()
        val out=file.startWrite()
        try { out.write(bytes); file.finishWrite(out) } catch(e: Exception) { file.failWrite(out); throw e }
    }
    companion object {
        private const val KNOWN_UHD = "knownUhd"
        @Volatile private var shared: CatalogueIndex? = null
        private val lock = Any()
        /** The process-wide index, loading it on first use. Blocks while loading: never call on the main thread. */
        fun get(context: Context): CatalogueIndex = shared ?: synchronized(lock) { shared ?: CatalogueIndex(context.applicationContext).also { shared = it } }
        /** The index if it has already been loaded; never blocks. */
        fun peek(): CatalogueIndex? = shared
        fun normal(s: String)=CatalogueSearch.normal(s)
        /**
         * Programme ids known to have UHD versions. Snapshots written by this version store the set directly; older
         * snapshots (and the seed itself) lack it, so the seed's UHD flags are used then. Ids already flagged UHD in
         * [items] are always included.
         */
        internal fun knownUhd(snapshot: JSONObject, items: List<Programme>, seed: () -> JSONObject): MutableSet<String> {
            val known = linkedSetOf<String>()
            val stored = snapshot.optJSONArray(KNOWN_UHD)
            if(stored != null) for(i in 0 until stored.length()) stored.optString(i).takeIf { it.isNotEmpty() }?.let(known::add)
            else seed().list("shows").filter { it.optBoolean("uhd") }.mapTo(known) { it.text("id") }
            items.filter { it.uhd }.mapTo(known) { it.id }
            return known
        }
        /** The catalogue after discovering [show]'s UHD episodes, or null when nothing would change (so no save is needed). */
        internal fun discovered(items: List<Programme>, show: Programme, episodes: List<Programme>): List<Programme>? {
            if(episodes.none { it.uhd }) return null
            val hdr=episodes.any { it.hdr }
            val existing=items.firstOrNull { it.id==show.id }
            if(existing!=null && existing.uhd && existing.hdr==hdr) return null
            val p=show.copy(uhd=true,hdr=hdr)
            return if(existing==null) items+p else items.map { if(it.id==p.id) p else it }
        }
    }
}
