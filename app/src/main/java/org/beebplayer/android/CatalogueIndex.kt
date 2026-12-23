// SPDX-License-Identifier: GPL-3.0-or-later
package org.beebplayer.android

import android.content.Context
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Full title index shared with the tvOS port. Refreshes are transactional and never replace it with an incomplete crawl.
 * The crawl itself holds no lock; only merging, saving and publishing a new list are serialised.
 *
 * Loading parses a multi-megabyte JSON file, so construction must never happen on the main thread: use [get] from a
 * background thread (it is cached per process) and [peek] on the main thread to check whether it is ready.
 */
class CatalogueIndex internal constructor(saved: JSONObject?, loadSeed: () -> JSONObject, private val write: (ByteArray) -> Unit) {
    private val knownUhd: MutableSet<String> // guarded by this
    // Shows found to be UHD while a crawl is running, which its results may lack. Guarded by this.
    private val foundDuringCrawl = linkedMapOf<String, Programme>()
    private val crawling = AtomicBoolean()
    @Volatile private var items: List<Programme>
    @Volatile private var updated: Long
    init {
        // The 1.1 MB bundled seed is only parsed when there is no usable snapshot, or an older snapshot without its own UHD list.
        var seed: JSONObject? = null
        fun seed() = seed ?: loadSeed().also { seed = it }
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
    fun discover(show: Programme, episodes: List<Programme>) {
        // The usual case, nothing new, is decided without waiting for a commit in progress.
        if(discovered(items,show,episodes)==null) return
        synchronized(this) {
            val next=discovered(items,show,episodes) ?: return
            val newId=knownUhd.add(show.id)
            try { save(next,updated) } catch(e: Exception) { if(newId) knownUhd.remove(show.id); throw e }
            items=next
            if(crawling.get()) next.firstOrNull { it.id==show.id }?.let { foundDuringCrawl[it.id]=it }
        }
    }
    /** Replaces the catalogue with a complete crawl. Returns false at once, doing nothing, if a crawl is already running. */
    fun refresh(api: BbcApi): Boolean = refresh { api.get(it) }
    internal fun refresh(fetch: (String) -> String): Boolean {
        if(!crawling.compareAndSet(false,true)) return false
        try {
            commit(crawl(fetch))
            return true
        } finally {
            synchronized(this) { foundDuringCrawl.clear(); crawling.set(false) }
        }
    }
    private fun crawl(fetch: (String) -> String): Collection<Programme> {
        val result=linkedMapOf<String,Programme>()
        for(letter in listOf("0-9")+('a'..'z').map(Char::toString)) {
            var number=1; var total: Int?=null; val seen=mutableSetOf<String>()
            while(true) {
                check(number<=100) { "Catalogue paging limit reached" }
                val page=JSONObject(fetch("https://ibl.api.bbc.co.uk/ibl/v1/atoz/$letter/programmes?page=$number&per_page=200")).getJSONObject("atoz_programmes")
                val count=page.getInt("count"); val per=page.getInt("per_page")
                check(page.getInt("page")==number && per in 1..200 && (total==null || total==count)) { "BBC catalogue changed; saved catalogue retained" }
                total=count
                val entries=page.list("elements").map(Programme::show)
                check(entries.size<=per)
                val fresh=entries.filter { seen.add(it.id) }
                fresh.forEach { result[it.id]=it }
                if(number*per>=count) { check(seen.size==count) { "Incomplete BBC catalogue; saved catalogue retained" }; break }
                check(fresh.isNotEmpty()) { "BBC catalogue stopped early" }; number++
            }
        }
        check(result.isNotEmpty()) { "Empty catalogue; saved catalogue retained" }
        return result.values
    }
    @Synchronized private fun commit(crawled: Collection<Programme>) {
        // The A-Z listing does not reliably flag UHD, and never HDR: keep what is already known, including finds made during the crawl.
        val hdr=items.filter { it.hdr }.mapTo(hashSetOf()) { it.id }
        val ids=crawled.mapTo(hashSetOf()) { it.id }
        val next=crawled.map {
            val uhd=it.uhd || it.id in knownUhd
            it.copy(uhd=uhd,hdr=it.hdr || uhd && it.id in hdr)
        }+foundDuringCrawl.values.filter { it.id !in ids }
        val now=System.currentTimeMillis()
        next.filter { it.uhd }.mapTo(knownUhd) { it.id }
        save(next,now); items=next; updated=now
    }
    private fun save(shows: List<Programme>, time: Long) =
        write(JSONObject().put("updated",time).put(KNOWN_UHD,JSONArray(knownUhd.sorted())).put("shows",JSONArray(shows.map { it.json() })).toString().toByteArray())
    companion object {
        private const val KNOWN_UHD = "knownUhd"
        @Volatile private var shared: CatalogueIndex? = null
        private val lock = Any()
        /** The process-wide index, loading it on first use. Blocks while loading: never call on the main thread. */
        fun get(context: Context): CatalogueIndex = shared ?: synchronized(lock) { shared ?: load(context.applicationContext).also { shared = it } }
        private fun load(context: Context): CatalogueIndex {
            val file = AtomicFile(context.filesDir.resolve("catalogue-v1.json"))
            val saved = runCatching {
                file.openRead().bufferedReader().use { JSONObject(it.readText()) }.also { require(it.list("shows").isNotEmpty()) }
            }.getOrNull()
            return CatalogueIndex(saved, { context.assets.open("catalogue-seed.json").bufferedReader().use { JSONObject(it.readText()) } }) { bytes ->
                val out=file.startWrite()
                try { out.write(bytes); file.finishWrite(out) } catch(e: Exception) { file.failWrite(out); throw e }
            }
        }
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
