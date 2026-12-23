// SPDX-License-Identifier: GPL-3.0-or-later
package org.beebplayer.android

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

data class Progress(val episode: Programme, val next: Programme?, val position: Long, val duration: Long, val completed: Boolean, val updated: Long) {
    val target get() = if (completed) next else episode
    fun json() = JSONObject().put("episode", episode.json()).put("next", next?.json()).put("position", position).put("duration", duration).put("completed", completed).put("updated", updated)
}
/** An "Up next" that is the episode itself (written by an old bug) would offer the finished episode again: drop it. */
internal fun Progress.withoutSelfNext() = if (next != null && next.id == episode.id) copy(next = null) else this

/**
 * The last parse of one stored JSON string. The raw string is the key, so a change made by any instance, context or
 * test is noticed, and threads always see a list that matches the string they read.
 */
internal class ParsedJson<T>(private val parse: (String) -> List<T>) {
    private class Entry<T>(val raw: String, val items: List<T>)
    @Volatile private var last: Entry<T>? = null
    fun read(raw: String?): List<T> {
        if (raw == null) return emptyList()
        last?.let { if (it.raw == raw) return it.items }
        val items = runCatching { parse(raw) }.getOrDefault(emptyList())
        last = Entry(raw, items)
        return items
    }
}

/** Viewing history, Saved programmes and settings. Instances are cheap: parsed lists are cached per process. */
class LocalStore internal constructor(private val prefs: SharedPreferences) {
    constructor(context: Context) : this(context.getSharedPreferences("BeebLocal", Context.MODE_PRIVATE))

    fun saved(): List<Programme> = savedCache.read(prefs.getString("saved", null))
    fun isSaved(p: Programme) = saved().any { it.id == p.id }
    fun toggle(p: Programme) = synchronized(lock) {
        val all = saved().toMutableList(); val removing = all.removeAll { it.id == p.id }; if (!removing) all.add(0, p)
        val now = System.currentTimeMillis()
        val meta = stamps("savedUpdated").toMutableMap(); val removed = stamps("savedRemoved").toMutableMap()
        if (removing) { meta.remove(p.id); removed[p.id] = now } else { meta[p.id] = now; removed.remove(p.id) }
        prefs.edit().putSaved(all).putString("savedUpdated", stampJson(meta)).putString("savedRemoved", stampJson(removed)).apply()
        changed()
    }
    /**
     * Refreshes the stored details of an already saved programme (title, artwork, summary). Its place in the list and
     * its sync stamps are untouched, and this does not count as a user change.
     */
    fun updateSaved(show: Programme): Unit = synchronized(lock) {
        val all = saved()
        val old = all.firstOrNull { it.id == show.id }
        if (old == null || old == show) return
        prefs.edit().putSaved(all.map { if (it.id == show.id) show else it }).apply()
    }
    /** Newest first. */
    fun history(): List<Progress> = historyCache.read(prefs.getString("history", null))
    fun resume(p: Programme): Long = progress(p)?.position ?: 0
    fun progress(p: Programme): Progress? = history().firstOrNull { it.episode.id == p.id && !it.completed }
    // History keeps one entry per episode (keyed by episode id), newest first, capped at SyncMerge.HISTORY_LIMIT,
    // so two half-watched episodes of one series stay independently resumable. Saved stays per-show.
    // Safe to call from any thread.
    fun update(p: Programme, next: Programme?, position: Long, duration: Long, ended: Boolean = false): Unit = synchronized(lock) {
        if (position < 5000 && !ended || duration <= 0) return
        val completed = Parsing.finished(position, duration, ended)
        // A finished episode's own summary is never shown again from its record, so it is not worth storing 200 times.
        val episode = if (completed) p.copy(summary = "") else p
        val record = Progress(episode, next, position.coerceAtMost(duration), duration, completed, System.currentTimeMillis()).withoutSelfNext()
        val all = history()
        // Paused playback saves the same state every few seconds: nothing to rewrite.
        if (all.firstOrNull()?.let { it.copy(updated = record.updated) == record } == true) return
        val merged = listOf(record) + all.filterNot { it.episode.id == p.id }
        prefs.edit().putHistory(merged.take(SyncMerge.HISTORY_LIMIT)).apply()
    }
    fun remove(episodeId: String) = synchronized(lock) {
        val removed = stamps("historyRemoved").toMutableMap().apply { put(episodeId, System.currentTimeMillis()) }
        prefs.edit().putHistory(history().filterNot { it.episode.id == episodeId }).putString("historyRemoved", stampJson(removed)).apply()
        changed()
    }
    fun lastChannel(): String = prefs.getString("lastChannel", "").orEmpty()
    fun lastChannel(id: String) { prefs.edit().putString("lastChannel", id).apply() }
    fun autoCaptions() = prefs.getBoolean("captionsOnRewind", true)
    fun autoCaptions(value: Boolean) { prefs.edit().putBoolean("captionsOnRewind", value).apply() }
    /** The viewer's last explicit subtitle choice in the player; null means follow the system caption setting. */
    fun subtitles(): Boolean? = if (prefs.contains("subtitles")) prefs.getBoolean("subtitles", false) else null
    fun subtitles(value: Boolean) { prefs.edit().putBoolean("subtitles", value).apply() }
    /** Forgets the explicit choice, so subtitles follow the system caption setting again. */
    fun clearSubtitles() { prefs.edit().remove("subtitles").apply() }
    fun autoplayNext() = prefs.getBoolean("autoplayNext", true)
    fun autoplayNext(value: Boolean) { prefs.edit().putBoolean("autoplayNext", value).apply() }
    fun newestFirst() = prefs.getBoolean("newestFirst", false)
    fun newestFirst(value: Boolean) { prefs.edit().putBoolean("newestFirst", value).apply() }
    fun setupHintSeen() = prefs.getBoolean("setupHintSeen", false)
    fun dismissSetupHint() { prefs.edit().putBoolean("setupHintSeen", true).apply() }
    fun recentSearches(): List<String> = runCatching {
        val array = JSONArray(prefs.getString("recentSearches", "[]"))
        List(array.length()) { array.getString(it) }.filter { it.isNotBlank() }
    }.getOrDefault(emptyList())
    fun recordSearch(query: String) {
        val trimmed = query.trim().take(200)
        if (trimmed.isEmpty()) return
        val all = (listOf(trimmed) + recentSearches().filterNot { it.equals(trimmed, ignoreCase = true) }).take(8)
        prefs.edit().putString("recentSearches", JSONArray(all).toString()).apply()
    }
    fun clearHistory() = synchronized(lock) {
        val now = System.currentTimeMillis(); val removed = stamps("historyRemoved").toMutableMap(); history().forEach { removed[it.episode.id] = now }
        prefs.edit().remove("history").putString("historyRemoved", stampJson(removed)).apply(); changed()
    }
    fun clearSaved() = synchronized(lock) {
        val now = System.currentTimeMillis(); val removed = stamps("savedRemoved").toMutableMap(); saved().forEach { removed[it.id] = now }
        prefs.edit().remove("saved").remove("savedUpdated").putString("savedRemoved", stampJson(removed)).apply(); changed()
    }

