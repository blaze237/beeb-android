// SPDX-License-Identifier: GPL-3.0-or-later
package org.beebplayer.android

/** OK policy: click the focused action, else take an offered skip while the controls are hidden, else play/pause. */
internal enum class CenterKeyAction { TOGGLE_PLAY_PAUSE, ACTIVATE_FOCUSED, SKIP }

internal fun centerKeyAction(focusedIsAction: Boolean, skipOffered: Boolean = false) = when {
    focusedIsAction -> CenterKeyAction.ACTIVATE_FOCUSED
    skipOffered -> CenterKeyAction.SKIP
    else -> CenterKeyAction.TOGGLE_PLAY_PAUSE
}

/** While a key is held, at most one seek step is taken per this interval (key repeats arrive about every 50 ms). */
internal const val SEEK_REPEAT_MS = 200L
/** Commits a held seek if its key-up never arrives. */
internal const val SEEK_COMMIT_MS = 700L

/** Seek step for the [repeatCount]th repeat of a held key: a tap is 10s, then 20, 30 and 60s after about 1, 2.5 and 5s. */
internal fun seekStepMs(repeatCount: Int): Long = when {
    repeatCount < 12 -> SEEK_BAR_STEP_MS
    repeatCount < 40 -> 20_000L
    repeatCount < 90 -> 30_000L
    else -> 60_000L
}

/** The next target from [from], within [0, duration]; an unknown [duration] (zero or negative) leaves the end open. */
internal fun seekTarget(from: Long, forward: Boolean, stepMs: Long, duration: Long): Long {
    val target = (if (forward) from + stepMs else from - stepMs).coerceAtLeast(0)
    return if (duration > 0) target.coerceAtMost(duration) else target
}

internal const val AUTOPLAY_SECONDS = 10
/** Episodes that may start by themselves in a row before a key press is needed: "still watching?" protection. */
internal const val MAX_AUTOPLAYS = 4

internal fun autoplayAllowed(enabled: Boolean, hasNext: Boolean, consecutive: Int, cancelled: Boolean): Boolean =
    enabled && hasNext && !cancelled && consecutive < MAX_AUTOPLAYS

/** Index reached from [index] by [delta] steps with wrap-around; from an unknown channel (-1) up is the first one. */
internal fun wrapChannel(index: Int, delta: Int, size: Int): Int = when {
    size <= 0 -> -1
    index < 0 && delta > 0 -> (delta - 1).mod(size)
    else -> (index.coerceAtLeast(0) + delta).mod(size)
}

/** "Programme · Channel", or just the channel when the schedule names no programme. */
internal fun liveHeading(programme: String, channel: String): String =
    if (programme.isBlank() || programme == channel) channel else "$programme · $channel"

/** The channel name in a title made by [liveHeading], or empty when there is none. */
internal fun liveChannelName(title: String): String = title.substringAfterLast(" · ", "")
