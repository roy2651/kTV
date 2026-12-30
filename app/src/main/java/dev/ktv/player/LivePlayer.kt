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
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import dev.ktv.data.Channel

/** One decoder for both preview and fullscreen. Only a rendered frame counts as a successful tune. */
@OptIn(UnstableApi::class)
class LivePlayer(private val view: PlayerView, private val update: () -> Unit) : Player.Listener {
    private val context = view.context
    private val prefs = context.getSharedPreferences("viewing", Context.MODE_PRIVATE)
    private val handler = Handler(Looper.getMainLooper())
    private val cooldown = mutableMapOf<String, Long>()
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
    private val engine = ExoPlayer.Builder(context)
        .setLoadControl(DefaultLoadControl.Builder()
            .setBufferDurationsMs(10_000, 30_000, 650, 1_500).build())
        .setUsePlatformDiagnostics(false).build()
    private var channel: Channel? = null
    private lateinit var routes: RouteOrder
    private val timeout = Runnable { failOver() }
    private val start = Runnable { play() }
    private val attempted = mutableSetOf<String>()
    private var pending = false
    var hasFrame = false
        private set
    var failed = false
        private set
    val index get() = if (channel == null) 0 else routes.index
    val paused get() = (!engine.playWhenReady || ended) && hasFrame && !failed
    val size get() = engine.videoSize.let { if (hasFrame && it.width > 0) "${it.width}×${it.height}" else "" }
    private val url get() = channel!!.routes[index]
    val ended get() = !pending && engine.playbackState == Player.STATE_ENDED

    init {
        view.player = engine
        engine.addListener(this)
    }

    fun tune(next: Channel, immediate: Boolean = false, manual: Int? = null) {
        if (manual == null && channel?.id == next.id) {
            val active = next.routes.indexOf(url)
            if (active >= 0 && (!failed || channel == next)) {
                if (channel != next) {
                    channel = next
                    routes = RouteOrder(next.routes.size, active)
                }
                if (pending && immediate) play()
                return
            }
        }
        handler.removeCallbacksAndMessages(null)
        channel = null
        engine.stop()
        channel = next
        val preferred = prefs.getString("route/${next.id}", null)
        val initial = next.routes.indexOfFirst { fingerprint(it) == preferred }.coerceAtLeast(0)
        val now = SystemClock.elapsedRealtime()
        val cooling = next.routes.indices.filter { (cooldown[next.routes[it]] ?: 0L) > now }.toSet()
        routes = if (manual == null) RouteOrder(next.routes.size, initial, cooling)
            else RouteOrder(next.routes.size, manual)
        attempted.clear()
        failed = false
        hasFrame = false
        pending = true
        update()
        if (immediate) play() else handler.postDelayed(start, 160)
    }

    private fun play() {
        handler.removeCallbacks(start)
        val entry = channel ?: return
        pending = false
        hasFrame = false
        attempted.add(url)
        val item = MediaItem.Builder().setUri(url)
        if (entry.hls) item.setMimeType(MimeTypes.APPLICATION_M3U8)
        val source = if (entry == sample) {
            DefaultMediaSourceFactory(DefaultDataSource.Factory(context))
        } else remote
        engine.setMediaSource(source.createMediaSource(item.build()))
        engine.prepare()
        engine.play()
        watch()
        update()
    }

    private fun watch() {
        handler.removeCallbacks(timeout)
        handler.postDelayed(timeout, 7000)
    }

    private fun failOver() {
        handler.removeCallbacks(timeout)
        if (failed || pending || channel == null) return
        cooldown[url] = SystemClock.elapsedRealtime() + 120_000
        while (routes.advance()) {
            if (url !in attempted) return play()
        }
        failed = true
        hasFrame = false
        engine.stop()
        update()
    }

    override fun onPlayerError(error: PlaybackException) = failOver()

    override fun onPlaybackStateChanged(playbackState: Int) {
        if (failed || pending || channel == null) return
        when (playbackState) {
            Player.STATE_IDLE -> Unit
            Player.STATE_BUFFERING -> if (engine.playWhenReady) watch()
            Player.STATE_READY -> if (hasFrame) handler.removeCallbacks(timeout)
            Player.STATE_ENDED -> {
                handler.removeCallbacks(timeout)
                if (channel != sample && engine.isCurrentMediaItemLive) return failOver()
            }
        }
        update()
    }

    override fun onRenderedFirstFrame() {
        val entry = channel ?: return
        if (failed || pending) return
        if (engine.playbackState == Player.STATE_READY) handler.removeCallbacks(timeout)
        hasFrame = true
        cooldown.remove(url)
        if (entry != sample) {
            prefs.edit {
                putString("route/${entry.id}", fingerprint(url))
                putString("lastChannel", entry.id)
            }
        }
        update()
    }

    override fun onVideoSizeChanged(videoSize: VideoSize) = update()

    fun status(): String = when {
        failed -> "线路暂不可用  ·  确定重试"
        pending -> "正在选台…"
        ended -> "播放结束  ·  确定重播"
        paused -> "已暂停  ·  确定继续"
        !hasFrame -> "正在连接线路 ${index + 1}…"
        engine.playbackState == Player.STATE_BUFFERING -> "正在缓冲…"
        else -> ""
    }

    fun toggle() {
        val entry = channel ?: return
        when {
            failed || ended -> tune(entry, true, index)
            pending -> play()
            engine.playWhenReady && hasFrame -> {
                engine.pause()
                handler.removeCallbacks(timeout)
            }
            else -> {
                engine.play()
                if (engine.playbackState == Player.STATE_BUFFERING) watch()
            }
        }
        update()
    }

    fun release() {
        handler.removeCallbacksAndMessages(null)
        engine.removeListener(this)
        view.player = null
        engine.release()
    }

    companion object {
        val sample = Channel("播放测试", "本地", listOf("asset:///check.mp4"))
        // Remember the address across list reordering without copying credentials to preferences.
        private fun fingerprint(url: String) = url.hashCode().toString()
    }
}
