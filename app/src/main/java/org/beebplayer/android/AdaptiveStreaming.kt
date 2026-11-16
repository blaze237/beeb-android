// SPDX-License-Identifier: GPL-3.0-or-later
package org.beebplayer.android

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter

/**
 * HD VOD plays from the HLS master so ExoPlayer's ABR can step down when
 * Wi-Fi dips instead of stalling on one fixed rendition. Selection is capped
 * at 1080p for HD (UHD goes through the separate DASH path, so any 2160p
 * rendition in an HLS master is never wanted) and the bandwidth meter starts
 * optimistic so the first segments are near the top of the ladder rather than
 * the conservative country default. ABR still uses ~70% of the estimate, so
 * 10 Mbps starts on renditions up to ~7 Mbps (BBC 1080p HLS tops out ~5-8 Mbps)
 * and corrects within a few segments once real throughput is measured.
 */
@OptIn(UnstableApi::class)
object AdaptiveStreaming {
    const val HD_MAX_WIDTH = 1920
    const val HD_MAX_HEIGHT = 1080
    const val INITIAL_BITRATE_ESTIMATE = 10_000_000L

    fun bandwidthMeter(context: Context): DefaultBandwidthMeter = DefaultBandwidthMeter.Builder(context).setInitialBitrateEstimate(INITIAL_BITRATE_ESTIMATE).build()

    /** HD streams cap ABR at 1080p; UHD (DASH) is left unconstrained. */
    fun videoLimits(parameters: TrackSelectionParameters, uhd: Boolean): TrackSelectionParameters =
        if (uhd) parameters.buildUpon().clearVideoSizeConstraints().build()
        else parameters.buildUpon().setMaxVideoSize(HD_MAX_WIDTH, HD_MAX_HEIGHT).build()

    /** The master's best sub-2160p rendition, carrying the master URL so a fallback still plays adaptively. */
    fun hdTop(text: String, master: String): Variant? =
        Parsing.variants(text, master).firstOrNull { it.height < 2160 }?.copy(url = master)
}