    /** Everything that syncs, with removal tombstones. */
    fun snapshot(): SyncState = synchronized(lock) {
        val meta = stamps("savedUpdated")
        SyncState(history(), stamps("historyRemoved"), saved().map { SavedEntry(it, meta[it.id] ?: 0L) }, stamps("savedRemoved"))
    }
    /**
     * Merge [incoming] into what is stored now (not into an earlier snapshot), so a progress save made while a sync
     * was on the network is never lost. Returns true when the visible history or Saved list changed.
     */
    fun apply(incoming: SyncState, now: Long = System.currentTimeMillis()): Boolean = synchronized(lock) {
        val current = snapshot(); val merged = SyncMerge.merge(current, incoming, now)
        if (SyncMerge.same(current, merged)) return false
        prefs.edit().putHistory(merged.history).putString("historyRemoved", stampJson(merged.historyRemoved))
            .putSaved(merged.saved.map { it.show })
            .putString("savedUpdated", stampJson(merged.saved.filter { it.updated > 0 }.associate { it.show.id to it.updated }))
            .putString("savedRemoved", stampJson(merged.savedRemoved)).apply()
        return current.history != merged.history || current.saved != merged.saved
    }
    private fun SharedPreferences.Editor.putHistory(items: List<Progress>) =
        putString("history", JSONArray(items.map { it.json() }).toString())
    private fun SharedPreferences.Editor.putSaved(items: List<Programme>) =
        putString("saved", JSONArray(items.map { it.json() }).toString())
    private fun stamps(key: String): Map<String, Long> = runCatching { JSONObject(prefs.getString(key, "{}")!!).let { o -> o.keys().asSequence().associateWith { o.optLong(it) } } }.getOrDefault(emptyMap())
    private fun stampJson(m: Map<String, Long>) = JSONObject().apply { m.forEach { (k, v) -> put(k, v) } }.toString()
    private fun changed() { onUserChange?.invoke() }
    companion object {
        /** One lock for every LocalStore instance: activities and the sync thread each create their own. */
        private val lock = Any()
        /** Called after a deliberate user change (save/unsave, remove, clear) so sync can push it soon. */
        @Volatile var onUserChange: (() -> Unit)? = null
        // Shared by every instance, so the stored JSON is parsed once per change rather than once per call.
        private val historyCache = ParsedJson { raw ->
            JSONArray(raw).objects().mapNotNull { runCatching { SyncMerge.progress(it) }.getOrNull() }.sortedByDescending { it.updated }
        }
        private val savedCache = ParsedJson { raw -> JSONArray(raw).objects().map(Programme::restore) }
    }
}

/**
 * What the Home Continue Watching row shows: unfinished episodes, plus "Up next" for finished ones that have a
 * next episode and were watched in the last [UP_NEXT_DAYS] days. Finished shows with nothing next drop off the
 * row (the record stays, so history/Remove still work). Newest first, at most [CONTINUE_WATCHING_LIMIT] cards.
 */
internal const val UP_NEXT_DAYS = 14L
internal const val CONTINUE_WATCHING_LIMIT = 40
internal fun continueWatching(history: List<Progress>, now: Long): List<Progress> =
    history.filter { !it.completed || it.next != null && now - it.updated <= UP_NEXT_DAYS * 24 * 60 * 60_000L }
        .sortedByDescending { it.updated }.take(CONTINUE_WATCHING_LIMIT)

/** True when the episode has any Continue Watching record (resumable or completed Up next). */
internal fun hasHistoryRecord(history: List<Progress>, episodeId: String) =
    history.any { it.episode.id == episodeId }
