package dev.ktv.data

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.core.content.edit
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask

/** User edits are ordered across Activity recreation. Automatic refreshes have separate, bounded I/O. */
class Sources(context: Context, private val changed: (Boolean) -> Unit, private val report: (String) -> Unit) {
    enum class Mode(val label: String) { ALL("合并播放源"), FIXED("仅固定清单"), PERSONAL("仅我的订阅") }

    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("viewing", Context.MODE_PRIVATE)
    private val stores = List(LIMIT) { SubscriptionStore(app, slot = it) }
    private val web = SubscriptionStore(app, online = true)
    private val handler = Handler(Looper.getMainLooper())
    private val timer = Runnable { refresh() }
    private var active = false
    private var closed = false
    var loaded = false
        private set
    private var fixed = emptyList<Channel>()
    private var telecom = emptyList<Channel>()
    var logoNames: Set<String> = emptySet()
        private set
    val homeNetwork get() = if (mode == Mode.PERSONAL) emptyList() else telecom
    private var community = Subscription()
    private var fetching = false
    private val entries = sortedMapOf<Int, Subscription>()
    private val updates = mutableMapOf<Int, FutureTask<Unit>>()
    private val errors = mutableMapOf<Int, String>()
    private var editing: Int? = null
    val subscriptions: Map<Int, Subscription> get() = entries
    val freeSlot get() = stores.indices.firstOrNull { it !in entries && it != editing }
    fun enabled(slot: Int) = !prefs.getBoolean("disabledFeed/$slot", false)
    private val selected get() = entries.filterKeys(::enabled).values
    val hasPersonal get() = entries.keys.any(::enabled)
    val canUpdate get() = mode == Mode.ALL || mode == Mode.PERSONAL && selected.any { it.url.isNotEmpty() }
    fun state(slot: Int) = when {
        editing == slot || slot in updates -> "更新中"
        !enabled(slot) -> "停用"
        else -> errors[slot] ?: "启用"
    }

    var mode = Mode.entries.find { it.name == prefs.getString("mode", "") } ?: Mode.ALL
        private set
    private var onlineStatus = ""
    val channels get() = when (mode) {
        Mode.ALL -> Catalog.home(selected.flatMap { it.channels }, fixed, community.channels, telecom)
        Mode.FIXED -> Catalog.home(emptyList(), fixed, telecom)
        Mode.PERSONAL -> Catalog.merge(selected.flatMap { it.channels })
    }
    val status get() = when {
        !loaded -> "正在读取频道…"
        editing != null || updates.isNotEmpty() -> "正在更新订阅…"
        mode != Mode.FIXED && errors.keys.any(::enabled) -> "部分订阅沿用缓存"
        mode != Mode.ALL -> mode.label
        fetching -> "更新中"
        else -> onlineStatus
    }

