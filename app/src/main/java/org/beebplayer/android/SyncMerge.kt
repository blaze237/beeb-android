// SPDX-License-Identifier: GPL-3.0-or-later
package org.beebplayer.android

import org.json.JSONArray
import org.json.JSONObject

/** A Saved programme plus when it was saved (0 for programmes saved before sync existed). */
data class SavedEntry(val show: Programme, val updated: Long)

/**
 * Everything that syncs between TVs. Removals are kept as tombstones (id -> removal time) so a programme
 * unsaved or a history entry removed on one TV does not come back from another TV's older copy.
 */
data class SyncState(
    val history: List<Progress> = emptyList(),
    val historyRemoved: Map<String, Long> = emptyMap(),
    val saved: List<SavedEntry> = emptyList(),
    val savedRemoved: Map<String, Long> = emptyMap(),
) {
    fun json(): JSONObject = JSONObject().put("version", SyncMerge.VERSION)
        .put("history", JSONArray(history.map { it.json() }))
        .put("historyRemoved", sortedStamps(historyRemoved))
        .put("saved", JSONArray(saved.map { JSONObject().put("show", it.show.json()).put("updated", it.updated) }))
        .put("savedRemoved", sortedStamps(savedRemoved))
    // Sorted keys keep the JSON canonical, so an unchanged state always serialises identically.
    private fun sortedStamps(m: Map<String, Long>) = JSONObject().apply { m.toSortedMap().forEach { (k, v) -> put(k, v) } }
}

/** Pure merge rules for sync: per item, the newest change wins (a newer tombstone beats an older record and vice versa). */
object SyncMerge {
    const val VERSION = 1
    /** Records kept per TV and in the gist. Older versions trim to 40; see [merge] for why that loses nothing here. */
    const val HISTORY_LIMIT = 200
    const val TOMBSTONE_DAYS = 90L
    private const val TOMBSTONE_LIMIT = 500

    class NewerFormatException : IllegalStateException("This sync data was written by a newer Beeb. Update Beeb on this TV to keep syncing.")

    fun parse(j: JSONObject): SyncState {
        if (j.optInt("version", VERSION) > VERSION) throw NewerFormatException()
        fun stamps(key: String): Map<String, Long> = j.optJSONObject(key)?.let { o -> o.keys().asSequence().associateWith { o.optLong(it) } }.orEmpty()
        val history = j.list("history").mapNotNull { h -> runCatching { progress(h) }.getOrNull() }
        val saved = j.list("saved").mapNotNull { s -> runCatching { SavedEntry(Programme.restore(s.getJSONObject("show")), s.optLong("updated")) }.getOrNull() }
        return SyncState(history, stamps("historyRemoved"), saved, stamps("savedRemoved"))
    }
    /** One stored or synced history record, repaired if its next episode is the episode itself. */
    fun progress(j: JSONObject) = Progress(
        Programme.restore(j.getJSONObject("episode")), j.optJSONObject("next")?.let(Programme::restore),
        j.optLong("position"), j.optLong("duration"), j.optBoolean("completed"), j.optLong("updated"),
    ).withoutSelfNext()

    /**
     * A record that is merely missing from one side is kept; only a tombstone removes it. So when an older version
     * has cut the gist down to its own 40 records, the next sync here puts the rest back.
     * On equal stamps [a] (this TV) wins.
     */
    fun merge(a: SyncState, b: SyncState, now: Long): SyncState {
        val historyRemoved = tombstones(a.historyRemoved, b.historyRemoved, now)
        val history = (a.history + b.history).map { it.withoutSelfNext() }.groupBy { it.episode.id }.values.map { it.maxBy { p -> p.updated } }
            .filter { (historyRemoved[it.episode.id] ?: Long.MIN_VALUE) < it.updated }
            .sortedByDescending { it.updated }.take(HISTORY_LIMIT)
        val savedRemoved = tombstones(a.savedRemoved, b.savedRemoved, now)
        // Stable sort keeps the existing order for pre-sync entries that all carry 0.
        val saved = (a.saved + b.saved).groupBy { it.show.id }.values.map { it.maxBy { s -> s.updated } }
            .filter { (savedRemoved[it.show.id] ?: Long.MIN_VALUE) < it.updated }
            .sortedByDescending { it.updated }
        return SyncState(history, historyRemoved, saved, savedRemoved)
    }
    private fun tombstones(a: Map<String, Long>, b: Map<String, Long>, now: Long): Map<String, Long> {
        val cutoff = now - TOMBSTONE_DAYS * 24 * 60 * 60_000L
        return (a.keys + b.keys).associateWith { maxOf(a[it] ?: 0, b[it] ?: 0) }.filterValues { it >= cutoff }
            .entries.sortedByDescending { it.value }.take(TOMBSTONE_LIMIT).associate { it.key to it.value }
    }
    /** True when nothing differs, so an unchanged state is neither stored nor uploaded again. */
    fun same(a: SyncState, b: SyncState) = a == b
    /**
     * Whether the gist needs rewriting. Refreshed details of a saved programme alone do not count: they carry no
     * newer stamp, so two TVs holding different details would otherwise overwrite each other on every sync.
     */
    fun needsUpload(remote: SyncState, merged: SyncState): Boolean {
        fun SyncState.savedStamps() = saved.map { it.show.id to it.updated }
        return remote.copy(saved = emptyList()) != merged.copy(saved = emptyList()) || remote.savedStamps() != merged.savedStamps()
    }
}
