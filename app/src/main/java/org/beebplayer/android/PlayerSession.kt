// SPDX-License-Identifier: GPL-3.0-or-later
package org.beebplayer.android

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.ForwardingSimpleBasePlayer
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaSession
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import java.util.concurrent.atomic.AtomicInteger

/** What the media session (Alexa, system media controls) may ask of the player screen. */
internal interface SessionActions {
    fun hasNext(): Boolean
    fun playNext()
    /** Play was requested while nothing is loaded or playback has failed. */
    fun prepare()
    /** Playback was paused, resumed or moved from outside. */
    fun interacted()
}

/**
 * The player as controllers see it: "next" means the next episode, "stop" pauses (a stopped player would leave a dead
 * screen), and nothing outside the app can replace the media, its surface or the track choices.
 */
@OptIn(UnstableApi::class)
internal class SessionPlayer(player: Player, private val actions: SessionActions) : ForwardingSimpleBasePlayer(player) {
    private var last: State? = null
    fun refresh() { runCatching { invalidateState() } }
    // Runs inside the player's own event dispatch, where a failure would take playback down with it.
    override fun getState(): State = runCatching {
        super.getState().let { it.buildUpon().setAvailableCommands(commands(it.availableCommands)).build() }
    }.getOrElse { last ?: State.Builder().build() }.also { last = it }
    private fun commands(base: Player.Commands): Player.Commands = base.buildUpon()
        .removeAll(Player.COMMAND_SET_MEDIA_ITEM, Player.COMMAND_CHANGE_MEDIA_ITEMS, Player.COMMAND_SET_VIDEO_SURFACE,
            Player.COMMAND_SET_TRACK_SELECTION_PARAMETERS, Player.COMMAND_RELEASE,
            Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
        .addIf(Player.COMMAND_SEEK_TO_NEXT, actions.hasNext())
        .addIf(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM, actions.hasNext())
        .build()
    override fun handlePrepare(): ListenableFuture<*> { actions.prepare(); return Futures.immediateVoidFuture() }
    override fun handleStop(): ListenableFuture<*> = handleSetPlayWhenReady(false)
    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        actions.interacted()
        return super.handleSetPlayWhenReady(playWhenReady)
    }
    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
        actions.interacted()
        if (seekCommand != Player.COMMAND_SEEK_TO_NEXT && seekCommand != Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
            return super.handleSeek(mediaItemIndex, positionMs, seekCommand)
        actions.playNext()
        return Futures.immediateVoidFuture()
    }
}

/** Owns the media session, which exists only while the player screen is started. Failures are ignored. */
@OptIn(UnstableApi::class)
internal class PlayerSession(private val context: Context, player: Player, actions: SessionActions) {
    private val sessionPlayer = runCatching { SessionPlayer(player, actions) }.getOrNull()
    private var session: MediaSession? = null
    fun start() {
        val current = sessionPlayer ?: return
        if (session != null) return
        // Two player screens overlap briefly when the next episode starts, and a repeated id throws.
        session = runCatching { MediaSession.Builder(context, current).setId("beeb-player-${ids.incrementAndGet()}").build() }.getOrNull()
    }
    fun refresh() { sessionPlayer?.refresh() }
    fun stop() { runCatching { session?.release() }; session = null }
    private companion object { val ids = AtomicInteger() }
}