    fun open() {
        personalIo.execute {
            val bundled = app.assets.open("stations.txt").bufferedReader().use { Playlist.parse(it.readText()) }
            val local = app.assets.open("jiangsu.txt").bufferedReader().use {
                Playlist.parse(it.readText(), multicast = true)
            }
            val cached = stores.map { store -> runCatching { store.read() }.getOrDefault(Subscription()) }
            val last = runCatching { web.read() }.getOrDefault(Subscription())
            handler.post {
                if (closed) return@post
                fixed = bundled
                telecom = local
                logoNames = (bundled + local).mapTo(mutableSetOf()) { it.id.removePrefix("stream/") }
                cached.forEachIndexed { slot, sub -> if (sub.channels.isNotEmpty()) entries[slot] = sub }
                community = last
                if (mode == Mode.PERSONAL && !hasPersonal) mode = Mode.FIXED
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
        updates.keys.toList().forEach(::cancel)
    }

    fun close() {
        stop()
        closed = true
        handler.removeCallbacksAndMessages(null)
    }

    fun choose(next: Mode) {
        if (!loaded || next == Mode.PERSONAL && !hasPersonal) return
        mode = next
        prefs.edit { putString("mode", next.name) }
        if (next == Mode.FIXED) updates.keys.toList().forEach(::cancel)
        changed(true)
        if (active) refresh()
    }

    fun setEnabled(slot: Int, enabled: Boolean) {
        if (slot !in entries || slot == editing) return
        if (!enabled) cancel(slot)
        prefs.edit { putBoolean("disabledFeed/$slot", !enabled) }
        if (mode == Mode.PERSONAL && !hasPersonal) return choose(Mode.FIXED)
        if (enabled && mode == Mode.FIXED) return choose(Mode.PERSONAL)
        changed(mode != Mode.FIXED)
        if (enabled && active && entries[slot]?.needsRefresh(System.currentTimeMillis()) == true) update(slot)
    }

    fun refresh(manual: Boolean = false) {
        if (!active || !loaded) return
        handler.removeCallbacks(timer)
        handler.postDelayed(timer, 6 * 60 * 60 * 1000L)
        if (mode != Mode.FIXED) {
            for ((slot, sub) in entries) {
                if (manual || sub.needsRefresh(System.currentTimeMillis())) update(slot, manual)
            }
        }
        if (mode != Mode.ALL || fetching) return
        fetching = true
        val previous = community
        changed(false)
        onlineIo.execute {
            val result = runCatching { web.refreshCommunity(previous) }
            handler.post {
                if (closed) return@post
                fetching = false
                result.onSuccess {
                    community = it
                    onlineStatus = "在线清单已更新"
                }.onFailure {
                    onlineStatus = if (community.channels.isEmpty()) "在线更新失败" else "使用上次缓存"
                }
                changed(mode == Mode.ALL && result.isSuccess && previous.channels != community.channels)
            }
        }
    }

    private fun cancel(slot: Int) {
        updates.remove(slot)?.cancel(true)
    }

    fun update(slot: Int, manual: Boolean = false) {
        val previous = entries[slot] ?: return
        if (!active || !enabled(slot) || previous.url.isBlank()) return
        if (slot == editing || slot in updates) {
            if (manual) report("订阅 ${slot + 1} 正在更新")
            return
        }
        lateinit var task: FutureTask<Unit>
        task = FutureTask {
            val result = runCatching { stores[slot].fetch(previous.url, previous) { !task.isCancelled } }
            handler.post {
                if (closed || updates[slot] !== task) return@post
                updates.remove(slot)
                result.onSuccess {
                    entries[slot] = it
                    errors.remove(slot)
                    if (manual) report("订阅 ${slot + 1} 已更新，共 ${it.channels.size} 个频道")
                }.onFailure {
                    val warning = if (it is ShrunkPlaylist) "数量骤减" else "更新失败"
                    errors[slot] = warning
                    if (manual) report("订阅 ${slot + 1} $warning，已保留原清单")
                }
                changed(mode != Mode.FIXED && result.isSuccess && entries[slot]?.channels != previous.channels)
            }
            Unit
        }
        updates[slot] = task
        changed(false)
        refreshIo.execute(task)
    }

    fun edit(slot: Int, action: SubscriptionStore.() -> Subscription) {
        if (!loaded || slot !in stores.indices || editing != null) {
            report("正在读取订阅，请稍候")
            return
        }
        cancel(slot)
        editing = slot
        val startingMode = mode
        changed(false)
        personalIo.execute {
            val result = runCatching { stores[slot].action() }
            if (result.isSuccess) prefs.edit { remove("disabledFeed/$slot") }
            handler.post {
                if (closed) return@post
                editing = null
                result.onSuccess {
                    errors.remove(slot)
                    val deleted = it.channels.isEmpty()
                    if (deleted) entries.remove(slot) else entries[slot] = it
                    when {
                        mode == Mode.PERSONAL && !hasPersonal -> choose(Mode.FIXED)
                        !deleted && startingMode == Mode.FIXED && mode == Mode.FIXED -> choose(Mode.PERSONAL)
                        else -> changed(mode != Mode.FIXED)
                    }
                    report(if (deleted) "已删除订阅 ${slot + 1}" else "订阅 ${slot + 1} 已保存，共 ${it.channels.size} 个频道")
                }.onFailure {
                    report("订阅读取失败，已保留原清单")
                    changed(false)
                }
            }
        }
    }

    companion object {
        const val LIMIT = 6
        private val personalIo = Executors.newSingleThreadExecutor()
        private val onlineIo = Executors.newSingleThreadExecutor()
        private val refreshIo = Executors.newFixedThreadPool(2)
    }
}
