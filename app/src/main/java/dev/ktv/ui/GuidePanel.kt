package dev.ktv.ui

import android.content.SharedPreferences
import android.graphics.Color
import androidx.core.content.edit
import androidx.core.view.isVisible
import dev.ktv.data.Channel
import dev.ktv.data.Guide
import dev.ktv.data.GuideStore
import dev.ktv.data.Playlist
import dev.ktv.data.Programme
import dev.ktv.data.Sources
import dev.ktv.databinding.HomeBinding

internal class GuidePanel(
    private val ui: HomeBinding, private val menu: SidePanel, private val store: GuideStore,
    private val prefs: SharedPreferences, private val mode: () -> Sources.Mode,
    private val back: () -> Unit, private val clearHistory: () -> Unit,
    private val refreshLogos: () -> Unit
) {
    private var settingsOpen = false
    private var returnFromSettings = back
    private var awaiting: Channel? = null
    val logosEnabled get() = prefs.getBoolean("stationLogos", true)

    fun render(entry: Channel) {
        val time = System.currentTimeMillis()
        val current = store.guide.current(entry, time)
        val next = store.guide.next(entry, time)
        ui.guide.now.text = when {
            current != null -> "正在播出   ${Guide.clock(current.start)}   ${current.title}"
            store.guide.rows.isEmpty() -> store.status
            else -> "暂无当前节目信息"
        }
        ui.guide.upcoming.text = next?.let {
            "接下来   ${Guide.clock(it.start)}   ${it.title}"
        }.orEmpty()
        ui.guide.upcoming.isVisible = next != null
        ui.guide.progress.isVisible = current != null
        ui.guide.progress.progress = current?.progress(time) ?: 0
        if (settingsOpen) menu.updateTitle(settingsTitle())
        val pending = awaiting
        if (pending != null) {
            if (store.guide.schedule(pending).any { inWindow(it, time) }) schedule(pending)
            else menu.updateTitle(unavailable(pending))
        }
    }

    fun focus(focused: Boolean) {
        val text = if (focused) Color.rgb(10, 21, 19) else Color.rgb(242, 246, 251)
        listOf(ui.guide.now, ui.guide.upcoming, ui.guide.schedule).forEach { it.setTextColor(text) }
        ui.guide.progress.progressTintList = android.content.res.ColorStateList.valueOf(
            if (focused) Color.rgb(24, 99, 41) else Color.rgb(193, 252, 98))
    }

    private fun unavailable(channel: Channel) = "${channel.name}  ·  暂无节目单\n${store.status}"

    private fun inWindow(show: Programme, time: Long) =
        show.stop > time - 2 * 3_600_000L && show.start < time + 24 * 3_600_000L

    fun schedule(entry: Channel) {
        val time = System.currentTimeMillis()
        val shows = store.guide.schedule(entry).asSequence()
            .filter { inWindow(it, time) }
            .take(512).toList()
        if (shows.isEmpty()) {
            menu.show(unavailable(entry), listOf("节目单设置", "返回频道"), onLeave = { awaiting = null }) {
                if (it == 0) {
                    returnFromSettings = { schedule(entry) }
                    settings()
                } else menu.close()
            }
            awaiting = entry
            return
        }
        val current = store.guide.current(entry, time)
        val selected = shows.indexOfFirst { it.stop > time }.let { if (it < 0) shows.lastIndex else it }
        val rows = shows.map {
            val mark = if (it == current) "▶" else "  "
            "$mark  ${Guide.clock(it.start, true)}    ${it.title}"
        }
        showList(entry, shows, rows, selected)
    }

    private fun showList(entry: Channel, shows: List<Programme>, rows: List<String>, selected: Int) {
        menu.show("${entry.name}  ·  北京时间\n确定查看详情", rows, selected) { index ->
            val show = shows[index]
            val range = "${Guide.clock(show.start, true)} — ${Guide.clock(show.stop)}"
            val resume = { showList(entry, shows, rows, index) }
            menu.show("${entry.name}  ·  $range\n${show.title}", listOf("返回节目单"), back = resume) { resume() }
        }
    }

    private fun settingsTitle() = "节目单与记录  ·  ${if (store.custom.isEmpty()) "默认" else "自定义"}\n${store.status}"

    fun openSettings() {
        returnFromSettings = back
        settings()
    }

    private fun settings() {
        val choices = mutableListOf<Pair<String, () -> Unit>>()
        if (store.url.isNotEmpty()) choices.add("更新节目单" to {
            store.sync(mode(), force = true)
        })
        choices.add("输入 XMLTV 节目单网址" to ::editAddress)
        if (store.custom.isNotEmpty()) choices.add("恢复默认节目单" to { store.configure("", true); settings() })
        choices.add((if (store.enabled) "关闭节目单" else "启用节目单") to {
            store.configure(store.custom, !store.enabled)
            settings()
        })
        choices.add("合并模式在线台标  ·  ${if (logosEnabled) "开" else "关"}" to {
            val enabled = !logosEnabled
            prefs.edit { putBoolean("stationLogos", enabled) }
            refreshLogos()
            settings()
        })
        choices.add("清空最近观看" to {
            menu.show("清空最近观看？收藏和上次播放频道会保留。", listOf("取消", "清空"),
                back = ::settings) {
                if (it == 1) {
                    clearHistory()
                    menu.close()
                } else settings()
            }
        })
        menu.show(settingsTitle(), choices.map { it.first }, back = returnFromSettings, onLeave = { settingsOpen = false }) {
            choices[it].second()
        }
        settingsOpen = true
    }

    private fun editAddress() {
        menu.show("输入可信的 XMLTV 网址，支持 XML 和 GZIP。", listOf("保存并更新", "取消"),
            back = ::settings, address = store.custom) {
            if (it == 1) return@show settings()
            val address = ui.panel.address.text.toString().trim()
            if (!Playlist.isHttpUrl(address) || address.length > 2048) {
                menu.updateTitle("请检查 HTTP 或 HTTPS 网址")
                ui.panel.address.requestFocus()
            } else {
                store.configure(address, true)
                settings()
            }
        }
    }
}
