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
}
