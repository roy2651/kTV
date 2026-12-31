package dev.ktv.data

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.core.content.edit
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask

/** User edits are ordered across Activity recreation. Automatic refreshes have separate, bounded I/O. */
class Sources(context: Context, private val changed: (Boolean) -> Unit, private val report: (String) -> Unit,
              private val clock: () -> Long = System::currentTimeMillis) {
    enum class Mode(val label: String) { ALL("合并播放源"), FIXED("仅固定清单"), PERSONAL("仅我的订阅") }

    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("viewing", Context.MODE_PRIVATE)
    private val stores = List(LIMIT) { SubscriptionStore(app, slot = it) }
    private val web = List(2) { SubscriptionStore(app, online = true, slot = it) }
    private val handler = Handler(Looper.getMainLooper())
    private val timer = Runnable { refresh() }
    private val retryAfter = mutableMapOf<Int, Long>()
    private fun retryKey(provider: Int) = -1 - provider
    private var active = false
    private var closed = false
    var loaded = false
        private set
    private var fixed = emptyList<Channel>()
    private var telecom = emptyList<Channel>()
    var logoNames: Set<String> = emptySet()
        private set
    val homeNetwork get() = if (mode == Mode.PERSONAL) emptyList() else telecom
    private val community = Array(2) { Subscription() }
    private val fetching = mutableMapOf<Int, FutureTask<Unit>>()
    private val failures = mutableSetOf<Int>()
    val providers = listOf("vbskycn", "iptv-org")
    val hours get() = prefs.getInt("updateHours", 6).takeIf { it in HOURS } ?: 6
    private val interval get() = hours * 3_600_000L
    val busy get() = editing != null
    fun providerEnabled(i: Int) = prefs.getBoolean("provider$i", true)
    fun providerState(i: Int): String {
        val item = community[i]
        val state = when {
            !providerEnabled(i) -> "停用"
            mode != Mode.ALL -> "暂停"
            i in fetching -> "更新中"
            i in failures -> if (item.channels.isEmpty()) "暂不可用" else "沿用缓存"
            item.channels.isEmpty() -> "暂无数据"
            else -> "启用"
        }
        val time = if (item.updatedAt > 0L) java.text.SimpleDateFormat("MM/dd HH:mm", java.util.Locale.CHINA)
            .format(java.util.Date(item.updatedAt)) else ""
        return "${providers[i]}  ·  $state  ·  ${item.channels.size} 台  $time".trimEnd()
    }

    fun setProvider(i: Int, value: Boolean) {
        require(i in web.indices)
        prefs.edit { putBoolean("provider$i", value) }
        if (!value) fetching.remove(i)?.cancel(true)
        changed(mode == Mode.ALL)
        if (value && active && mode == Mode.ALL) loadPublic(i)
        schedule()
    }

    fun setInterval(value: Int) {
        require(value in HOURS)
        prefs.edit { putInt("updateHours", value) }
        if (active) refresh()
    }
    private val entries = sortedMapOf<Int, Subscription>()
    private val updates = mutableMapOf<Int, FutureTask<Unit>>()
    private val errors = mutableMapOf<Int, String>()
    private var editing: Int? = null
    val subscriptions: Map<Int, Subscription> get() = entries
    val freeSlot get() = stores.indices.firstOrNull { it !in entries && it != editing }
    fun enabled(slot: Int) = !prefs.getBoolean("disabledFeed/$slot", false)
    private val selected get() = entries.filterKeys(::enabled).values
    val hasPersonal get() = entries.keys.any(::enabled)
    val canUpdate get() = mode == Mode.ALL && web.indices.any(::providerEnabled) ||
        mode != Mode.FIXED && selected.any { it.url.isNotEmpty() }
    fun state(slot: Int) = when {
        editing == slot || slot in updates -> "更新中"
        !enabled(slot) -> "停用"
        else -> errors[slot] ?: "启用"
    }

    var mode = Mode.entries.find { it.name == prefs.getString("mode", "") } ?: Mode.ALL
        private set
    private val publicChannels get() = web.indices.filter(::providerEnabled).flatMap { community[it].channels }
    val channels get() = when (mode) {
        Mode.ALL -> Catalog.home(selected.flatMap { it.channels }, fixed, publicChannels, telecom)
        Mode.FIXED -> Catalog.home(emptyList(), fixed, telecom)
        Mode.PERSONAL -> Catalog.merge(selected.flatMap { it.channels })
    }
    val status get() = when {
        !loaded -> "正在读取频道…"
        editing != null || updates.isNotEmpty() -> "正在更新订阅…"
        mode != Mode.FIXED && errors.keys.any(::enabled) -> "部分订阅沿用缓存"
        mode != Mode.ALL -> mode.label
        fetching.isNotEmpty() -> "更新中"
        web.indices.none(::providerEnabled) -> "在线目录已停用"
        failures.any(::providerEnabled) -> "部分目录未更新"
        else -> "在线清单已缓存"
    }

    fun open() {
        personalIo.execute {
            val bundled = app.assets.open("stations.txt").bufferedReader().use { Playlist.parse(it.readText()) }
            val local = app.assets.open("jiangsu.txt").bufferedReader().use {
                Playlist.parse(it.readText(), multicast = true)
            }
            val cached = stores.map { store -> runCatching { store.read() }.getOrDefault(Subscription()) }
            val last = web.map { store -> runCatching { store.read() }.getOrDefault(Subscription()) }
            handler.post {
                if (closed) return@post
                fixed = bundled
                telecom = local
                logoNames = (bundled + local).mapTo(mutableSetOf()) { it.id.removePrefix("stream/") }
                cached.forEachIndexed { slot, sub -> if (sub.channels.isNotEmpty()) entries[slot] = sub }
                last.forEachIndexed { i, item -> community[i] = item }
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
        cancelPublic()
    }

    private fun cancelPublic() {
        fetching.values.forEach { it.cancel(true) }
        fetching.clear()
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
        if (next != Mode.ALL) cancelPublic()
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
        schedule()
        if (enabled && active && entries[slot]?.needsRefresh(clock(), interval) == true) update(slot)
    }

    fun settingsChanged() {
        for (i in web.indices) if (!providerEnabled(i)) fetching.remove(i)?.cancel(true)
        changed(true)
        if (active) refresh()
    }

    // Wake at the earliest deadline, including a deadline carried over from a previous session.
    private fun schedule() {
        handler.removeCallbacks(timer)
        if (!active || !loaded || mode == Mode.FIXED) return
        val now = clock()
        var delay = interval
        fun consider(key: Int, sub: Subscription) {
            val due = if (sub.updatedAt > now) now else sub.updatedAt + interval
            val retry = retryAfter[key]?.takeIf { it - now in 1..RETRY } ?: 0L
            delay = minOf(delay, (maxOf(retry, due) - now).coerceAtLeast(1000L))
        }
        for ((slot, sub) in entries) {
            if (enabled(slot) && sub.url.isNotEmpty() && slot !in updates && editing != slot) consider(slot, sub)
        }
        if (mode == Mode.ALL) for (i in web.indices) {
            if (providerEnabled(i) && i !in fetching) consider(retryKey(i), community[i])
        }
        handler.postDelayed(timer, delay)
    }

    fun refresh(manual: Boolean = false) {
        if (!active || !loaded) return
        val now = clock()
        fun ready(key: Int) = ((retryAfter[key] ?: 0L) - now) !in 1..RETRY
        if (mode != Mode.FIXED) {
            for ((slot, sub) in entries) {
                if (manual || ready(slot) && sub.needsRefresh(now, interval)) update(slot, manual)
            }
        }
        if (mode == Mode.ALL) {
            for (i in web.indices) {
                val old = community[i]
                if (manual || ready(retryKey(i)) && (old.channels.isEmpty() || old.needsRefresh(now, interval)))
                    loadPublic(i)
            }
        }
        schedule()
    }

    private fun loadPublic(i: Int) {
        if (!providerEnabled(i) || i in fetching) return
        val previous = community[i]
        lateinit var task: FutureTask<Unit>
        task = FutureTask {
            val result = runCatching { web[i].refreshCommunity(previous) { !task.isCancelled } }
            handler.post {
                if (closed || fetching[i] !== task) return@post
                fetching.remove(i)
                if (result.isSuccess) retryAfter.remove(retryKey(i))
                else retryAfter[retryKey(i)] = clock() + RETRY
                result.onSuccess {
                    community[i] = it
                    failures.remove(i)
                }.onFailure { failures.add(i) }
                schedule()
                changed(mode == Mode.ALL && result.isSuccess && previous.channels != community[i].channels)
            }
            Unit
        }
        fetching[i] = task
        changed(false)
        refreshIo.execute(task)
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
                if (result.isSuccess) retryAfter.remove(slot)
                else retryAfter[slot] = clock() + RETRY
                result.onSuccess {
                    entries[slot] = it
                    errors.remove(slot)
                    if (manual) report("订阅 ${slot + 1} 已更新，共 ${it.channels.size} 个频道")
                }.onFailure {
                    val warning = if (it is ShrunkPlaylist) "数量骤减" else "更新失败"
                    errors[slot] = warning
                    if (manual) report("订阅 ${slot + 1} $warning，已保留原清单")
                }
                schedule()
                changed(mode != Mode.FIXED && result.isSuccess && entries[slot]?.channels != previous.channels)
            }
            Unit
        }
        updates[slot] = task
        changed(false)
        refreshIo.execute(task)
    }

    fun edit(slot: Int, completed: (Boolean) -> Unit = {}, action: SubscriptionStore.() -> Subscription) {
        if (!loaded || slot !in stores.indices || editing != null) {
            completed(false)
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
                completed(result.isSuccess)
                result.onSuccess {
                    errors.remove(slot)
                    retryAfter.remove(slot)
                    val deleted = it.channels.isEmpty()
                    if (deleted) entries.remove(slot) else entries[slot] = it
                    when {
                        mode == Mode.PERSONAL && !hasPersonal -> choose(Mode.FIXED)
                        !deleted && startingMode == Mode.FIXED && mode == Mode.FIXED -> choose(Mode.PERSONAL)
                        else -> changed(mode != Mode.FIXED)
                    }
                    schedule()
                    report(if (deleted) "已删除订阅 ${slot + 1}" else "订阅 ${slot + 1} 已保存，共 ${it.channels.size} 个频道")
                }.onFailure {
                    schedule()
                    report("订阅读取失败，已保留原清单")
                    changed(false)
                }
            }
        }
    }

    companion object {
        private const val RETRY = 15 * 60_000L
        const val LIMIT = 6
        private val personalIo = Executors.newSingleThreadExecutor()
        val HOURS = listOf(1, 3, 6, 12, 24)
        private val refreshIo = Executors.newFixedThreadPool(2)
    }
}
