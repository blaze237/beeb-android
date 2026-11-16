// SPDX-License-Identifier: GPL-3.0-or-later
package org.beebplayer.android

import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import android.app.AlertDialog
import android.graphics.Color
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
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
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import org.json.JSONObject
import java.util.concurrent.Executors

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
    private val io = Executors.newSingleThreadExecutor()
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
    private var resume = 0L
    private var temporaryUntil = -1L
    private var originalTextParameters: androidx.media3.common.TrackSelectionParameters? = null
    private var settingTemporaryCaptions = false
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
    private val autoRetry = Runnable { if (alive) { if (!foreground) { retryOnStart = true; return@Runnable }; if (episode == null) player.seekToDefaultPosition(); player.prepare(); player.playWhenReady = true } }
    private var retryOnStart = false
    private var currentSkip: Skip? = null
    private var lastSave = 0L
    // Background lifecycle: the player's media is cleared in onStop (freeing the decoder and buffers) and re-prepared in onStart.
    private var foreground = false
    private var restoreOnStart = false
    private var stoppedPosition = -1L // >= 0 while the media is cleared; the position to resume from
    private val tick = object : Runnable {
        override fun run() {
            if (!alive) { return }
            val pos = player.currentPosition
            val active = source?.skips?.firstOrNull { it.contains(pos) }
            currentSkip = active
            extras.update(active, next)
            if (temporaryUntil >= 0 && pos >= temporaryUntil) restoreCaptions()
            if (System.currentTimeMillis() - lastSave >= 5000) { save(); lastSave = System.currentTimeMillis() }
            main.postDelayed(this, 300)
        }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        api = BbcApi(this); store = LocalStore(this)
        episode = intent.getStringExtra("episode")?.let { Programme.restore(JSONObject(it)) }
        next = intent.getStringExtra("next")?.let { Programme.restore(JSONObject(it)) }
        resume = savedInstanceState?.getLong("position") ?: if (intent.getBooleanExtra("restart", false)) 0 else episode?.let(store::resume) ?: 0
        val renderers = DefaultRenderersFactory(this).setEnableDecoderFallback(true).forceDisableMediaCodecAsynchronousQueueing()
        player = ExoPlayer.Builder(this, renderers).setLoadControl(PlaybackMemory.createLoadControl()).setBandwidthMeter(AdaptiveStreaming.bandwidthMeter(this)).setSeekBackIncrementMs(10_000).setSeekForwardIncrementMs(10_000).build().apply { setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true); setHandleAudioBecomingNoisy(true) }
        val root = object : FrameLayout(this) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean = if (handlePlaybackKey(event)) true else super.dispatchKeyEvent(event)
        }.apply { setBackgroundColor(Color.BLACK) }
        view = PlayerView(this).apply { player = this@PlaybackActivity.player; useController = true; controllerShowTimeoutMs = CONTROLS_TIMEOUT_MS; controllerAutoShow = true; setShowSubtitleButton(true); keepScreenOn = true }
        root.addView(view, FrameLayout.LayoutParams(-1, -1))
        extras = NativePlayerExtras(this, player, view, episode, intent.getStringExtra("title").orEmpty(), ::playNext)
        root.addView(extras, FrameLayout.LayoutParams(-1, -1))
        status = text("Finding the best available stream…", 20f).apply { setBackgroundColor(0xCC101016.toInt()); maxWidth = dp(650) }
        root.addView(status, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        errorText = text("", 19f).apply { maxWidth = dp(650); gravity = Gravity.CENTER }
        retryButton = button("Retry") { autoRetries = 0; retryAction?.invoke() }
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
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { if (extras.visible && player.isPlaying) extras.hide() else finish() }
        })
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY) { status.visibility = View.GONE; extras.onPlaying(); extras.ready(); badge(); extras.scheduleHide() }
                if (state == Player.STATE_ENDED) { episode?.let { store.update(it, next, player.duration, player.duration, true) }; extras.onEnded(next) }
                diagnostic("state-$state")
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) { if (isPlaying) autoRetries = 0; extras.update(); if (isPlaying) extras.scheduleHide() else if (player.playbackState == Player.STATE_READY) extras.show() }
            override fun onVideoSizeChanged(videoSize: VideoSize) { badge(); diagnostic("video") }
            override fun onTracksChanged(tracks: Tracks) { badge(); diagnostic("tracks") }
            override fun onCues(cueGroup: androidx.media3.common.text.CueGroup) { if (cueGroup.cues.isNotEmpty()) captionSamples++; diagnostic("captions") }
            override fun onTrackSelectionParametersChanged(parameters: TrackSelectionParameters) {
                if (!settingTemporaryCaptions && temporaryUntil >= 0) { originalTextParameters = null; temporaryUntil = -1; extras.dismissTransientNotice() }
            }
            override fun onPlayerError(error: PlaybackException) {
                playerFailure = error.errorCodeName
                failureDetail = (error.cause as? androidx.media3.exoplayer.ExoTimeoutException)?.let { "timeout operation ${it.timeoutOperation}" } ?: error.cause?.javaClass?.simpleName.orEmpty()
                val recovery = playerRecovery(error.errorCode, error.cause, autoRetries)
                if (recovery == PlayerRecovery.REJOIN_LIVE_EDGE) { player.seekToDefaultPosition(); player.prepare() }
                else if (source?.uhd == true && !fallback && episode != null) { fallback = true; resume = player.currentPosition; resolve(false) }
                else if (recovery == PlayerRecovery.AUTO_RETRY) scheduleAutoRetry()
                else { showError(friendlyPlayerError(error)) { retryPlayback() } }
                diagnostic("error-${error.errorCodeName}")
            }
        })
        if (!(BuildConfig.DEBUG && intent.getBooleanExtra("testNoPlayback", false))) resolve(true)
        main.post(tick)
        if (next == null && episode != null) {
            val current = episode!!
            io.execute {
                val following = runCatching { api.episodes(Programme(current.showId, current.title)).let { items -> items.indexOfFirst { it.id == current.id }.takeIf { it >= 0 }?.let { items.getOrNull(it + 1) } } }.getOrNull()
                main.post { if (alive) { next = following; if (player.playbackState == Player.STATE_ENDED) extras.onEnded(following) } }
            }
        }
    }
    private fun resolve(allowUhd: Boolean) {
        lastAllowUhd = allowUhd
        hideError()
        status.text = if (fallback) "UHD could not play. Trying HD…" else "Finding the best available stream…"; status.visibility = View.VISIBLE
        io.execute {
            val result = runCatching {
                if (BuildConfig.DEBUG && intent.hasExtra("testStream")) {
                    val url = intent.getStringExtra("testStream")!!; require(url.startsWith("https://")); Stream(url, caption = intent.getStringExtra("testCaption").orEmpty())
                } else episode?.let { api.stream(it, allowUhd && supportsUhd()) } ?: api.live(intent.getStringExtra("channel") ?: error("Missing episode"))
            }
            main.post { if (alive) result.fold(::prepare) { error -> showError(friendlyError(error)) { resolve(lastAllowUhd) }; diagnostic("lookup-failed") } }
        }
    }
    private fun showError(message: String, retry: () -> Unit) {
        status.visibility = View.GONE
        errorText.text = message
        retryAction = retry
        errorCard.visibility = View.VISIBLE
        extras.show()
        retryButton.requestFocus()
    }
    /** Silent retry with backoff; VOD keeps its position across prepare(), live rejoins the live edge. */
    private fun scheduleAutoRetry() {
        cancelAutoRetry()
        hideError()
        status.text = "Reconnecting…"; status.visibility = View.VISIBLE
        main.postDelayed(autoRetry, autoRetryDelayMs(autoRetries++))
    }
    private fun cancelAutoRetry() { main.removeCallbacks(autoRetry); retryOnStart = false }
    private fun hideError() { cancelAutoRetry(); retryAction = null; if (::errorCard.isInitialized) errorCard.visibility = View.GONE }
    private fun retryPlayback() { val current = source; if (current != null) prepare(current) else resolve(lastAllowUhd) }
    private fun friendlyPlayerError(error: PlaybackException): String {
        var cause: Throwable? = error.cause
        while (cause != null) {
            if (cause is java.net.UnknownHostException || cause is java.net.ConnectException || cause is java.net.NoRouteToHostException) return "You're offline. Check your connection, then try again."
            if (cause is androidx.media3.exoplayer.ExoTimeoutException) return "The connection timed out. Try again."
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
        if (!foreground) { source = stream; restoreOnStart = true; if (stoppedPosition < 0) stoppedPosition = resume; return }
        playerFailure = ""
        hideError()
        source = stream
        val base = android.net.Uri.parse(stream.liveCaptions?.authorisationUrl ?: stream.url)
        val data = ResolvingDataSource.Factory(OkHttpDataSource.Factory(api.http)) { spec ->
            // Preserve same-host manifest authorisation on relative segment/playlist requests.
            if (spec.uri.host == base.host && !base.encodedQuery.isNullOrEmpty() && spec.uri.encodedQuery.isNullOrEmpty()) spec.withUri(spec.uri.buildUpon().encodedQuery(base.encodedQuery).build()) else spec
        }
        val builder = MediaItem.Builder().setUri(stream.url).setMediaId(episode?.id ?: "live").setMediaMetadata(MediaMetadata.Builder().setTitle(episode?.title ?: intent.getStringExtra("title")).setSubtitle(episode?.subtitle).setDescription(episode?.summary).build())
        if (stream.uhd) builder.setMimeType(MimeTypes.APPLICATION_MPD)
        if (stream.caption.isNotEmpty()) builder.setSubtitleConfigurations(listOf(MediaItem.SubtitleConfiguration.Builder(android.net.Uri.parse(stream.caption)).setMimeType(MimeTypes.APPLICATION_TTML).setLanguage("en").setLabel("English").build()))
        val media = builder.build()
        val upstream: DataSource.Factory = stream.liveCaptions?.let { captions -> DataSource.Factory { LiveCaptionDataSource(data.createDataSource(), captions) } } ?: data
        val factory = DefaultMediaSourceFactory(DefaultDataSource.Factory(this, upstream))
        // Live starts at the live edge. Passing the VOD resume value (zero) seeks into the DVR window.
        val startPosition = if (episode == null && !(BuildConfig.DEBUG && intent.hasExtra("testStream"))) C.TIME_UNSET else resume
        player.trackSelectionParameters = AdaptiveStreaming.videoLimits(player.trackSelectionParameters, stream.uhd)
        player.setMediaSource(factory.createMediaSource(media), startPosition)
        player.prepare(); player.playWhenReady = true
        val manager = getSystemService(CAPTIONING_SERVICE) as android.view.accessibility.CaptioningManager
        applyCaptionAppearance()
        if (manager.isEnabled) player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().setPreferredTextLanguage(manager.locale?.language ?: "en").setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false).build()
        else player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
        extras.play.requestFocus(); extras.show()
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
    private fun playNext() {
        val upcoming = next ?: return
        save()
        startActivity(android.content.Intent(this, PlaybackActivity::class.java).putExtra("episode", upcoming.json().toString()))
        finish()
    }
    private fun rewind(focusSeekBar: Boolean = false) {
        if (!player.isCurrentMediaItemSeekable) { if (focusSeekBar) extras.showOnSeekBar() else extras.show(); return }
        val previous = player.currentPosition
        val captionsWereTemporary = temporaryUntil >= 0
        if (store.autoCaptions() && player.currentTracks.groups.any { it.type == C.TRACK_TYPE_TEXT && it.isSupported } && (temporaryUntil >= 0 || player.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT))) {
            if (temporaryUntil < 0) originalTextParameters = player.trackSelectionParameters
            temporaryUntil = maxOf(temporaryUntil, previous)
            settingTemporaryCaptions = true
            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false).setPreferredTextLanguage("en").setSelectUndeterminedTextLanguage(true).build()
            settingTemporaryCaptions = false
        }
        if (player.isCurrentMediaItemSeekable) player.seekTo(maxOf(0, previous - 10_000))
        if (focusSeekBar) extras.showOnSeekBar() else extras.show(); if (temporaryUntil >= 0) extras.replayNotice(announce = !captionsWereTemporary)
    }
    private fun restoreCaptions() { settingTemporaryCaptions = true; originalTextParameters?.let { player.trackSelectionParameters = it }; originalTextParameters = null; temporaryUntil = -1; settingTemporaryCaptions = false; extras.dismissTransientNotice() }
    private fun save() { if (stoppedPosition >= 0) return; episode?.let { store.update(it, next, player.currentPosition, player.duration) } }
    override fun onSaveInstanceState(outState: Bundle) { outState.putLong("position", if (stoppedPosition >= 0) stoppedPosition else player.currentPosition); super.onSaveInstanceState(outState) }
    override fun onStart() {
        super.onStart()
        foreground = true
        if (!::player.isInitialized) return
        main.removeCallbacks(tick); main.post(tick)
        if (retryOnStart) { retryOnStart = false; main.post(autoRetry) }
        val stream = source
        if (restoreOnStart && stream != null) {
            restoreOnStart = false
            resume = stoppedPosition.coerceAtLeast(0)
            stoppedPosition = -1
            // prepare() re-derives caption tracks from system settings; keep the viewer's in-session choice instead.
            val captions = player.trackSelectionParameters
            prepare(stream)
            // Return paused with the controller showing, matching onPause; live re-joins the live edge in prepare().
            player.playWhenReady = false
            settingTemporaryCaptions = true; player.trackSelectionParameters = captions; settingTemporaryCaptions = false
        }
    }
    override fun onStop() {
        foreground = false
        if (::player.isInitialized) {
            main.removeCallbacks(tick)
            val state = player.playbackState
            // Media3 guidance (API 24+): free the codec and buffers when no longer visible. Only an active
            // stream is stopped; errors (already idle) and ended playback keep their on-screen state.
            if (!isFinishing && source != null && stoppedPosition < 0 && (state == Player.STATE_BUFFERING || state == Player.STATE_READY)) {
                save()
                if (temporaryUntil >= 0) restoreCaptions()
                stoppedPosition = player.currentPosition
                restoreOnStart = true
                player.stop(); player.clearMediaItems()
            }
        }
        super.onStop()
    }
    override fun onPause() { if (::player.isInitialized) { save(); player.pause() }; SyncManager.request(this, minIntervalMs = 30_000L); super.onPause() }
    override fun onDestroy() { alive = false; main.removeCallbacksAndMessages(null); io.shutdownNow(); captionManager.removeCaptioningChangeListener(captionListener); extras.dispose(); player.release(); super.onDestroy() }
    // Overriding Activity.dispatchKeyEvent is public API; lint's RestrictedApi hit comes from ComponentActivity's androidx.core annotation.
    @android.annotation.SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // Activity-level handling: views lose focus when the controller hides
        // (Fire OS 7.1 drops DPAD keys with null focus before they reach views).
        if (handlePlaybackKey(event)) return true
        return super.dispatchKeyEvent(event)
    }
    private fun handlePlaybackKey(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN && event.action != KeyEvent.ACTION_UP) return false
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_MEDIA_REWIND -> { rewind(); return true }
                KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { if (player.isCurrentMediaItemSeekable) player.seekTo(player.currentPosition + 10_000); extras.show(); return true }
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> { if (player.playWhenReady) player.pause() else player.play(); extras.show(); return true }
                KeyEvent.KEYCODE_MEDIA_PLAY -> { player.play(); extras.show(); return true }
                KeyEvent.KEYCODE_MEDIA_PAUSE -> { player.pause(); extras.show(); return true }
                KeyEvent.KEYCODE_DPAD_UP -> if (!extras.visible && !extras.skip.hasFocus()) { extras.show(); return true }
                    else if (extras.visible && extras.focusTransportFromSeek()) { return true }
                KeyEvent.KEYCODE_DPAD_DOWN -> if (!extras.visible && !extras.skip.hasFocus()) { extras.showOnSeekBar(); return true }
                KeyEvent.KEYCODE_DPAD_LEFT -> if (!extras.visible && !extras.skip.hasFocus()) { rewind(focusSeekBar = true); return true }
                KeyEvent.KEYCODE_DPAD_RIGHT -> if (!extras.visible && !extras.skip.hasFocus()) { if (player.isCurrentMediaItemSeekable) player.seekTo(player.currentPosition + 10_000); extras.showOnSeekBar(); return true }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> when (centerKeyAction(focusedAction())) {
                    CenterKeyAction.ACTIVATE_FOCUSED -> return false
                    CenterKeyAction.TOGGLE_PLAY_PAUSE -> { if (player.playWhenReady) player.pause() else player.play(); extras.show(); return true }
                }
            }
            if (event.keyCode in listOf(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT)) {
                if (!extras.visible && !extras.skip.hasFocus()) { extras.show(); return true }
                extras.show(false)
            }
        }
        return false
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
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
        rewind()
    }
    internal fun debugControls(): NativePlayerExtras { check(BuildConfig.DEBUG); return extras }
    internal fun debugSeek(ms: Long) { check(BuildConfig.DEBUG); player.seekTo(ms); player.play() }
}

/** OK policy: click the focused action, otherwise toggle play/pause — even with the controller hidden. */
internal enum class CenterKeyAction { TOGGLE_PLAY_PAUSE, ACTIVATE_FOCUSED }

internal fun centerKeyAction(focusedIsAction: Boolean) =
    if (focusedIsAction) CenterKeyAction.ACTIVATE_FOCUSED else CenterKeyAction.TOGGLE_PLAY_PAUSE
