// SPDX-License-Identifier: GPL-3.0-or-later
package org.beebplayer.android

// Decisions behind MainActivity's screens, kept free of views so they can be unit tested.

internal const val EPISODES_PER_PAGE = 30
internal const val HOME_MAX_AGE_MS = 30 * 60_000L
internal const val HOME_RETRY_MS = 2 * 60_000L

/** Where a show page opens. [episodeId] is null when there is no particular episode to point at. */
internal data class EpisodeSpot(val series: String, val page: Int, val episodeId: String?)

/** What to offer after [target]; never [target] itself, so "Play next" cannot replay the same episode. */
internal fun nextAfter(target: Programme, next: Programme?): Programme? = next?.takeIf { it.id != target.id }

/** The following episode for a Continue Watching card. Null (the player looks it up) when the card is already "Up next". */
internal fun cardNext(record: Progress): Programme? =
    if (record.completed) null else nextAfter(record.episode, record.next)

/** The episode after [p] in the show's natural order, if that order is trustworthy (numbered or dated). */
internal fun followingEpisode(episodes: List<Programme>, p: Programme): Programme? {
    val index = episodes.indexOfFirst { it.id == p.id }
    if (index < 0) return null
    return episodes.getOrNull(index + 1)?.takeIf {
        p.position > 0 && it.position > 0 || p.date.isNotEmpty() && it.date.isNotEmpty()
    }
}

/** Display order of one series; [items] stays in natural order for working out the next episode. */
internal fun displayOrder(items: List<Programme>, newestFirst: Boolean) = if (newestFirst) items.reversed() else items

/**
 * Series, page and episode the viewer is up to in a show, from its newest history record: the episode in
 * progress, or the one after a finished episode. Null when the show has no usable history.
 */
internal fun openingSpot(
    showId: String, episodes: List<Programme>, history: List<Progress>, newestFirst: Boolean
): EpisodeSpot? {
    val ids = episodes.mapTo(HashSet()) { it.id }
    val record = history.filter { it.episode.showId == showId || it.episode.id in ids }.maxByOrNull { it.updated }
        ?: return null
    val watched = episodes.firstOrNull { it.id == record.episode.id }
    val upNext = if (!record.completed) null
        else episodes.firstOrNull { it.id == record.next?.id } ?: watched?.let { followingEpisode(episodes, it) }
    val target = upNext ?: watched
    if (target == null) {
        // The episode itself has expired: its series is still the best place to start.
        val series = ((if (record.completed) record.next else null) ?: record.episode).series
        return if (episodes.any { it.series == series }) EpisodeSpot(series, 1, null) else null
    }
    val shown = displayOrder(episodes.filter { it.series == target.series }, newestFirst)
    return EpisodeSpot(target.series, shown.indexOfFirst { it.id == target.id } / EPISODES_PER_PAGE + 1, target.id)
}

/** [show] with artwork and summary filled in from one of its episodes where it has none of its own. */
internal fun completeShow(show: Programme, episode: Programme?): Programme = if (episode == null) show else
    show.copy(image = show.image.ifEmpty { episode.image }, summary = show.summary.ifEmpty { episode.summary })

/** The entry to store in place of a Saved show that has no artwork; null when there is nothing to repair. */
internal fun repairedSave(saved: List<Programme>, details: Programme): Programme? {
    if (details.image.isEmpty()) return null
    val stored = saved.firstOrNull { it.id == details.id } ?: return null
    return if (stored.image.isEmpty()) completeShow(stored, details) else null
}

/** Settings cycle: follow the TV setting (null), always on, always off. */
internal fun nextSubtitleSetting(current: Boolean?): Boolean? = when (current) { null -> true; true -> false; false -> null }
internal fun subtitleSettingText(value: Boolean?) = "Subtitles: " + when (value) {
    null -> "Follow TV setting"
    true -> "Always on"
    false -> "Always off"
}

/** Times are elapsedRealtime; [checkedAt] 0 means no attempt since the connection came back. */
internal fun homeRefreshDue(now: Long, loadedAt: Long, checkedAt: Long, fromCache: Boolean): Boolean =
    (fromCache || now - loadedAt > HOME_MAX_AGE_MS) && (checkedAt == 0L || now - checkedAt >= HOME_RETRY_MS)
