// SPDX-License-Identifier: GPL-3.0-or-later
package org.beebplayer.android

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl

/**
 * Low-memory buffering for 1st-gen Fire TV Stick 4K (Fire OS 6 / 1.5 GB RAM).
 *
 * Stock Media3 defaults buffer ~50s of media, which exhausts the small
 * per-app Java heap on mantis and surfaces as
 * ERROR_CODE_IO_UNSPECIFIED caused by OutOfMemoryError mid-playback.
 * Keep the same behaviour with a smaller ring: ~15-30s forward, no back
 * buffer retained, and a byte ceiling on the optional 15-30s top-up.
 *
 * Time is prioritised over size so MIN_BUFFER_MS is always reached: a 12 MB
 * hard cap held only ~8s at 12 Mbps and any Wi-Fi blip stalled. The 32 MiB
 * target lets HD (BBC HLS ~5-8 Mbps: 30s = 19-30 MB) fill the full 30s window,
 * while UHD (DASH ~20-40 Mbps) stops topping up at the 15s floor:
 * 15s = 37-75 MB. That worst case is still well under the stock ~50s window
 * (>200 MB at UHD rates) that caused the OutOfMemoryError, and the app runs
 * with largeHeap. ABR (see AdaptiveStreaming) also drops the bitrate, and so
 * the bytes, on weak links.
 */
@OptIn(UnstableApi::class)
object PlaybackMemory {
    const val MIN_BUFFER_MS = 15_000
    const val MAX_BUFFER_MS = 30_000
    const val BUFFER_FOR_PLAYBACK_MS = 2_500
    const val BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS = 5_000
    const val BACK_BUFFER_MS = 0
    const val PRIORITIZE_TIME = true
    const val TARGET_BUFFER_BYTES = 32 * 1024 * 1024

    fun createLoadControl(): DefaultLoadControl = DefaultLoadControl.Builder()
        .setBufferDurationsMs(
            MIN_BUFFER_MS,
            MAX_BUFFER_MS,
            BUFFER_FOR_PLAYBACK_MS,
            BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS,
        )
        .setBackBuffer(BACK_BUFFER_MS, false)
        .setTargetBufferBytes(TARGET_BUFFER_BYTES)
        .setPrioritizeTimeOverSizeThresholds(PRIORITIZE_TIME)
        .build()

    /** Bytes held for [ms] of media at [bitsPerSecond]. */
    fun bytesFor(bitsPerSecond: Long, ms: Int): Long = bitsPerSecond / 8 * ms / 1000
}
