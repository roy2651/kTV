package dev.ktv.ui

import android.net.Uri
import androidx.core.net.toUri
import dev.ktv.R
import dev.ktv.data.Playlist
import dev.ktv.data.Sources
import dev.ktv.databinding.HomeBinding
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Only the explicit editor displays a URL. The list omits paths and access parameters. */
internal class SubscriptionPanel(
    private val ui: HomeBinding, private val menu: SidePanel, private val sources: Sources,
    private val back: () -> Unit, private val pickFile: () -> Unit
) {
    private fun label(slot: Int): String {
        val item = sources.subscriptions.getValue(slot)
        val origin = if (item.url.isEmpty()) "本地文件" else item.url.toUri().host.orEmpty()
        return "${slot + 1}  ${sources.state(slot)}  ·  ${item.channels.size} 台  ·  $origin"
    }

    fun show(selected: Int? = null) {
        val slots = sources.subscriptions.keys.toList()
        val labels = slots.map(::label) + listOf("添加订阅网址", "导入本地文件")
        menu.show("我的订阅  ·  ${slots.size} / ${Sources.LIMIT}\n同名频道合并，按编号顺序排列",
            labels, slots.indexOf(selected).coerceAtLeast(0), back = back) { index ->
            when (index) {
                slots.size -> address()
                slots.size + 1 -> { menu.close(); pickFile() }
                else -> detail(slots[index])
            }
        }
    }

    private fun detail(slot: Int) {
        val sub = sources.subscriptions[slot] ?: return show()
        val enabled = sources.enabled(slot)
        val date = SimpleDateFormat("MM/dd HH:mm", Locale.CHINA).format(Date(sub.updatedAt))
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        if (sub.url.isNotEmpty() && enabled) actions.add("更新这一份" to {
            menu.close()
            sources.update(slot, manual = true)
        })
        actions.add((if (enabled) "停用这一份" else "启用这一份") to {
            menu.close()
            sources.setEnabled(slot, !enabled)
        })
        actions.add("用网址替换" to { address(slot) })
        actions.add("删除这一份" to {
            val resume = { detail(slot) }
            menu.show("删除订阅 ${slot + 1}？收藏与其他清单会保留。", listOf("取消", "删除"),
                back = resume) {
                if (it == 0) resume() else {
                    menu.close()
                    sources.edit(slot) { clear() }
                }
            }
        })
        menu.show("订阅 ${slot + 1}  ·  ${sources.state(slot)}  ·  ${sub.channels.size} 个频道\n上次保存  $date",
            actions.map { it.first }, back = { show(slot) }) { actions[it].second() }
    }

    fun address(replace: Int? = null) {
        val slot = replace ?: sources.freeSlot ?: return full()
        val title = if (replace == null) "添加订阅  ·  保留已有清单" else "替换订阅 ${slot + 1} 并启用"
        val resume = { if (replace == null) show() else detail(slot) }
        menu.show("$title\n请输入可信的 M3U、TXT 或 HLS 网址", listOf("保存", "取消"),
            back = resume, address = sources.subscriptions[slot]?.url.orEmpty()) { i ->
            if (i == 1) return@show resume()
            val address = ui.panel.address.text.toString().trim()
            if (address.length > 4096 || !Playlist.isHttpUrl(address)) {
                ui.panel.heading.setText(R.string.address_error)
                ui.panel.address.requestFocus()
            } else if (sources.subscriptions.any { it.key != slot && it.value.url == address }) {
                menu.updateTitle("该网址已在订阅中，请在「我的订阅」中管理")
                ui.panel.address.requestFocus()
            } else if (replace != null) {
                menu.show("确认替换订阅 ${slot + 1}？\n读取失败会保留原清单。", listOf("取消", "替换并启用"),
                    back = resume) {
                    if (it == 0) resume() else save(slot, address)
                }
            } else save(slot, address)
        }
    }

    private fun save(slot: Int, address: String) {
        menu.close()
        sources.edit(slot) { fetch(address) }
    }

    private fun full() {
        menu.show("已满 ${Sources.LIMIT} 份，请先选择一份替换或删除。", listOf("我的订阅"),
            back = back) { show() }
    }

    fun importFile(uri: Uri) {
        val slot = sources.freeSlot
        val slots = sources.subscriptions.keys.toList()
        fun saveFile(target: Int) {
            menu.close()
            sources.edit(target) { importFile(uri) }
        }
        if (slots.isEmpty() && slot != null) return saveFile(slot)
        val labels = mutableListOf("取消")
        if (slot != null) labels.add("新增一份  ·  保留已有清单")
        val offset = labels.size
        labels.addAll(slots.map { "替换  ${label(it)}" })
        menu.show("导入本地文件  ·  请选择保存位置", labels) { i ->
            when {
                i == 0 -> menu.close()
                slot != null && i == 1 -> saveFile(slot)
                else -> {
                    val target = slots[i - offset]
                    val resume = { importFile(uri) }
                    menu.show("替换订阅 ${target + 1}？原网址将不再更新。", listOf("取消", "替换并启用"),
                        back = resume) { if (it == 0) resume() else saveFile(target) }
                }
            }
        }
    }
}
