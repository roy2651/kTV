package dev.ktv.data

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executors

/** Disk first, then refresh in the foreground. Each source has its own serial writer and cache. */
class Sources(context: Context, private val changed: (Boolean) -> Unit, private val report: (String) -> Unit) {
    enum class Mode(val label: String) { ALL("合并播放源"), FIXED("仅固定清单"), PERSONAL("仅我的订阅") }

    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("viewing", Context.MODE_PRIVATE)
    private val mine = SubscriptionStore(app)
    private val web = SubscriptionStore(app, online = true)
    private val handler = Handler(Looper.getMainLooper())
    private val timer = Runnable { refresh() }
    private var active = false
    private var closed = false
    private var loaded = false
    private var fixed = emptyList<Channel>()
    private var community = Subscription()
    private var fetching = false
    var personal = Subscription()
        private set
    private var editing = false
    var mode = Mode.entries.find { it.name == prefs.getString("mode", "") } ?: Mode.ALL
        private set
    private var onlineStatus = ""
    val channels get() = when (mode) {
        Mode.ALL -> Catalog.merge(personal.channels, fixed, community.channels)
        Mode.FIXED -> fixed
        Mode.PERSONAL -> personal.channels
    }
    val status get() = when {
        !loaded -> "正在读取频道…"
        editing -> "正在更新订阅…"
        mode != Mode.ALL -> mode.label
        fetching -> "更新中"
        else -> onlineStatus
    }

    fun open() {
        personalIo.execute {
            val bundled = app.assets.open("stations.txt").bufferedReader().use { Playlist.parse(it.readText()) }
            val cached = runCatching { mine.read() }.getOrDefault(Subscription())
            val last = runCatching { web.read() }.getOrDefault(Subscription())
            handler.post {
                if (closed) return@post
                fixed = bundled
                personal = cached
                community = last
                if (mode == Mode.PERSONAL && cached.channels.isEmpty()) mode = Mode.ALL
                loaded = true
                changed(true)
                if (active) refresh()
            }
        }
    }

    fun start() {
        active = true
        if (loaded) refresh()
    }

    fun stop() {
        active = false
        handler.removeCallbacks(timer)
    }

    fun close() {
        stop()
        closed = true
        handler.removeCallbacksAndMessages(null)
    }

    fun choose(next: Mode) {
        if (!loaded || next == Mode.PERSONAL && personal.channels.isEmpty()) return
        mode = next
        prefs.edit().putString("mode", next.name).apply()
        changed(true)
        if (active) refresh()
    }

    fun refresh(manual: Boolean = false) {
        if (!active || !loaded) return
        handler.removeCallbacks(timer)
        handler.postDelayed(timer, 6 * 60 * 60 * 1000L)
        if (mode != Mode.FIXED && personal.url.isNotBlank() &&
            (manual || personal.needsRefresh(System.currentTimeMillis()))) {
            val address = personal.url
            edit(replace = false, silent = !manual) { fetch(address) }
        }
        if (mode != Mode.ALL || fetching) return
        fetching = true
        changed(false)
        onlineIo.execute {
            val result = runCatching { web.refreshCommunity() }
            handler.post {
                if (closed) return@post
                fetching = false
                result.onSuccess {
                    community = it
                    onlineStatus = "在线清单已更新"
                }.onFailure {
                    onlineStatus = if (community.channels.isEmpty()) "在线更新失败" else "使用上次缓存"
                }
                changed(mode == Mode.ALL && result.isSuccess)
            }
        }
    }

    fun edit(replace: Boolean = true, silent: Boolean = false, action: SubscriptionStore.() -> Subscription) {
        if (!loaded || editing) return report("正在读取订阅，请稍候")
        editing = true
        changed(false)
        personalIo.execute {
            val result = runCatching { mine.action() }
            handler.post {
                if (closed) return@post
                editing = false
                result.onSuccess {
                    personal = it
                    if (replace && (mode == Mode.FIXED || it.channels.isEmpty())) choose(Mode.ALL)
                    else changed(true)
                    if (!silent && it.channels.isNotEmpty()) report("订阅已更新，共 ${it.channels.size} 个频道")
                }.onFailure {
                    if (!silent) report("订阅读取失败，已保留原清单")
                    changed(false)
                }
            }
        }
    }

    // Serial writers also protect the two AtomicFiles across Activity recreation.
    private companion object {
        val personalIo = Executors.newSingleThreadExecutor()
        val onlineIo = Executors.newSingleThreadExecutor()
    }
}
