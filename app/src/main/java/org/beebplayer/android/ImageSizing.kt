// SPDX-License-Identifier: GPL-3.0-or-later
package org.beebplayer.android

/** Pure sizing/visibility maths for the artwork loader, kept free of Android types for unit tests. */
internal object ImageSizing {
    /**
     * Largest power-of-two BitmapFactory inSampleSize that keeps the decoded image at least
     * [reqWidth] x [reqHeight] (so CENTER_CROP never has to upscale). Unknown sizes decode at 1.
     */
    fun sampleSize(srcWidth: Int, srcHeight: Int, reqWidth: Int, reqHeight: Int): Int {
        if (srcWidth <= 0 || srcHeight <= 0 || reqWidth <= 0 || reqHeight <= 0) return 1
        var sample = 1
        while (srcWidth / (sample * 2) >= reqWidth && srcHeight / (sample * 2) >= reqHeight) sample *= 2
        return sample
    }

    /** True when a laid-out view rectangle intersects the viewport grown by the given prefetch margins. */
    fun nearViewport(left: Int, top: Int, width: Int, height: Int, viewportWidth: Int, viewportHeight: Int, marginX: Int, marginY: Int): Boolean {
        if (width <= 0 || height <= 0 || viewportWidth <= 0 || viewportHeight <= 0) return false
        return left < viewportWidth + marginX && left + width > -marginX && top < viewportHeight + marginY && top + height > -marginY
    }

    /** Memory-cache budget in KiB: 1/8 of the per-app heap, clamped to a sane range. */
    fun cacheKiB(memoryClassMb: Int): Int = (memoryClassMb.coerceAtLeast(16) * 1024 / 8).coerceIn(8 * 1024, 64 * 1024)

    /**
     * How much of a [maxKiB] memory cache to keep for a ComponentCallbacks2 trim level. Everything goes once the app
     * is in the background or memory is critical; a quarter stays when the whole app has just been hidden, so a quick
     * return is still smooth.
     */
    fun keepKiB(trimLevel: Int, maxKiB: Int): Int = when {
        trimLevel >= 40 -> 0 // TRIM_MEMORY_BACKGROUND and above
        trimLevel >= 20 -> maxKiB / 4 // TRIM_MEMORY_UI_HIDDEN
        trimLevel >= 15 -> 0 // TRIM_MEMORY_RUNNING_CRITICAL
        trimLevel >= 10 -> maxKiB / 2 // TRIM_MEMORY_RUNNING_LOW
        else -> maxKiB
    }
}

/** URLs that failed within the last [ttlMs]. Thread-safe. */
internal class FailedUrls(private val ttlMs: Long, private val clock: () -> Long) {
    private val failedAt = HashMap<String, Long>()
    @Synchronized fun add(url: String) {
        val now = clock()
        failedAt.values.removeAll { now - it >= ttlMs }
        failedAt[url] = now
    }
    @Synchronized fun contains(url: String) = failedAt[url]?.let { clock() - it < ttlMs } == true
    @Synchronized fun remove(url: String) = failedAt.remove(url) != null
    @Synchronized fun clear() = failedAt.clear()
}
