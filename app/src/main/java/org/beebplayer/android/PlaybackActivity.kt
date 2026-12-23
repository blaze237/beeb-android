// SPDX-License-Identifier: GPL-3.0-or-later
package org.beebplayer.android

import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.*
import androidx.annotation.OptIn
import androidx.media3.common.*
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import androidx.lifecycle.Lifecycle
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.Future

@OptIn(UnstableApi::class)
class PlaybackActivity : ComponentActivity() {
    private val pink = Color.rgb(250, 35, 137)
    private val plum = 0xFF382039.toInt()
    private lateinit var api: BbcApi
    private lateinit var store: LocalStore
    private lateinit var player: ExoPlayer
    private lateinit var view: PlayerView
    private lateinit var status: TextView
    private lateinit var extras: NativePlayerExtras
    private val main = Handler(Looper.getMainLooper())
    // One thread per request, so a slow background lookup (next episode, channel list) never holds up a retry.
    private val io = Executors.newCachedThreadPool()
    private var episode: Programme? = null
    private var next: Programme? = null
    private var source: Stream? = null
    private var alive = true
    private var fallback = false
    private var lastAllowUhd = true
    private lateinit var errorCard: LinearLayout
    private lateinit var errorText: TextView
    private lateinit var retryButton: Button
    private var retryAction: (() -> Unit)? = null
    /** Where the next prepare starts; kept current by [captureResume] so that a recovery continues where it failed. */
    private var resume = 0L
    private var mediaReady = false // the media now in the player has been ready at least once
    private var lookup = 0 // only the newest stream lookup may be used
    private var lookupTask: Future<*>? = null
    private var resolving = false
    private var resolvedAt = 0L
    private var reResolved = false
    private var playedMs = 0L // playing time since the last failure
    private var mediaSource: MediaSource? = null
    private var temporaryUntil = -1L
    private var originalTextParameters: androidx.media3.common.TrackSelectionParameters? = null
    private var subtitleKey: SubtitleChoice.Key? = null // the subtitle settings last seen or set by this screen
    private lateinit var captionManager: android.view.accessibility.CaptioningManager
    private val captionListener = object : android.view.accessibility.CaptioningManager.CaptioningChangeListener() {
        override fun onUserStyleChanged(userStyle: android.view.accessibility.CaptioningManager.CaptionStyle) = applyCaptionAppearance()
        override fun onFontScaleChanged(fontScale: Float) = applyCaptionAppearance()
        override fun onEnabledChanged(enabled: Boolean) = applyCaptionAppearance()
    }
    private var captionSamples = 0
    private var playerFailure = ""
    private var failureDetail = ""
    private var autoRetries = 0
    // A retry that comes due while backgrounded waits for onStart, so audio never starts behind another app.
    private val autoRetry = Runnable {
        if (!alive) return@Runnable
        if (!foreground) { retryOnStart = true; return@Runnable }
        if (episode == null) player.seekToDefaultPosition()
        player.prepare()
    }
    private var retryOnStart = false
    private var currentSkip: Skip? = null
    private var lastSave = 0L
    // Background lifecycle: the player's media is cleared in onStop (freeing the decoder and buffers) and re-prepared in onStart.
    private var foreground = false
    private var restoreOnStart = false
    private var stoppedPosition = -1L // >= 0 while the media is cleared; the position to resume from
    private var lastSavedPosition = -1L
    // A held (or tapped) seek key moves this target; the player seeks once, on key-up or shortly after the last repeat.
    private var pendingSeek = -1L
    private var seekFrom = 0L
    private var seekKey = 0
    private var seekStepAt = 0L
    private val seekCommit = Runnable { commitSeek() }
    // Autoplay: seconds left before the next episode starts, 0 when it is not counting down.
    private var countdown = 0
    private var autoplayCancelled = false
    private var autoplays = 0
    private val countdownTick = object : Runnable {
        override fun run() {
            if (countdown <= 0 || !attended()) { cancelCountdown(); return }
            if (--countdown == 0) { extras.countdown(null); playNext(auto = true); return }
            extras.countdown(countdown); main.postDelayed(this, 1000)
        }
    }
    private lateinit var session: PlayerSession
    // Live only.
    private var channelId: String? = null
    private var channelName = ""
    private var liveTitle = ""
    private var liveInfo = ""
    private var loadingChannels = false
    private var waitingChannelSteps = 0 // pressed before the channel list had loaded
    private var pendingChannel = -1
    private val channelCommit = Runnable { commitChannel() }
    private val titlePoll = object : Runnable {
        override fun run() { if (!alive || !foreground || !live) return; refreshLiveTitle(); main.postDelayed(this, LIVE_TITLE_MS) }
    }
    private val tick = object : Runnable {
        override fun run() {
            if (!alive) { return }
            val pos = player.currentPosition
            val active = source?.skips?.firstOrNull { it.contains(pos) }
            currentSkip = active
            extras.update(active, next)
            if (temporaryUntil >= 0 && pos >= temporaryUntil) restoreCaptions()
            if (System.currentTimeMillis() - lastSave >= 5000) { autosave(); lastSave = System.currentTimeMillis() }
            // Retry budgets come back only after real progress, so a stream that fails again at once cannot loop.
            if (player.isPlaying && playedMs < RECOVERED_AFTER_MS) {
                playedMs += TICK_MS
                if (playedMs >= RECOVERED_AFTER_MS) { autoRetries = 0; reResolved = false }
            }
            main.postDelayed(this, TICK_MS)
        }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        api = BbcApi(this); store = LocalStore(this)
        episode = intent.getStringExtra("episode")?.let { Programme.restore(JSONObject(it)) }
        // Old records could name the episode itself as its next one; look that up afresh.
        next = intent.getStringExtra("next")?.let { Programme.restore(JSONObject(it)) }?.takeIf { it.id != episode?.id }
        autoplays = intent.getIntExtra("autoplays", 0)
        liveTitle = intent.getStringExtra("title").orEmpty()
        if (episode == null && !(BuildConfig.DEBUG && intent.hasExtra("testStream"))) channelId = intent.getStringExtra("channel")
        channelName = liveChannelName(liveTitle).ifEmpty { channels?.firstOrNull { it.first == channelId }?.second.orEmpty() }
        resume = savedInstanceState?.getLong("position") ?: if (intent.getBooleanExtra("restart", false)) 0 else episode?.let(store::resume) ?: 0
        val renderers = DefaultRenderersFactory(this).setEnableDecoderFallback(true).forceDisableMediaCodecAsynchronousQueueing()
        player = ExoPlayer.Builder(this, renderers).setLoadControl(PlaybackMemory.createLoadControl()).setBandwidthMeter(AdaptiveStreaming.bandwidthMeter(this)).setSeekBackIncrementMs(10_000).setSeekForwardIncrementMs(10_000).build().apply { setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true); setHandleAudioBecomingNoisy(true) }
        val root = object : FrameLayout(this) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean = if (handlePlaybackKey(event)) true else super.dispatchKeyEvent(event)
        }.apply { setBackgroundColor(Color.BLACK) }
        view = PlayerView(this).apply { player = this@PlaybackActivity.player; useController = true; controllerShowTimeoutMs = CONTROLS_TIMEOUT_MS; controllerAutoShow = true; setShowSubtitleButton(true); setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING) }
        subtitleKey = SubtitleChoice.key(player.trackSelectionParameters)
        root.addView(view, FrameLayout.LayoutParams(-1, -1))
        extras = NativePlayerExtras(this, player, view, episode, liveTitle, { playNext() }, if (live) ::changeChannel else null)
        root.addView(extras, FrameLayout.LayoutParams(-1, -1))
        status = text("Finding the best available stream…", 20f).apply { setBackgroundColor(0xCC101016.toInt()); maxWidth = dp(650) }
        root.addView(status, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        errorText = text("", 19f).apply { maxWidth = dp(650); gravity = Gravity.CENTER }
        retryButton = button("Retry") { retryNow() }
        errorCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            setBackgroundColor(0xCC101016.toInt()); setPadding(dp(24), dp(20), dp(24), dp(20))
            addView(errorText)
            addView(LinearLayout(this@PlaybackActivity).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
                setPadding(0, dp(12), 0, 0)
                addView(retryButton, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(12) })
                addView(button("Back") { cancelAutoRetry(); finish() })
            })
            visibility = View.GONE
        }
        root.addView(errorCard, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        root.isFocusable = true
        root.isFocusableInTouchMode = true
        setContentView(root)
        captionManager = getSystemService(CAPTIONING_SERVICE) as android.view.accessibility.CaptioningManager
        captionManager.addCaptioningChangeListener(captionListener)
        applyCaptionAppearance()
        // Keep the standard Media3 rewind button while retaining temporary captions on rewind.
        (view.findViewById<View>(androidx.media3.ui.R.id.exo_rew_with_amount)
            ?: view.findViewById<View>(androidx.media3.ui.R.id.exo_rew))?.setOnClickListener { rewind() }
        session = PlayerSession(applicationContext, player, object : SessionActions {
            override fun hasNext() = next != null
            override fun playNext() = this@PlaybackActivity.playNext()
            override fun prepare() { if (retryAction != null) retryNow() else if (!resolving && player.mediaItemCount > 0) player.prepare() }
            override fun interacted() { autoplays = 0; cancelAutoplay() }
        })
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { if (countdown > 0) cancelAutoplay() else if (extras.visible && player.isPlaying) extras.hide() else finish() }
        })
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY) {
                    mediaReady = true; autoplayCancelled = false; cancelCountdown()
                    status.visibility = View.GONE; extras.onPlaying(); extras.ready(); badge(); extras.scheduleHide()
                    if (live && channels == null) loadChannels()
                }
                // From here PlayerView's own spinner shows the wait; the text would only cover it.
                if (state == Player.STATE_BUFFERING) status.visibility = View.GONE
                if (state == Player.STATE_ENDED && mediaReady) { saveEnded(); extras.onEnded(next); offerAutoplay() }
                updateScreenOn()
                diagnostic("state-$state")
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) { extras.update(); if (isPlaying) extras.scheduleHide() else if (player.playbackState == Player.STATE_READY) extras.show() }
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) { updateScreenOn() }
            override fun onVideoSizeChanged(videoSize: VideoSize) { badge(); diagnostic("video") }
            override fun onTracksChanged(tracks: Tracks) { badge(); diagnostic("tracks") }
            override fun onCues(cueGroup: androidx.media3.common.text.CueGroup) { if (cueGroup.cues.isNotEmpty()) captionSamples++; diagnostic("captions") }
            override fun onTrackSelectionParametersChanged(parameters: TrackSelectionParameters) {
                // This screen's own changes are recorded in subtitleKey before they are made, so only the viewer's get here.
                val key = SubtitleChoice.key(parameters)
                if (key == subtitleKey) return
                subtitleKey = key
                store.subtitles(key.isOn)
                if (temporaryUntil >= 0) forgetTemporaryCaptions()
            }
            override fun onPlayerError(error: PlaybackException) {
                playerFailure = error.errorCodeName
                failureDetail = (error.cause as? androidx.media3.exoplayer.ExoTimeoutException)?.let { "timeout operation ${it.timeoutOperation}" } ?: error.cause?.javaClass?.simpleName.orEmpty()
                // Where to resume: the pending target if a seek key is down, else where playback stopped.
                commitSeek(); captureResume(); playedMs = 0
                when (playerRecovery(error.errorCode, error.cause, autoRetries, source?.uhd == true, reResolved, offline())) {
                    PlayerRecovery.REJOIN_LIVE_EDGE -> { player.seekToDefaultPosition(); player.prepare() }
                    PlayerRecovery.AUTO_RETRY -> scheduleAutoRetry()
                    PlayerRecovery.RE_RESOLVE -> { reResolved = true; resolve(lastAllowUhd, player.playWhenReady, "Reconnecting…") }
                    PlayerRecovery.FALL_BACK_TO_HD -> {
                        fallback = true; autoRetries = 0; reResolved = false
                        resolve(false, player.playWhenReady, "UHD could not play. Trying HD…")
                    }
                    PlayerRecovery.SHOW_ERROR -> showError(friendlyPlayerError(error)) { resolve(!fallback) }
                }
                diagnostic("error-${error.errorCodeName}")
            }
        })
        if (!(BuildConfig.DEBUG && intent.getBooleanExtra("testNoPlayback", false))) resolve(true)
        main.post(tick)
        if (next == null) episode?.let(::findNext)
    }
    private fun findNext(current: Programme) {
        io.execute {
            val following = runCatching {
                val items = api.episodes(Programme(current.showId, current.title))
                items.indexOfFirst { it.id == current.id }.takeIf { it >= 0 }?.let { items.getOrNull(it + 1) }
            }.getOrNull() ?: return@execute
            main.post {
                if (!alive) return@post
                next = following; session.refresh()
                if (player.playbackState == Player.STATE_ENDED && mediaReady) { saveEnded(); extras.onEnded(following); offerAutoplay() }
            }
        }
    }
    /** Looks the stream up again and plays it from the current position. A newer call replaces one still running. */
    private fun resolve(allowUhd: Boolean, play: Boolean = true, message: String = "Finding the best available stream…") {
        captureResume()
        lastAllowUhd = allowUhd
        hideError()
        player.playWhenReady = play
        status.text = message; status.visibility = View.VISIBLE
        resolving = true; updateScreenOn()
        val id = ++lookup; val channel = channelId
        lookupTask?.cancel(true)
        lookupTask = io.submit {
            val result = runCatching {
                if (BuildConfig.DEBUG && intent.hasExtra("testStream")) {
                    val url = intent.getStringExtra("testStream")!!; require(url.startsWith("https://")); Stream(url, caption = intent.getStringExtra("testCaption").orEmpty())
                } else episode?.let { api.stream(it, allowUhd && supportsUhd()) } ?: api.live(channel ?: error("Missing episode"))
            }
            main.post {
                if (!alive || id != lookup) return@post
                resolving = false
                result.fold({ resolvedAt = SystemClock.elapsedRealtime(); prepare(it) }) { error ->
                    showError(friendlyError(error)) { resolve(lastAllowUhd) }; diagnostic("lookup-failed")
                }
            }
        }
    }
    /** Remembers the position of the media in the player, if any. Live always rejoins the live edge instead. */
    private fun captureResume() {
        if (episode != null && player.mediaItemCount > 0) resume = recoveryPosition(mediaReady, player.currentPosition, resume)
    }
    private fun showError(message: String, retry: () -> Unit) {
        status.visibility = View.GONE
        errorText.text = message
        retryAction = retry
        errorCard.visibility = View.VISIBLE
        updateScreenOn()
        extras.show()
        retryButton.requestFocus()
    }
    /** A manual retry always looks the stream up again: the old signed URL may have expired. */
    private fun retryNow() { autoRetries = 0; reResolved = false; retryAction?.invoke() }
    private fun offline(): Boolean = runCatching {
        (getSystemService(CONNECTIVITY_SERVICE) as android.net.ConnectivityManager).activeNetwork == null
    }.getOrDefault(false)
    /** The screensaver may start whenever nothing is playing or about to play. */
    private fun updateScreenOn() {
        val state = player.playbackState
        val on = errorCard.visibility != View.VISIBLE && (resolving || status.visibility == View.VISIBLE ||
            player.playWhenReady && (state == Player.STATE_BUFFERING || state == Player.STATE_READY))
        if (view.keepScreenOn != on) view.keepScreenOn = on
    }
    /** Silent retry with backoff; VOD keeps its position across prepare(), live rejoins the live edge. */
    private fun scheduleAutoRetry() {
        cancelAutoRetry()
        hideError()
        status.text = "Reconnecting…"; status.visibility = View.VISIBLE; updateScreenOn()
        main.postDelayed(autoRetry, autoRetryDelayMs(autoRetries++))
    }
    private fun cancelAutoRetry() { main.removeCallbacks(autoRetry); retryOnStart = false }
    private fun hideError() { cancelAutoRetry(); retryAction = null; if (::errorCard.isInitialized) errorCard.visibility = View.GONE }
    private fun friendlyPlayerError(error: PlaybackException): String {
        if (offline()) return "You're offline. Check your connection, then try again."
        if (isPlayerTimeout(error.cause)) return "Playback stopped responding. Try again."
        var cause: Throwable? = error.cause
        while (cause != null) {
            if (cause is java.net.UnknownHostException || cause is java.net.ConnectException || cause is java.net.NoRouteToHostException) return "You're offline. Check your connection, then try again."
            if (cause is androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException) {
                return if (cause.responseCode in 400..499) "This content is blocked on your network. Try again later."
                else "The programme service is having trouble. Try again shortly."
            }
            cause = cause.cause
        }
        return when (error.errorCode) {
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED -> "You're offline. Check your connection, then try again."
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> "The connection timed out. Try again."
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> "The programme service is having trouble. Try again shortly."
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED -> "This programme couldn't play on this device. Try again, or go back and pick another version."
            else -> friendlyError(error)
        }
    }
    private fun prepare(stream: Stream) {
        // A lookup that finishes while backgrounded must not start decoding (or audio) behind another app.
        captureResume()
        if (!foreground) { source = stream; restoreOnStart = true; if (stoppedPosition < 0) stoppedPosition = resume; return }
        clearPendingSeek()
        playerFailure = ""; mediaReady = false; playedMs = 0
        hideError()
        source = stream
        val base = android.net.Uri.parse(stream.liveCaptions?.authorisationUrl ?: stream.url)
        val data = ResolvingDataSource.Factory(OkHttpDataSource.Factory(api.http)) { spec ->
            // Preserve same-host manifest authorisation on relative segment/playlist requests.
            if (spec.uri.host == base.host && !base.encodedQuery.isNullOrEmpty() && spec.uri.encodedQuery.isNullOrEmpty()) spec.withUri(spec.uri.buildUpon().encodedQuery(base.encodedQuery).build()) else spec
        }
        val builder = MediaItem.Builder().setUri(stream.url).setMediaId(episode?.id ?: "live").setMediaMetadata(MediaMetadata.Builder().setTitle(episode?.title ?: liveTitle).setSubtitle(episode?.subtitle).setDescription(episode?.summary).build())
        if (stream.uhd) builder.setMimeType(MimeTypes.APPLICATION_MPD)
        if (stream.caption.isNotEmpty()) builder.setSubtitleConfigurations(listOf(MediaItem.SubtitleConfiguration.Builder(android.net.Uri.parse(stream.caption)).setMimeType(MimeTypes.APPLICATION_TTML).setLanguage("en").setLabel("English").build()))
        val media = builder.build()
        val upstream: DataSource.Factory = stream.liveCaptions?.let { captions -> DataSource.Factory { LiveCaptionDataSource(data.createDataSource(), captions) } } ?: data
        val factory = DefaultMediaSourceFactory(DefaultDataSource.Factory(this, upstream))
        // Live starts at the live edge. Passing the VOD resume value (zero) seeks into the DVR window.
        val startPosition = if (episode == null && !(BuildConfig.DEBUG && intent.hasExtra("testStream"))) C.TIME_UNSET else resume
        applySubtitleChoice(stream.uhd)
        val playable = PlaybackMemory.forStream(factory.createMediaSource(media), stream.uhd)
        mediaSource = playable
        player.setMediaSource(playable, startPosition)
        player.prepare()
        applyCaptionAppearance()
        // Zapping keeps the channel button selected for the next press.
        if (!extras.channelFocused()) extras.play.requestFocus()
        extras.show()
    }
    /** Every parameter change made by this screen goes through here, so that it is never taken for the viewer's choice. */
    private fun setParameters(parameters: TrackSelectionParameters) {
        subtitleKey = SubtitleChoice.key(parameters)
        player.trackSelectionParameters = parameters
    }
    /** The viewer's last choice in the player, else the system caption setting. */
    private fun applySubtitleChoice(uhd: Boolean) {
        forgetTemporaryCaptions()
        val chosen = store.subtitles()
        val language = if (chosen == null) captionManager.locale?.language ?: "en" else "en"
        val limited = AdaptiveStreaming.videoLimits(player.trackSelectionParameters, uhd)
        setParameters(SubtitleChoice.set(limited, chosen ?: captionManager.isEnabled, language))
    }
    private fun applyCaptionAppearance() {
        if (!::view.isInitialized || !::captionManager.isInitialized) return
        view.subtitleView?.apply {
            // BBC TTML can set its own colours and size; let the system caption preferences win.
            setApplyEmbeddedStyles(false)
            setApplyEmbeddedFontSizes(false)
            setStyle(CaptionStyleCompat.createFromCaptionStyle(captionManager.userStyle))
            setFractionalTextSize(.040f * captionManager.fontScale)
        }
    }
    override fun onResume() { super.onResume(); applyCaptionAppearance() }
    private fun supportsUhd(): Boolean = UhdSupport.inspect(this).supported
    private fun badge() { extras.update(currentSkip, next) }
    private fun playNext(auto: Boolean = false) {
        val upcoming = next ?: return
        if (isFinishing) return
        cancelCountdown()
        save()
        startActivity(android.content.Intent(this, PlaybackActivity::class.java).putExtra("episode", upcoming.json().toString())
            .putExtra("autoplays", if (auto) autoplays + 1 else 0))
        finish()
    }
    /** True while the viewer is looking at this screen itself: not behind another app, a dialog or a menu. */
    private fun attended() = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && hasWindowFocus()
    /** Starts the countdown to the next episode when the viewer has it enabled, is present and has not declined it. */
    private fun offerAutoplay() {
        if (countdown > 0 || !attended() || !autoplayAllowed(store.autoplayNext(), next != null, autoplays, autoplayCancelled)) return
        countdown = AUTOPLAY_SECONDS; extras.countdown(countdown)
        main.postDelayed(countdownTick, 1000)
    }
    private fun cancelCountdown() { main.removeCallbacks(countdownTick); if (countdown > 0) { countdown = 0; extras.countdown(null) } }
    /** Declines autoplay until something plays again, also when the next episode is not known yet. */
    private fun cancelAutoplay() { cancelCountdown(); if (player.playbackState == Player.STATE_ENDED) autoplayCancelled = true }
    /** Retries after an error, plays again from the start after the end, otherwise plays. */
    private fun startPlayback() {
        if (retryAction != null) { retryNow(); return }
        if (player.playbackState == Player.STATE_ENDED && mediaReady) player.seekToDefaultPosition()
        player.play()
    }
    private fun togglePlayback() {
        val running = player.playWhenReady && retryAction == null && player.playbackState != Player.STATE_ENDED
        if (running) player.pause() else startPlayback()
    }
    /** One 10-second rewind, from the rewind button. */
    private fun rewind() {
        if (!player.isCurrentMediaItemSeekable) { extras.show(); return }
        val from = player.currentPosition
        seekWithCaptions(from, maxOf(0, from - SEEK_BAR_STEP_MS))
        extras.show()
    }
    /** Seeks to [target]; a short rewind also shows captions until playback is back at [from]. */
    private fun seekWithCaptions(from: Long, target: Long) {
        if (target < from && from - target <= REPLAY_CAPTIONS_MS) showTemporaryCaptions(from)
        player.seekTo(target)
    }
    private fun showTemporaryCaptions(until: Long) {
        val alreadyShown = temporaryUntil >= 0
        val current = player.trackSelectionParameters
        val hasText = player.currentTracks.groups.any { it.type == C.TRACK_TYPE_TEXT && it.isSupported }
        if (!store.autoCaptions() || !hasText || !alreadyShown && SubtitleChoice.isOn(current)) return
        if (!alreadyShown) originalTextParameters = current
        temporaryUntil = maxOf(temporaryUntil, until)
        setParameters(SubtitleChoice.set(current, true, "en").buildUpon().setSelectUndeterminedTextLanguage(true).build())
        extras.replayNotice(announce = !alreadyShown)
    }
    private fun forgetTemporaryCaptions() { originalTextParameters = null; temporaryUntil = -1; extras.dismissTransientNotice() }
    private fun restoreCaptions() {
        originalTextParameters?.let { setParameters(SubtitleChoice.restore(player.trackSelectionParameters, it)) }
        forgetTemporaryCaptions()
    }
    /** One press or repeat of a seek key: moves the target shown on the seek bar without seeking yet. */
    private fun stepSeek(event: KeyEvent, forward: Boolean) {
        if (!player.isCurrentMediaItemSeekable) { extras.showOnSeekBar(); return }
        main.removeCallbacks(seekCommit); main.postDelayed(seekCommit, SEEK_COMMIT_MS)
        val held = event.repeatCount > 0 && pendingSeek >= 0
        if (held && event.eventTime - seekStepAt < SEEK_REPEAT_MS) return
        if (pendingSeek < 0) { seekFrom = player.currentPosition; pendingSeek = seekFrom }
        seekKey = event.keyCode; seekStepAt = event.eventTime
        pendingSeek = seekTarget(pendingSeek, forward, seekStepMs(event.repeatCount), player.duration)
        extras.showOnSeekBar(); extras.previewSeek(pendingSeek)
    }
    private fun commitSeek() {
        val target = pendingSeek
        clearPendingSeek()
        if (target >= 0) seekWithCaptions(seekFrom, target)
    }
    private fun clearPendingSeek() { main.removeCallbacks(seekCommit); pendingSeek = -1; extras.previewSeek(-1) }
    private val live get() = channelId != null
    /** Channel up or down. Quick presses only move the name on screen; the last one is tuned after a short pause. */
    private fun changeChannel(steps: Int) {
        if (!live) return
        val all = channels
        if (all == null) { waitingChannelSteps += steps; loadChannels(); extras.show(false); return }
        val from = if (pendingChannel >= 0) pendingChannel else all.indexOfFirst { it.first == channelId }
        pendingChannel = wrapChannel(from, steps, all.size)
        if (pendingChannel < 0) return
        extras.setLive(all[pendingChannel].second, ""); extras.show(false)
        main.removeCallbacks(channelCommit); main.postDelayed(channelCommit, CHANNEL_COMMIT_MS)
    }
    private fun commitChannel() {
        val (id, name) = channels?.getOrNull(pendingChannel) ?: return
        pendingChannel = -1
        if (id == channelId) { extras.setLive(liveTitle, liveInfo); return }
        channelId = id; channelName = name; liveTitle = name; liveInfo = ""
        store.lastChannel(id)
        clearPendingSeek(); restoreCaptions()
        player.stop(); player.clearMediaItems()
        source = null; mediaSource = null; mediaReady = false; autoRetries = 0; reResolved = false
        resolve(true)
        main.removeCallbacks(titlePoll); main.post(titlePoll)
    }
    private fun cancelChannelChange() {
        main.removeCallbacks(channelCommit); waitingChannelSteps = 0
        if (pendingChannel >= 0) { pendingChannel = -1; extras.setLive(liveTitle, liveInfo) }
    }
    private fun loadChannels() {
        if (loadingChannels) return
        loadingChannels = true
        io.execute {
            val loaded = runCatching { api.channels().map { it.id to it.name } }.getOrNull()?.takeIf { it.isNotEmpty() }
            main.post {
                if (!alive) return@post
                loadingChannels = false
                if (loaded != null) channels = loaded
                if (channelName.isEmpty()) { channelName = loaded?.firstOrNull { it.first == channelId }?.second.orEmpty(); refreshLiveTitle() }
                val steps = waitingChannelSteps; waitingChannelSteps = 0
                if (steps == 0) return@post
                if (loaded != null) changeChannel(steps)
                else Toast.makeText(this, "Channels could not be loaded. Try again.", Toast.LENGTH_SHORT).show()
            }
        }
    }
    private fun refreshLiveTitle() {
        val id = channelId ?: return; val name = channelName
        if (name.isEmpty()) return
        io.execute {
            val now = runCatching { api.channel(id, name) }.getOrNull() ?: return@execute
            main.post { if (alive && id == channelId) showLiveTitle(now) }
        }
    }
    private fun showLiveTitle(now: Channel) {
        val heading = liveHeading(now.title, now.name); val changed = heading != liveTitle
        liveTitle = heading; liveInfo = if (now.nextTitle.isEmpty()) "" else "Next: ${now.nextTitle}"
        if (pendingChannel < 0) extras.setLive(liveTitle, liveInfo)
        val item = player.currentMediaItem
        if (!changed || item == null) return
        val renamed = item.buildUpon().setMediaMetadata(item.mediaMetadata.buildUpon().setTitle(liveTitle).build()).build()
        // An item the source cannot update in place would be replaced, restarting playback: keep the old title then.
        if (mediaSource?.canUpdateMediaItem(renamed) == true) player.replaceMediaItem(player.currentMediaItemIndex, renamed)
    }
    /** Position and duration worth saving, or null while nothing is loaded, still loading, or already saved as finished. */
    private fun progress(): Pair<Long, Long>? =
        if (stoppedPosition >= 0 || !mediaReady || player.playbackState == Player.STATE_ENDED) null
        else player.currentPosition to player.duration
    /** Saves before returning, so MainActivity sees it in onResume. */
    private fun save() {
        val p = episode ?: return; val (position, duration) = progress() ?: return
        saves.now { store.update(p, next, position, duration) }
    }
    private fun autosave() {
        val p = episode ?: return; val (position, duration) = progress() ?: return
        if (position == lastSavedPosition) return
        lastSavedPosition = position
        val following = next
        saves.later { store.update(p, following, position, duration) }
    }
    private fun saveEnded() { val p = episode ?: return; saves.now { store.update(p, next, player.duration, player.duration, true) } }
    override fun onSaveInstanceState(outState: Bundle) { outState.putLong("position", if (stoppedPosition >= 0) stoppedPosition else { captureResume(); resume }); super.onSaveInstanceState(outState) }
    override fun onStart() {
        super.onStart()
        foreground = true
        if (!::player.isInitialized) return
        main.removeCallbacks(tick); main.post(tick)
        val stale = streamIsStale(resolvedAt, SystemClock.elapsedRealtime())
        if (retryOnStart) { retryOnStart = false; if (stale) resolve(lastAllowUhd, play = false) else main.post(autoRetry) }
        val stream = source
        if (restoreOnStart && stream != null) {
            restoreOnStart = false
            resume = stoppedPosition.coerceAtLeast(0)
            stoppedPosition = -1
            // Return paused with the controller showing, matching onPause; live re-joins the live edge in prepare().
            // The signed URL has expired after a long stop, so look it up again instead of failing first.
            if (stale) resolve(lastAllowUhd, play = false)
            else { player.playWhenReady = false; prepare(stream) }
        }
        session.start()
        if (live) { main.removeCallbacks(titlePoll); main.postDelayed(titlePoll, LIVE_TITLE_FIRST_MS) }
    }
    override fun onStop() {
        foreground = false
        if (::player.isInitialized) {
            main.removeCallbacks(tick); main.removeCallbacks(titlePoll)
            cancelCountdown(); cancelChannelChange()
            session.stop()
            val state = player.playbackState
            // Media3 guidance (API 24+): free the codec and buffers when no longer visible. Only an active
            // stream is stopped; errors (already idle) and ended playback keep their on-screen state.
            if (!isFinishing && source != null && stoppedPosition < 0 && (state == Player.STATE_BUFFERING || state == Player.STATE_READY)) {
                save()
                if (temporaryUntil >= 0) restoreCaptions()
                stoppedPosition = player.currentPosition
                restoreOnStart = true
                player.stop(); player.clearMediaItems()
                mediaReady = false; mediaSource = null
            }
        }
        super.onStop()
    }
    override fun onPause() { if (::player.isInitialized) { cancelCountdown(); commitSeek(); save(); player.pause() }; SyncManager.request(this, minIntervalMs = 30_000L); super.onPause() }
    override fun onDestroy() { alive = false; main.removeCallbacksAndMessages(null); io.shutdownNow(); session.stop(); captionManager.removeCaptioningChangeListener(captionListener); extras.dispose(); player.release(); super.onDestroy() }
    // Overriding Activity.dispatchKeyEvent is public API; lint's RestrictedApi hit comes from ComponentActivity's androidx.core annotation.
    @android.annotation.SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // Activity-level handling: views lose focus when the controller hides
        // (Fire OS 7.1 drops DPAD keys with null focus before they reach views).
        if (handlePlaybackKey(event)) return true
        return super.dispatchKeyEvent(event)
    }
    private fun handlePlaybackKey(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_UP) {
            if (event.keyCode == seekKey) { seekKey = 0; commitSeek(); return true }
            // The key-down was handled here; without this the key-up would reach the media session.
            return event.keyCode in mediaKeys
        }
        if (event.action != KeyEvent.ACTION_DOWN) return false
        autoplays = 0
        val first = event.repeatCount == 0
        if (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER) return handleCenterKey(first)
        if (event.keyCode in dpadKeys || event.keyCode in mediaKeys) cancelAutoplay()
        // On the error card the arrows only move between its buttons.
        if (event.keyCode in dpadKeys && errorCard.visibility == View.VISIBLE) return false
        when (event.keyCode) {
            KeyEvent.KEYCODE_MEDIA_REWIND -> { stepSeek(event, forward = false); return true }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { stepSeek(event, forward = true); return true }
            // Repeats of a held key are swallowed, or play and pause would flicker.
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> { if (first) { togglePlayback(); extras.show() }; return true }
            KeyEvent.KEYCODE_MEDIA_PLAY -> { if (first) { startPlayback(); extras.show() }; return true }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> { if (first) { player.pause(); extras.show() }; return true }
            KeyEvent.KEYCODE_MEDIA_NEXT -> { if (first) { if (next != null) playNext() else extras.show() }; return true }
            KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP -> if (live) { if (first) changeChannel(1); return true }
            KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> if (live) { if (first) changeChannel(-1); return true }
            KeyEvent.KEYCODE_DPAD_UP -> if (!extras.visible && !extras.skip.hasFocus()) { extras.show(); return true }
                else if (extras.visible && extras.focusTransportFromSeek()) { return true }
            KeyEvent.KEYCODE_DPAD_DOWN -> if (!extras.visible && !extras.skip.hasFocus()) { extras.showOnSeekBar(); return true }
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                // Same accelerating seek with the controls hidden and on the seek bar; a hold keeps the key throughout.
                val holding = !first && event.keyCode == seekKey
                if (holding || !extras.visible && !extras.skip.hasFocus() || extras.seekBarFocused()) {
                    stepSeek(event, forward = event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT); return true
                }
            }
        }
        if (event.keyCode in dpadKeys) extras.show(false)
        return false
    }
    private fun handleCenterKey(first: Boolean): Boolean {
        if (countdown > 0) { if (first) playNext(); return true }
        val action = centerKeyAction(focusedAction(), extras.skipOffered)
        if (action == CenterKeyAction.ACTIVATE_FOCUSED) return false
        if (!first) return true
        commitSeek()
        if (action == CenterKeyAction.SKIP) extras.skip.performClick()
        else { cancelAutoplay(); togglePlayback(); extras.show() }
        return true
    }
    /** True when OK should click the focused view (Skip, Play next, quality, Details, error Retry/Back) instead of toggling play/pause. */
    private fun focusedAction(): Boolean {
        if (!extras.centerShouldToggle()) return true
        if (::errorCard.isInitialized && errorCard.visibility == View.VISIBLE) {
            var parent = currentFocus?.takeIf { it.isShown }?.parent
            while (parent != null) { if (parent === errorCard) return true; parent = parent.parent }
        }
        return false
    }
    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    private fun text(value: String, size: Float) = TextView(this).apply { text = value; textSize = size; setTextColor(Color.WHITE); setPadding(dp(16), dp(10), dp(16), dp(10)) }
    private fun selectedBackground(on: Boolean) = android.graphics.drawable.GradientDrawable().apply { setColor(if (on) plum else 0xFF1C1B24.toInt()); cornerRadius = dp(10).toFloat(); setStroke(dp(if (on) 3 else 1), if (on) pink else 0xFF47434E.toInt()) }
    private fun button(title: String, action: () -> Unit) = Button(this).apply { text = title; isAllCaps = false; textSize = 18f; setTextColor(Color.WHITE); setPadding(dp(20), dp(8), dp(20), dp(8)); isFocusable = true; isFocusableInTouchMode = true; background = selectedBackground(false); setOnFocusChangeListener { v, on -> v.background = selectedBackground(on) }; setOnClickListener { action() } }
    private fun diagnostic(event: String) {
        if (!BuildConfig.DEBUG) return
        val j = debugSnapshot().put("event", event)
        filesDir.resolve("playback-diagnostic.json").writeText(j.toString())
    }
    internal fun debugSnapshot(): JSONObject {
        check(BuildConfig.DEBUG)
        return JSONObject().put("positionMs", player.currentPosition).put("height", player.videoFormat?.height ?: 0).put("playing", player.isPlaying).put("subtitleTrackCount", player.currentTracks.groups.count { it.type == C.TRACK_TYPE_TEXT }).put("quality", extras.quality.text).put("controlsVisible", extras.visible).put("playLabel", extras.play.contentDescription).put("captionSamples", captionSamples).put("captionsEnabled", !player.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)).put("captionFontScale", captionManager.fontScale).put("liveCaptionBridge", source?.liveCaptions != null).put("liveCaptionStatus", source?.liveCaptions?.debugSummary.orEmpty()).put("nativeTextSelected", player.currentTracks.groups.any { it.type == C.TRACK_TYPE_TEXT && it.isSelected }).put("failure", playerFailure).put("failureDetail", failureDetail)
    }
    internal fun debugRewindCheck() {
        check(BuildConfig.DEBUG); restoreCaptions()
        setParameters(player.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build())
        rewind()
    }
    internal fun debugControls(): NativePlayerExtras { check(BuildConfig.DEBUG); return extras }
    internal fun debugSeek(ms: Long) { check(BuildConfig.DEBUG); player.seekTo(ms); player.play() }
    private companion object {
        const val TICK_MS = 300L
        /** Longer rewinds look for another place in the programme rather than for a missed line. */
        const val REPLAY_CAPTIONS_MS = 60_000L
        const val CHANNEL_COMMIT_MS = 700L
        const val LIVE_TITLE_MS = 60_000L
        const val LIVE_TITLE_FIRST_MS = 5_000L
        val dpadKeys = setOf(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT)
        val mediaKeys = setOf(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE,
            KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_REWIND, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD)
        /** App-level, so that a save queued by a closing player still runs. */
        val saves = OrderedWriter(Executors.newSingleThreadExecutor { Thread(it, "beeb-progress").apply { isDaemon = true } })
        /** Channel ids and names in BBC order; they hardly ever change, so one load serves every live screen. */
        @Volatile var channels: List<Pair<String, String>>? = null
    }
}
