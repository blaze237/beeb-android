// SPDX-License-Identifier: GPL-3.0-or-later
package org.beebplayer.android

import androidx.annotation.OptIn
import androidx.media3.common.StreamKey
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.WrappingMediaSource
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.Allocator

/**
 * Plays [source] without a back buffer in a player configured to keep [backBufferUs].
 *
 * ExoPlayer reads LoadControl.getBackBufferDurationUs once, when it is built, so the value cannot follow the stream.
 * The player asks each period to discard everything before `position - backBuffer`; this adds the duration back.
 */
@OptIn(UnstableApi::class, androidx.media3.common.util.ExperimentalApi::class)
internal class NoBackBufferSource(source: MediaSource, private val backBufferUs: Long) : WrappingMediaSource(source) {
    override fun createPeriod(id: MediaSource.MediaPeriodId, allocator: Allocator, startPositionUs: Long): MediaPeriod =
        Period(mediaSource.createPeriod(id, allocator, startPositionUs), backBufferUs)
    override fun releasePeriod(mediaPeriod: MediaPeriod) = mediaSource.releasePeriod((mediaPeriod as Period).child)

    /** Kotlin delegation does not cover Java default methods, so those are forwarded by hand. */
    internal class Period(val child: MediaPeriod, private val backBufferUs: Long) : MediaPeriod by child, MediaPeriod.Callback {
        private var callback: MediaPeriod.Callback? = null
        override fun prepare(callback: MediaPeriod.Callback, positionUs: Long) { this.callback = callback; child.prepare(this, positionUs) }
        override fun onPrepared(mediaPeriod: MediaPeriod) { callback?.onPrepared(this) }
        override fun onContinueLoadingRequested(source: MediaPeriod) { callback?.onContinueLoadingRequested(this) }
        /** Only the regular trim keeps the keyframe; the player's emergency trim already passes the real position. */
        override fun discardBuffer(positionUs: Long, toKeyframe: Boolean) =
            child.discardBuffer(if (toKeyframe) positionUs + backBufferUs else positionUs, false)
        override fun getStreamKeys(trackSelections: MutableList<ExoTrackSelection>): MutableList<StreamKey> = child.getStreamKeys(trackSelections)
        override fun setUsesStreamPrerollFlags() = child.setUsesStreamPrerollFlags()
        override fun setEndPositionUs(endPositionUs: Long): Long = child.setEndPositionUs(endPositionUs)
    }
}
