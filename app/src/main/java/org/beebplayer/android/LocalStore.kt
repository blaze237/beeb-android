// SPDX-License-Identifier: GPL-3.0-or-later
package org.beebplayer.android

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class Progress(val episode: Programme, val next: Programme?, val position: Long, val duration: Long, val completed: Boolean, val updated: Long) {
    val target get() = if (completed) next else episode
    fun json() = JSONObject().put("episode", episode.json()).put("next", next?.json()).put("position", position).put("duration", duration).put("completed", completed).put("updated", updated)
}
class LocalStore(context: Context) {
    private val prefs = context.getSharedPreferences("BeebLocal", Context.MODE_PRIVATE)
    fun saved(): List<Programme> = runCatching { JSONArray(prefs.getString("saved", "[]")).objects().map(Programme::restore) }.getOrDefault(emptyList())
    fun isSaved(p: Programme) = saved().any { it.id == p.id }
    fun toggle(p: Programme) = synchronized(lock) {
        val all = saved().toMutableList(); val removing = all.removeAll { it.id == p.id }; if (!removing) all.add(0, p)
        val now = System.currentTimeMillis()
        val meta = stamps("savedUpdated").toMutableMap(); val removed = stamps("savedRemoved").toMutableMap()
        if (removing) { meta.remove(p.id); removed[p.id] = now } else { meta[p.id] = now; removed.remove(p.id) }
        prefs.edit().putString("saved", JSONArray(all.map { it.json() }).toString()).putString("savedUpdated", stampJson(meta)).putString("savedRemoved", stampJson(removed)).apply()
        changed()
    }
    fun history(): List<Progress> = runCatching {
        JSONArray(prefs.getString("history", "[]")).objects().map { j -> Progress(Programme.restore(j.getJSONObject("episode")), j.optJSONObject("next")?.let(Programme::restore), j.optLong("position"), j.optLong("duration"), j.optBoolean("completed"), j.optLong("updated")) }.sortedByDescending { it.updated }
    }.getOrDefault(emptyList())
    fun resume(p: Programme): Long = progress(p)?.position ?: 0
    fun progress(p: Programme): Progress? = history().firstOrNull { it.episode.id == p.id && !it.completed }
    // Continue Watching keeps one entry per episode (keyed by episode id), newest first, capped at 40,
    // so two half-watched episodes of one series stay independently resumable. Saved stays per-show.
    fun update(p: Programme, next: Programme?, position: Long, duration: Long, ended: Boolean = false): Unit = synchronized(lock) {
        if (position < 5000 && !ended || duration <= 0) return
        val all = history().filterNot { it.episode.id == p.id }.toMutableList()
        all.add(0, Progress(p, next, position.coerceAtMost(duration), duration, Parsing.finished(position, duration, ended), System.currentTimeMillis()))
        prefs.edit().putString("history", JSONArray(all.take(40).map { it.json() }).toString()).apply()
    }
    fun remove(episodeId: String) = synchronized(lock) {
        val removed = stamps("historyRemoved").toMutableMap().apply { put(episodeId, System.currentTimeMillis()) }
        prefs.edit().putString("history", JSONArray(history().filterNot { it.episode.id == episodeId }.map { it.json() }).toString()).putString("historyRemoved", stampJson(removed)).apply()
        changed()
    }
    fun lastChannel(): String = prefs.getString("lastChannel", "").orEmpty()
    fun lastChannel(id: String) { prefs.edit().putString("lastChannel", id).apply() }
    fun autoCaptions() = prefs.getBoolean("captionsOnRewind", true)
    fun autoCaptions(value: Boolean) { prefs.edit().putBoolean("captionsOnRewind", value).apply() }
    /** The viewer's last explicit subtitle choice in the player; null means follow the system caption setting. */
    fun subtitles(): Boolean? = if (prefs.contains("subtitles")) prefs.getBoolean("subtitles", false) else null
    fun subtitles(value: Boolean) { prefs.edit().putBoolean("subtitles", value).apply() }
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
        prefs.edit().putString("history", JSONArray(merged.history.map { it.json() }).toString()).putString("historyRemoved", stampJson(merged.historyRemoved))
            .putString("saved", JSONArray(merged.saved.map { it.show.json() }).toString()).putString("savedUpdated", stampJson(merged.saved.filter { it.updated > 0 }.associate { it.show.id to it.updated }))
            .putString("savedRemoved", stampJson(merged.savedRemoved)).apply()
        return current.history != merged.history || current.saved != merged.saved
    }
    private fun stamps(key: String): Map<String, Long> = runCatching { JSONObject(prefs.getString(key, "{}")!!).let { o -> o.keys().asSequence().associateWith { o.optLong(it) } } }.getOrDefault(emptyMap())
    private fun stampJson(m: Map<String, Long>) = JSONObject().apply { m.forEach { (k, v) -> put(k, v) } }.toString()
    private fun changed() { onUserChange?.invoke() }
    companion object {
        /** One lock for every LocalStore instance: activities and the sync thread each create their own. */
        private val lock = Any()
        /** Called after a deliberate user change (save/unsave, remove, clear) so sync can push it soon. */
        @Volatile var onUserChange: (() -> Unit)? = null
    }
}

/**
 * What the Home Continue Watching row shows: unfinished episodes, plus "Up next" for finished ones that have a
 * next episode and were watched in the last [UP_NEXT_DAYS] days. Finished shows with nothing next drop off the
 * row (the record stays, so history/Remove still work).
 */
internal const val UP_NEXT_DAYS = 14L
internal fun continueWatching(history: List<Progress>, now: Long): List<Progress> =
    history.filter { !it.completed || it.next != null && now - it.updated <= UP_NEXT_DAYS * 24 * 60 * 60_000L }

/** True when the episode has any Continue Watching record (resumable or completed Up next). */
internal fun hasHistoryRecord(history: List<Progress>, episodeId: String) =
    history.any { it.episode.id == episodeId }
