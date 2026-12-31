package dev.ktv.ui

import android.content.SharedPreferences
import dev.ktv.data.Channel
import dev.ktv.data.Lineup
import dev.ktv.data.Profile
import dev.ktv.data.Sources
import dev.ktv.player.RouteHistory

internal class LineupPanel(
    private val menu: SidePanel, private val back: () -> Unit,
    private val prefs: SharedPreferences, private val sources: Sources, private val history: RouteHistory,
    private val raw: () -> List<Channel>, private val current: () -> Channel?, private val save: (Profile) -> Unit
) {
    private val layout get() = Lineup.load(prefs)

    fun providers(index: Int = 0) {
        val labels = sources.providers.indices.map(sources::providerState) +
            "自动更新  ·  每 ${sources.hours} 小时"
        menu.show("在线目录  ·  确定切换启停\n仅合并模式更新目录，订阅按相同间隔更新",
            labels, index, back = back) { i ->
            if (i in sources.providers.indices) {
                sources.setProvider(i, !sources.providerEnabled(i))
                providers(i)
            } else {
                menu.show("前台定时更新  ·  再次打开时补更", Sources.HOURS.map { "每 $it 小时" },
                    Sources.HOURS.indexOf(sources.hours), back = { providers(i) }) {
                    sources.setInterval(Sources.HOURS[it])
                    providers(i)
                }
            }
        }
    }

    fun show(index: Int = 0) {
        val channel = current() ?: return back()
        val labels = listOf("置顶频道", "上移一位", "下移一位", "隐藏频道", "加入或移出自定义分类",
            "恢复隐藏频道  ·  ${layout.hidden.size}", "管理疑似失效频道", "恢复默认排序")
        menu.show("频道管理  ·  ${channel.name}", labels, index, back = back) { i ->
            val entry = layout
            val ids = entry.arrange(raw()).map { it.id }.toMutableList()
            val from = ids.indexOf(channel.id)
            if (from < 0) return@show back()
            when (i) {
                0, 1, 2 -> {
                    val to = when (i) { 0 -> 0; 1 -> from - 1; else -> from + 1 }
                    if (to in ids.indices) {
                        ids.add(to, ids.removeAt(from))
                        val known = ids.toHashSet()
                        if (update(entry.copy(order = ids + entry.order.filterNot { it in known })))
                            menu.updateTitle("${channel.name}  ·  全部频道第 ${to + 1} 位")
                    } else menu.updateTitle("${channel.name}  ·  已在列表边缘")
                }
                3 -> if (ids.size > 1) {
                    if (update(entry.copy(hidden = entry.hidden + channel.id))) menu.close()
                } else menu.updateTitle("请至少保留一个可见频道")
                4 -> membership(channel)
                5 -> hidden()
                6 -> failed()
                else -> if (update(entry.copy(order = emptyList()))) menu.close()
            }
        }
    }

    private fun update(next: Lineup): Boolean {
        val profile = Profile.current(prefs).copy(lineup = next)
        if (runCatching { Lineup.parse(next.toJson()) }.isFailure ||
            profile.json().toString().toByteArray().size > 2 * 1024 * 1024) {
            menu.updateTitle("已达到频道或分组上限，请先整理清单")
            return false
        }
        save(profile)
        return true
    }

    private fun membership(channel: Channel) {
        val groups = layout.groups
        val names = groups.keys.toList()
        val labels = names.map { if (channel.id in groups.getValue(it)) "✓  $it" else it }
        menu.show("${channel.name}  ·  确定加入或移出\n用手机扫码可新建和编辑分类", labels + "返回",
            back = { show(4) }) { i ->
            val name = names.getOrNull(i) ?: return@show show(4)
            val old = groups.getValue(name)
            val next = if (channel.id in old) old - channel.id else old + channel.id
            if (update(layout.copy(groups = groups + (name to next)))) membership(channel)
        }
    }

    private fun hidden() {
        val entry = layout
        val names = raw().associate { it.id to it.name }
        val rows = entry.hidden.toList()
        menu.show("隐藏频道  ·  确定恢复", rows.map { names[it] ?: it.removePrefix("stream/") } +
            if (rows.isEmpty()) "返回" else "恢复全部", back = { show(5) }) { i ->
            if (rows.isEmpty()) show(5)
            else if (update(entry.copy(hidden = (rows.getOrNull(i)?.let { entry.hidden - it } ?: emptySet())))) hidden()
        }
    }

    private fun failed() {
        val rows = raw().filter(history::suspect)
        menu.show("疑似失效 ${rows.size} 台  ·  不自动删除\n全部线路连续失败或已隔离才会列出",
            rows.map { it.name } + "返回", back = { show(6) }) { i ->
            val row = rows.getOrNull(i) ?: return@show show(6)
            val entry = layout
            val hidden = row.id in entry.hidden
            menu.show("${row.name}  ·  保留解码异常隔离", listOf(if (hidden) "恢复显示" else "隐藏",
                "清除网络失败记录", "返回"), back = ::failed) { action ->
                when (action) {
                    0 -> {
                        val next = if (hidden) entry.hidden - row.id else entry.hidden + row.id
                        if (raw().all { it.id in next }) menu.updateTitle("请至少保留一个可见频道")
                        else if (update(entry.copy(hidden = next))) failed()
                    }
                    1 -> { history.clearNetworkFailures(row); failed() }
                    else -> failed()
                }
            }
        }
    }
}
