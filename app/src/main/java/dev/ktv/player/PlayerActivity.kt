package dev.ktv.player

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import dev.ktv.data.Channel
import dev.ktv.data.SubscriptionStore
import java.util.concurrent.Executors

@OptIn(UnstableApi::class)
class PlayerActivity : Activity(), Player.Listener {
    private lateinit var video: PlayerView
    private lateinit var notice: TextView
    private val ui = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private val prefs by lazy { getSharedPreferences("viewing", MODE_PRIVATE) }
    private var player: ExoPlayer? = null
    private var channels = emptyList<Channel>()
    private var position = 0
    private val channel get() = channels[position]
    private lateinit var routes: RouteOrder
    private var failed = false
    private val sample by lazy { intent.getBooleanExtra(EXTRA_SAMPLE, false) }
    private var wantedId: String? = null
    private val watchdog = Runnable { tryNext() }
    private val hide = Runnable { notice.visibility = View.GONE }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        wantedId = savedInstanceState?.getString(EXTRA_ID) ?: intent.getStringExtra(EXTRA_ID)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        video = PlayerView(this).apply {
            useController = false
            setBackgroundColor(Color.BLACK)
        }
        notice = TextView(this).apply {
            setTextColor(Color.WHITE)
            setBackgroundColor(0xde0b101a.toInt())
            textSize = 18f
            gravity = Gravity.CENTER
            val pad = (resources.displayMetrics.density * 18).toInt()
            setPadding(pad, pad, pad, pad)
        }
        setContentView(FrameLayout(this).apply {
            addView(video, FrameLayout.LayoutParams(-1, -1))
            addView(notice, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        })
        video.setOnClickListener { toggle() }
        if (sample) {
            channels = listOf(Channel("播放测试", "本地", listOf("asset:///check.mp4")))
            return
        }
        message("正在读取频道…")
        io.execute {
            val list = runCatching { SubscriptionStore(applicationContext).read().channels }
                .getOrDefault(emptyList())
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val favorites = prefs.getStringSet("stars", emptySet()).orEmpty()
                channels = if (intent.getBooleanExtra(EXTRA_STARS_ONLY, false)) {
                    list.filter { it.id in favorites }
                } else {
                    val group = intent.getStringExtra(EXTRA_GROUP)
                    if (group == null) list else list.filter { it.group == group }
                }
                position = channels.indexOfFirst { it.id == wantedId }
                if (position < 0) {
                    finish()
                    return@runOnUiThread
                }
                if (player != null) tune(position)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        player = ExoPlayer.Builder(this).setUsePlatformDiagnostics(false).build().also {
            video.player = it
            it.addListener(this)
        }
        if (channels.isNotEmpty()) tune(position)
    }

    override fun onStop() {
        ui.removeCallbacksAndMessages(null)
        video.player = null
        player?.removeListener(this)
        player?.release()
        player = null
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(EXTRA_ID, wantedId)
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        io.shutdownNow()
        super.onDestroy()
    }

    private fun tune(at: Int, start: Int? = null) {
        position = at.mod(channels.size)
        wantedId = channel.id
        routes = RouteOrder(channel.routes.size, start ?: prefs.getInt("last/${channel.id}", 0))
        play()
    }

    private fun play() {
        val engine = player ?: return
        failed = false
        val item = MediaItem.Builder().setUri(channel.routes[routes.index])
        if (channel.hls) {
            item.setMimeType(androidx.media3.common.MimeTypes.APPLICATION_M3U8)
        }
        engine.setMediaItem(item.build())
        engine.prepare()
        engine.play()
        waitForStream()
    }

    private fun waitForStream() {
        message("${channel.name}    ·    线路 ${routes.index + 1}/${channel.routes.size}    正在缓冲…")
        ui.removeCallbacks(watchdog)
        ui.postDelayed(watchdog, 10_000)
    }

    private fun tryNext() {
        ui.removeCallbacks(watchdog)
        if (failed || player == null) return
        if (routes.advance()) play()
        else {
            failed = true
            player?.stop()
            message("${channel.name}   暂时无法播放    ·    确定 重试    ↑ ↓ 换台    返回 退出")
        }
    }

    override fun onPlayerError(error: PlaybackException) = tryNext()

    override fun onPlaybackStateChanged(playbackState: Int) {
        if (failed || channels.isEmpty()) return
        when (playbackState) {
            Player.STATE_IDLE -> Unit
            Player.STATE_BUFFERING -> if (player?.playWhenReady == true) waitForStream()
            Player.STATE_READY -> ui.removeCallbacks(watchdog)
            Player.STATE_ENDED -> {
                ui.removeCallbacks(watchdog)
                message("播放结束    ·    确定 重新播放    ↑ ↓ 换台")
            }
        }
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        if (!isPlaying || channels.isEmpty()) return
        ui.removeCallbacks(watchdog)
        prefs.edit().putInt("last/${channel.id}", routes.index).apply()
        showInfo()
    }

    private fun showInfo() {
        val format = player?.videoFormat
        val size = if (format != null && format.width > 0 && format.height > 0) {
            "    ${format.width}×${format.height}"
        } else ""
        if (sample) {
            message("本地测试    ·    720p  /  50 fps    ·    左右声道交替", true)
            return
        }
        message("${channel.name}$size    ·    线路 ${routes.index + 1}/${channel.routes.size}     ↑ ↓ 换台    ← → 切线路", true)
    }

    private fun message(text: String, temporary: Boolean = false) {
        ui.removeCallbacks(hide)
        notice.text = text
        notice.visibility = View.VISIBLE
        if (temporary) ui.postDelayed(hide, 3500)
    }

    private fun toggle() {
        val engine = player ?: return
        if (channels.isEmpty()) return
        when {
            failed || engine.playbackState == Player.STATE_ENDED -> tune(position)
            engine.playWhenReady -> {
                engine.pause()
                ui.removeCallbacks(watchdog)
                message("已暂停    ·    确定 继续播放")
            }
            else -> {
                engine.play()
                if (engine.playbackState == Player.STATE_BUFFERING) waitForStream()
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (channels.isEmpty()) return super.onKeyDown(keyCode, event)
        if (sample && keyCode in KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_RIGHT) return true
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP -> tune(position - 1)
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> tune(position + 1)
            KeyEvent.KEYCODE_DPAD_LEFT -> tune(position, routes.index - 1)
            KeyEvent.KEYCODE_DPAD_RIGHT -> tune(position, routes.index + 1)
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> if (event.repeatCount == 0) toggle()
            KeyEvent.KEYCODE_INFO, KeyEvent.KEYCODE_MENU -> if (!failed) showInfo()
            else -> return super.onKeyDown(keyCode, event)
        }
        return true
    }

    companion object {
        const val EXTRA_SAMPLE = "sample"
        const val EXTRA_GROUP = "group"
        const val EXTRA_ID = "channel_id"
        const val EXTRA_STARS_ONLY = "starred"
    }
}
