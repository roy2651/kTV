package dev.ktv.player

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.core.content.edit
import androidx.media3.common.*
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import dev.ktv.data.Channel
import dev.ktv.data.Playlist
import androidx.media3.exoplayer.source.ProgressiveMediaSource

/** One decoder for both preview and fullscreen. Only a rendered frame counts as a successful tune. */
@OptIn(UnstableApi::class)
internal class LivePlayer(
    private val view: PlayerView,
    private val history: RouteHistory = RouteHistory(view.context),
    private val watched: (Channel) -> Unit = {},
    private val update: () -> Unit
) : Player.Listener {
    private val context = view.context
    private val prefs = context.getSharedPreferences("viewing", Context.MODE_PRIVATE)
    private val handler = Handler(Looper.getMainLooper())
    private var startedAt = 0L
    private var firstMs = 0L
    private var stalls = 0
    private var stable = false
    private val markStall = Runnable {
        if (hasFrame && engine.playWhenReady && engine.playbackState == Player.STATE_BUFFERING &&
            engine.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE && stalls < 3) {
            stalls++
            stable = false
            record(Outcome.STALL)
        }
    }
    private val markStable = Runnable {
        if (hasFrame && engine.isPlaying && !failed && !pending && !retryOnResume) {
            stable = true
            record(Outcome.STABLE)
        }
    }
    private val http = DefaultHttpDataSource.Factory().setConnectTimeoutMs(4000).setReadTimeoutMs(6000)
    private val remote = DefaultMediaSourceFactory(context).setDataSourceFactory(http)
        .setLoadErrorHandlingPolicy(object : DefaultLoadErrorHandlingPolicy() {
            override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorInfo): Long {
                val error = loadErrorInfo.exception as? HttpDataSource.InvalidResponseCodeException
                // A missing playlist should fail over immediately. Keep normal retries for live segments.
                if (loadErrorInfo.mediaLoadData.dataType == C.DATA_TYPE_MANIFEST &&
                    error?.responseCode in setOf(401, 403, 404, 410)) return C.TIME_UNSET
                return super.getRetryDelayMsFor(loadErrorInfo)
            }
        })
    private val multicast = ProgressiveMediaSource.Factory { MulticastSource(context) }
        .setLoadErrorHandlingPolicy(DefaultLoadErrorHandlingPolicy(0))
    // A TV's UI can be 1920×1080 even when its decoder accepts UHD video.
    private val selector = DefaultTrackSelector(context).apply {
        setParameters(buildUponParameters()
            .clearViewportSizeConstraints()
            .clearVideoSizeConstraints()
            .setForceHighestSupportedBitrate(history.preferQuality)
            .setExceedRendererCapabilitiesIfNecessary(false))
    }
    // Goldfish AVC retains the old crop rectangle after a resolution switch. Let Media3
    // reopen this decoder on size changes, while preserving its supported track sizes.
    private val renderers = DefaultRenderersFactory(context).setMediaCodecSelector { type, secure, tunnel ->
        MediaCodecSelector.DEFAULT.getDecoderInfos(type, secure, tunnel).map { codec ->
            if (codec.name != "c2.goldfish.h264.decoder" || !codec.adaptive) codec
            else MediaCodecInfo.newInstance(codec.name, codec.mimeType, codec.codecMimeType,
                codec.capabilities, codec.hardwareAccelerated, codec.softwareOnly, codec.vendor,
                /* forceDisableAdaptive = */ true, codec.secure)
        }
    }
    private val engine = ExoPlayer.Builder(context, renderers)
        .setTrackSelector(selector)
        .setAudioAttributes(AudioAttributes.DEFAULT, true)
        .setVideoChangeFrameRateStrategy(C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF)
        .setLoadControl(DefaultLoadControl.Builder()
            .setTargetBufferBytes(32 * 1024 * 1024)
            .setBufferDurationsMs(10_000, 30_000, 650, 1_500).build())
        .setUsePlatformDiagnostics(false).build()
    private var channel: Channel? = null
    private lateinit var routes: RouteOrder
    private val timeout = Runnable { failOver(Outcome.TIMEOUT) }
    private val start = Runnable { play() }
    private val attempted = mutableSetOf<String>()
    private var opened = 0
    private var recordedAttempt = false
    private var firstDeadline = 0L
    private var tuneDeadline = 0L
    private var pending = false
    private var retryOnResume = false
    private var blocked = false
    var hasFrame = false
        private set
    var failed = false
        private set
    val index get() = if (channel == null) 0 else routes.index
    val paused get() = retryOnResume || ((!engine.playWhenReady || ended) && hasFrame && !failed)
    val size get() = engine.videoSize.let { if (hasFrame && it.width > 0) "${it.width}×${it.height}" else "" }
    private val url get() = channel!!.routes[index]
    val ended get() = !pending && engine.playbackState == Player.STATE_ENDED

    init {
        view.player = engine
        engine.addListener(this)
    }

    fun tune(next: Channel, immediate: Boolean = false, manual: Int? = null, startPaused: Boolean = false) {
        if (manual == null && channel?.id == next.id) {
            val active = next.routes.indexOf(url)
            if (active >= 0 && (!failed || channel == next)) {
                if (channel != next) {
                    channel = next
                    routes = history.order(next, active)
                }
                if (pending && immediate) play()
                return
            }
        }
        // A refresh can rotate all URLs of the same station while the viewer is paused.
        val keepPaused = startPaused || (manual == null && channel?.id == next.id && paused && !engine.playWhenReady)
        handler.removeCallbacksAndMessages(null)
        channel = null
        engine.stop()
        channel = next
        routes = history.order(next, manual)
        attempted.clear()
        opened = 0
        tuneDeadline = 0L
        // A feed refresh or a new Activity must not re-open a failed codec unattended.
        blocked = manual == null && (prefs.getBoolean("blocked/${next.id}", false) || history.isolated(url))
        retryOnResume = keepPaused && !blocked
        failed = blocked
        hasFrame = false
        pending = !keepPaused && !blocked
        if (!pending) {
            engine.pause()
            engine.clearMediaItems()
        }
        update()
        if (!pending) return
        if (immediate) play() else handler.postDelayed(start, if (history.compatible) 400 else 160)
    }

    fun applyQuality() {
        selector.setParameters(selector.buildUponParameters().setForceHighestSupportedBitrate(history.preferQuality))
    }

    val formatInfo: String get() {
        if (!hasFrame) return ""
        val format = engine.videoFormat ?: return size
        val resolution = size
        return buildList {
            if (resolution.isNotEmpty()) add(resolution)
            format.sampleMimeType?.substringAfter('/')?.let { add(it.uppercase()) }
            if (format.frameRate > 0) add("%.1f fps".format(format.frameRate))
            if (format.bitrate > 0) add("标称 %.1f Mbps".format(format.bitrate / 1_000_000.0))
        }.joinToString("  ·  ")
    }

    private fun record(outcome: Outcome) {
        if (channel != null && channel != sample) {
            history.record(url, outcome, firstMs, if (hasFrame) engine.videoSize.height else 0, stalls,
                newAttempt = !recordedAttempt)
            recordedAttempt = true
        }
    }

    private fun watchStability() {
        handler.removeCallbacks(markStable)
        if (hasFrame && !stable && engine.isPlaying && !failed && !pending && !retryOnResume) {
            handler.postDelayed(markStable, 15_000)
        }
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) = watchStability()

    private fun play() {
        handler.removeCallbacks(start)
        val entry = channel ?: return
        handler.removeCallbacks(markStable)
        handler.removeCallbacks(markStall)
        pending = false
        hasFrame = false
        stable = false
        stalls = 0
        firstMs = 0
        val source = if (entry == sample) {
            DefaultMediaSourceFactory(DefaultDataSource.Factory(context))
        } else remote
        // Missing modules (e.g. SmoothStreaming) throw before onPlayerError can run.
        // Walk unsupported routes iteratively, even for a long imported playlist.
        while (true) {
            startedAt = SystemClock.elapsedRealtime()
            recordedAttempt = false
            attempted.add(url)
            val item = MediaItem.Builder().setUri(url)
            if (entry.hls) item.setMimeType(MimeTypes.APPLICATION_M3U8)
            val media = try {
                if (Playlist.isMulticast(url)) {
                    multicast.createMediaSource(item.setMimeType(MimeTypes.VIDEO_MP2T).build())
                } else source.createMediaSource(item.build())
            } catch (_: IllegalStateException) {
                if (!advanceOrStop()) return
                continue
            }
            opened++
            firstDeadline = 0L
            engine.setMediaSource(media)
            break
        }
        engine.prepare()
        engine.play()
        watch()
        update()
    }

    private fun watch() {
        handler.removeCallbacks(timeout)
        if (!engine.playWhenReady || engine.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE) return
        if (hasFrame) {
            handler.postDelayed(timeout, 7000)
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (tuneDeadline == 0L) tuneDeadline = now + TUNE_BUDGET
        if (firstDeadline == 0L) {
            val allowance = when {
                history.compatible || channel?.routes?.size == 1 -> 7000L
                opened == 1 -> 5500L
                else -> 4250L
            }
            firstDeadline = minOf(tuneDeadline, now + allowance)
        }
        handler.postDelayed(timeout, (firstDeadline - now).coerceAtLeast(0L))
    }

    private fun failOver(reason: Outcome = Outcome.INPUT) {
        handler.removeCallbacks(timeout)
        if (failed || pending || channel == null || retryOnResume) return
        if (advanceOrStop(reason)) play()
    }

    private fun advanceOrStop(reason: Outcome = Outcome.INPUT): Boolean {
        record(reason)
        if (history.compatible || opened >= MAX_OPENS ||
            (tuneDeadline != 0L && SystemClock.elapsedRealtime() >= tuneDeadline)) {
            stopFailed()
            return false
        }
        val entry = channel ?: return false
        if (attempted.size < MAX_ATTEMPTS && routes.advance { index ->
                val next = entry.routes[index]
                next !in attempted && !history.isolated(next)
            }) return true
        stopFailed()
        return false
    }

    private fun stopFailed() {
        handler.removeCallbacksAndMessages(null)
        failed = true
        retryOnResume = false
        hasFrame = false
        engine.pause()
        engine.stop()
        if (blocked) engine.clearMediaItems()
        update()
    }

    override fun onPlayerError(error: PlaybackException) {
        val entry = channel ?: return
        if (failed || pending) return
        // Only input errors can safely try another stream. Stop on unexpected renderer,
        // decoder, audio output or internal failures instead of cycling hardware resources.
        val sourceFailure = when (error.errorCode) {
            in PlaybackException.ERROR_CODE_IO_UNSPECIFIED..PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
            in PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED..PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,
            PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW -> true
            else -> false
        }
        if (!sourceFailure) {
            blocked = true
            record(Outcome.OUTPUT)
            prefs.edit { putBoolean("blocked/${entry.id}", true) }
            return stopFailed()
        }
        if (paused || engine.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE) {
            // A playlist refresh may fail while paused. Do not resume audio on another route.
            engine.pause()
            suspendPlayback()
            update()
            return
        }
        if (!history.compatible && opened < MAX_OPENS && hasFrame &&
            error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
            // Reload at the live edge once. Until a new frame arrives, errors use normal failover.
            play()
        } else failOver()
    }

    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
        if (failed || pending || channel == null) return
        if (!playWhenReady) {
            handler.removeCallbacks(timeout)
            handler.removeCallbacks(markStall)
        }
        if (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS && !playWhenReady) {
            suspendPlayback()
        }
        update()
    }

    override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) {
        if (failed || pending || channel == null || retryOnResume) return
        if (playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE) {
            firstDeadline = 0L
            tuneDeadline = 0L
            handler.removeCallbacks(timeout)
            handler.removeCallbacks(markStall)
        } else if (!hasFrame || engine.playbackState == Player.STATE_BUFFERING) watch()
        update()
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
        if (failed || pending || channel == null) return
        handler.removeCallbacks(markStall)
        when (playbackState) {
            Player.STATE_IDLE -> Unit
            Player.STATE_BUFFERING -> if (engine.playWhenReady) {
                if (hasFrame && stalls < 3 && engine.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE) {
                    // Ignore short transitions while switching adaptive tracks.
                    handler.postDelayed(markStall, 1000)
                }
                watch()
            }
            Player.STATE_READY -> if (hasFrame) handler.removeCallbacks(timeout)
            Player.STATE_ENDED -> {
                handler.removeCallbacks(timeout)
                if (channel != sample && engine.playWhenReady &&
                    (!hasFrame || engine.isCurrentMediaItemLive)) return failOver()
            }
        }
        update()
    }

    override fun onRenderedFirstFrame() {
        val entry = channel ?: return
        if (failed || pending || retryOnResume) return
        if (engine.playbackState == Player.STATE_READY) handler.removeCallbacks(timeout)
        if (hasFrame) return
        hasFrame = true
        tuneDeadline = 0L
        firstMs = (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(0)
        record(Outcome.FRAME)
        watchStability()
        if (prefs.contains("blocked/${entry.id}")) prefs.edit { remove("blocked/${entry.id}") }
        if (entry != sample) {
            watched(entry)
            prefs.edit {
                putString("route/${entry.id}", fingerprint(url))
                putString("lastChannel", entry.id)
            }
        }
        update()
    }

    override fun onVideoSizeChanged(videoSize: VideoSize) {
        if (channel != null && hasFrame && stable && engine.isPlaying && videoSize.height > 0 &&
            history.lookup(url)?.height != videoSize.height) {
            record(Outcome.STABLE)
        }
        update()
    }

    fun status(): String = when {
        blocked -> "播放异常，已停止  ·  确定重试或换台"
        failed && channel?.multicastOnly == true ->
            "未收到可播放的组播信号\n请检查 IPTV 网络  ·  确定重试"
        failed && history.compatible -> "兼容模式已停止  ·  确定重试或手动换线"
        failed -> "线路暂不可用  ·  确定重试"
        pending -> "正在选台…"
        ended -> "播放结束  ·  确定重播"
        paused -> "已暂停  ·  确定继续"
        !hasFrame && channel != null && Playlist.isMulticast(url) -> "正在接收 IPTV 组播…"
        !hasFrame -> "正在连接线路 ${index + 1}…"
        engine.playbackState == Player.STATE_BUFFERING -> "正在缓冲…"
        else -> ""
    }

    fun toggle() {
        val entry = channel ?: return
        when {
            failed || ended || retryOnResume -> tune(entry, true, index)
            pending -> play()
            engine.playWhenReady && hasFrame -> {
                engine.pause()
                handler.removeCallbacks(timeout)
                if (Playlist.isMulticast(url)) suspendPlayback()
            }
            !engine.playWhenReady -> {
                engine.play()
                if (engine.playbackState == Player.STATE_BUFFERING) watch()
            }
        }
        update()
    }

    private fun suspendPlayback() {
        handler.removeCallbacksAndMessages(null)
        retryOnResume = true
        hasFrame = false
        engine.stop()
        engine.clearMediaItems()
    }

    fun release() {
        handler.removeCallbacksAndMessages(null)
        engine.removeListener(this)
        view.player = null
        engine.release()
    }

    companion object {
        private const val MAX_ATTEMPTS = 8
        private const val MAX_OPENS = 3
        private const val TUNE_BUDGET = 14_000L
        val sample = Channel("播放测试", "本地", listOf("asset:///check.mp4"))
        // Remember the address across list reordering without copying credentials to preferences.
        private fun fingerprint(url: String) = url.hashCode().toString()
    }
}
