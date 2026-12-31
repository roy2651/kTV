package dev.ktv.ui

import android.content.Context
import androidx.core.content.edit
import dev.ktv.data.Channel
import dev.ktv.player.HomeProbe
import dev.ktv.player.LivePlayer
import dev.ktv.player.RouteHistory
import dev.ktv.player.RouteMode

/** Playback settings and the receive-only diagnostic use the same in-window panel as subscriptions. */
internal class PlaybackPanel(
    context: Context,
    private val menu: SidePanel,
    private val history: RouteHistory,
    private val player: () -> LivePlayer?,
    private val back: () -> Unit
) {
    private val prefs = context.getSharedPreferences("viewing", Context.MODE_PRIVATE)
    private val probe = HomeProbe(context)
    var testing = false
        private set

    private var showingSettings = false

    private fun title(): String {
        val info = player()?.formatInfo.orEmpty().ifBlank { "出画后可查看视频参数" }
        return "播放设置\n$info"
    }

    fun updateFormat() {
        if (showingSettings) menu.updateTitle(title())
    }

    fun settings(selected: Int = 0) {
        val quality = if (history.highBitrate) "高码率优先" else "自动适应"
        val start = if (prefs.getBoolean("browseFirst", false)) "先浏览" else "自动播放"
        menu.show(title(), listOf("画质  ·  $quality", "选线  ·  ${history.mode.label}",
            "启动  ·  $start"), selected, back, onLeave = { showingSettings = false }) { i ->
            when (i) {
                0 -> choose("画质  ·  按设备解码能力选轨\n高码率更耗带宽，卡顿时可改回自动。",
                    listOf("自动适应", "高码率优先"), if (history.highBitrate) 1 else 0, i) {
                    history.highBitrate = it == 1
                    player()?.applyQuality()
                }
                1 -> choose("选线  ·  下次选台时生效\n参考近期出画速度、连续播放和缓冲记录。",
                    RouteMode.entries.map { it.label }, history.mode.ordinal, i) {
                    history.mode = RouteMode.entries[it]
                }
                2 -> choose("启动  ·  下次进入时生效\n先浏览时，选中频道按确定才开始播放。",
                    listOf("自动播放", "先浏览"), if (prefs.getBoolean("browseFirst", false)) 1 else 0, i) {
                    prefs.edit { putBoolean("browseFirst", it == 1) }
                }
            }
        }
        showingSettings = true
    }

    private fun choose(title: String, labels: List<String>, current: Int, from: Int, save: (Int) -> Unit) {
        menu.show(title, labels.mapIndexed { i, label -> if (i == current) "✓  $label" else label },
            current, back = { settings(from) }) {
            save(it)
            settings(from)
        }
    }

    fun diagnose(channels: List<Channel>, stopPlayback: () -> Unit) {
        menu.show("家庭 IPTV 检测\n将停止播放，依次检查 3 个江苏电信组播地址。检测结束后按确定选台播放。",
            listOf("开始检测", "取消"), back = back) {
            if (it != 0) return@show back()
            stopPlayback()
            testing = true
            menu.show("正在检测…", listOf("停止检测"), back = back, onLeave = {
                probe.cancel()
                testing = false
            }) { back() }
            probe.start(channels) { message, received ->
                if (received == null) menu.updateTitle(message)
                else {
                    val options = mutableListOf("返回播放源")
                    if (received && history.mode != RouteMode.IPTV) options.add("改为家庭 IPTV 优先")
                    menu.show(message, options, back = back) { choice ->
                        if (choice == 1) history.mode = RouteMode.IPTV
                        back()
                    }
                }
            }
        }
    }
}
