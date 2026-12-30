package dev.ktv

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.widget.AdapterView
import android.widget.EditText
import android.widget.Toast
import dev.ktv.data.*
import dev.ktv.databinding.ChannelBinding
import dev.ktv.databinding.HomeBinding
import dev.ktv.player.PlayerActivity
import dev.ktv.ui.ChannelAdapter
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private lateinit var ui: HomeBinding
    private val list = ChannelAdapter()
    private val prefs by lazy { getSharedPreferences("viewing", MODE_PRIVATE) }
    private val store by lazy { SubscriptionStore(applicationContext) }
    private val worker = Executors.newSingleThreadExecutor()
    private var subscription = Subscription()
    private var busy = false
    private var tab = Tab.STREAMS
    private var group: String? = null
    private val current get() = list.items.getOrNull(list.highlighted)

    private enum class Tab { STREAMS, GROUP, STARS }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        ui = HomeBinding.inflate(layoutInflater)
        setContentView(ui.root)
        list.stars = prefs.getStringSet("stars", emptySet()).orEmpty()
        ui.channels.adapter = list
        ui.channels.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                select(position)
            }
        }
        ui.channels.setOnItemClickListener { _, _, index, _ -> select(index); openCurrent() }
        ui.channels.setOnItemLongClickListener { _, _, index, _ ->
            select(index)
            toggleFavorite()
            true
        }
        ui.channels.setOnFocusChangeListener { _, focused ->
            list.focused = focused
            paintRows()
        }
        ui.groups.setOnClickListener { chooseGroup() }
        ui.addUrl.setOnClickListener { urlDialog() }
        ui.localFile.setOnClickListener { pickFile() }
        ui.mine.setOnClickListener { showTab(Tab.STREAMS) }
        ui.stars.setOnClickListener { showTab(Tab.STARS) }
        ui.manage.setOnClickListener { manage() }
        ui.play.setOnClickListener { if (current == null) playSample() else openCurrent() }
        ui.star.setOnClickListener { toggleFavorite() }
        showEmpty()
        load({ read() }, silent = true) {
            group = state?.getString("group")
            val restore = state?.getString("tab")?.let(Tab::valueOf) ?: Tab.STREAMS
            showTab(restore, state?.getString("current") ?: prefs.getString("lastChannel", null))
            if (it.needsRefresh(System.currentTimeMillis())) refresh()
        }
    }

    private fun showEmpty() {
        tab = Tab.STREAMS
        list.items = emptyList()
        list.notifyDataSetChanged()
        ui.channels.visibility = View.GONE
        ui.setup.visibility = View.VISIBLE
        listOf(ui.mine, ui.groups, ui.stars, ui.manage, ui.star).forEach { it.visibility = View.GONE }
        ui.help.setText(R.string.setup_help)
        ui.kind.setText(R.string.offline)
        ui.title.setText(R.string.sample_title)
        ui.title.textSize = 42f
        ui.poster.variant = 0
        ui.details.setText(R.string.sample_details)
        ui.play.setText(R.string.play_sample)
        ui.play.nextFocusLeftId = ui.addUrl.id
        ui.counter.setText(R.string.no_subscription)
        ui.addUrl.requestFocus()
    }

    private fun chooseGroup() {
        val names = subscription.channels.map { it.group }.distinct()
        AlertDialog.Builder(this).setTitle("频道分组")
            .setItems(names.toTypedArray()) { _, index ->
                group = names[index]
                showTab(Tab.GROUP)
            }.setNegativeButton("取消", null).show()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("group", group)
        outState.putString("tab", tab.name)
        outState.putString("current", current?.id)
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        worker.shutdownNow()
        super.onDestroy()
    }

    // Some TV launchers enter the activity in touch mode. Move the visible selection
    // and the detail panel together, even for the first key after returning from playback.
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && list.count > 0) {
            val focus = ui.root.findFocus()
            val fromList = focus == ui.channels
            val fromActions = focus == ui.play || focus == ui.star
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_DOWN -> when {
                    fromList -> { moveTo(list.highlighted + 1); return true }
                    !fromActions -> { moveTo(list.highlighted); return true }
                }
                KeyEvent.KEYCODE_DPAD_UP -> when {
                    fromList && list.highlighted > 0 -> { moveTo(list.highlighted - 1); return true }
                    fromList -> return findViewById<View>(ui.channels.nextFocusUpId).requestFocus()
                    fromActions -> return ui.manage.requestFocus()
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> when (focus) {
                    ui.channels -> return ui.play.requestFocus()
                    ui.play -> return ui.star.requestFocus()
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> when (focus) {
                    ui.star -> return ui.play.requestFocus()
                    ui.play -> { moveTo(list.highlighted); return true }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun moveTo(index: Int) {
        if (index !in list.items.indices) return
        val rows = ui.channels
        val height = (rows.getChildAt(0)?.height ?: 0) + rows.dividerHeight
        val top = (index - rows.firstVisiblePosition) * height
        rows.requestFocus()
        rows.setSelectionFromTop(index, top.coerceIn(0, (rows.height - height).coerceAtLeast(0)))
        select(index)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_MENU) {
            if (event.repeatCount == 0) manage()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun showTab(next: Tab, selected: String? = null) {
        if (subscription.channels.isEmpty()) return showEmpty()
        val channels = when (next) {
            Tab.GROUP -> subscription.channels.filter { it.group == group }
            Tab.STREAMS -> subscription.channels
            Tab.STARS -> subscription.channels.filter { it.id in list.stars }
        }
        if (channels.isEmpty()) {
            if (tab == next || list.count == 0) showTab(Tab.STREAMS)
            if (next == Tab.STARS) notifyUser("长按频道的确定键即可收藏")
            return
        }
        ui.setup.visibility = View.GONE
        listOf(ui.channels, ui.mine, ui.groups, ui.stars, ui.manage, ui.star)
            .forEach { it.visibility = View.VISIBLE }
        ui.play.nextFocusLeftId = ui.channels.id
        ui.help.setText(R.string.help)
        tab = next
        ui.groups.isActivated = next == Tab.GROUP
        ui.mine.isActivated = next == Tab.STREAMS
        ui.stars.isActivated = next == Tab.STARS
        val top = when (next) {
            Tab.GROUP -> ui.groups
            Tab.STREAMS -> ui.mine
            Tab.STARS -> ui.stars
        }
        ui.channels.nextFocusUpId = top.id
        list.items = channels
        val saved = channels.indexOfFirst { it.id == selected }
        val index = if (saved >= 0) saved else channels.indexOfFirst {
            it.name.replace("-", "").replace(" ", "").equals("CCTV5", ignoreCase = true)
        }.coerceAtLeast(0)
        list.highlighted = index
        list.notifyDataSetChanged()
        ui.channels.requestFocus()
        ui.channels.setSelection(index)
        select(index)
    }

    private fun select(index: Int) {
        if (index !in list.items.indices) return
        list.highlighted = index
        paintRows()
        render()
    }

    private fun paintRows() {
        with(ui.channels) {
            for (i in 0 until childCount) {
                list.paint(ChannelBinding.bind(getChildAt(i)), firstVisiblePosition + i)
            }
        }
    }

    private fun render() {
        val entry = current ?: run {
            ui.counter.setText(if (busy) R.string.updating else R.string.no_subscription)
            return
        }
        val starred = entry.id in list.stars
        ui.star.text = if (starred) "★  已收藏" else "☆  收藏"
        ui.star.isActivated = starred
        ui.title.text = entry.name
        ui.title.textSize = if (entry.name.length > 10) 32f else 52f
        ui.poster.variant = list.highlighted
        ui.play.isActivated = true
        ui.kind.setText(R.string.native_playback)
        ui.details.text = getString(R.string.channel_details, entry.group, entry.routes.size)
        ui.play.setText(R.string.play)
        val status = if (busy) getString(R.string.updating) else ""
        ui.counter.text = getString(R.string.position, list.highlighted + 1, list.count, status)
    }

    private fun toggleFavorite() {
        val id = current?.id ?: return
        list.stars = if (id in list.stars) list.stars - id else list.stars + id
        prefs.edit().putStringSet("stars", list.stars).apply()
        if (tab == Tab.STARS) {
            if (list.count == 1) showTab(Tab.STREAMS)
            else showTab(Tab.STARS, list.items.getOrNull(list.highlighted + 1)?.id)
        } else {
            list.notifyDataSetChanged()
            render()
        }
    }

    private fun openCurrent() {
        val entry = current ?: return
        prefs.edit().putString("lastChannel", entry.id).apply()
        startActivity(Intent(this, PlayerActivity::class.java)
            .putExtra(PlayerActivity.EXTRA_ID, entry.id)
            .putExtra(PlayerActivity.EXTRA_GROUP, group.takeIf { tab == Tab.GROUP })
            .putExtra(PlayerActivity.EXTRA_STARS_ONLY, tab == Tab.STARS))
    }

    private fun playSample() {
        startActivity(Intent(this, PlayerActivity::class.java)
            .putExtra(PlayerActivity.EXTRA_SAMPLE, true))
    }

    private fun manage() {
        if (busy) return notifyUser("正在读取订阅，请稍候")
        val options = mutableListOf<Pair<String, () -> Unit>>()
        options.add("输入订阅网址" to { urlDialog() })
        options.add("导入本地 M3U / TXT 文件" to { pickFile() })
        if (subscription.url.isNotBlank()) options.add("立即更新" to { refresh() })
        options.add("播放本地测试片" to { playSample() })
        if (subscription.channels.isNotEmpty()) options.add("删除订阅" to { confirmDelete() })
        AlertDialog.Builder(this).setTitle("订阅管理  ·  ${subscription.channels.size} 个频道")
            .setItems(options.map { it.first }.toTypedArray()) { _, i -> options[i].second() }
            .setNegativeButton("返回", null).show()
    }

    private fun urlDialog() {
        val input = EditText(this).apply {
            hint = "https://…"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true
            setText(subscription.url)
            selectAll()
        }
        val dialog = AlertDialog.Builder(this).setTitle("添加或替换订阅")
            .setMessage("输入可信的 M3U、TXT 或 HLS 地址。导入成功后会替换当前清单。")
            .setView(input).setNegativeButton("取消", null).setPositiveButton("导入", null).show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val address = input.text.toString().trim()
            if (!Playlist.isHttpUrl(address)) input.error = "请输入 HTTP 或 HTTPS 网址"
            else {
                dialog.dismiss()
                load({ fetch(address) }) { showTab(Tab.STREAMS) }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun pickFile() {
        try {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), PICK_LIST)
        } catch (_: ActivityNotFoundException) {
            notifyUser("系统没有文件选择器，请用订阅网址导入")
        }
    }

    @Deprecated("Legacy document picker callback")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == PICK_LIST && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            if (subscription.channels.isEmpty()) importSelection(uri)
            else AlertDialog.Builder(this).setTitle("替换当前订阅？")
                .setMessage("文件解析成功后将移除原来的订阅及自动更新地址。")
                .setPositiveButton("替换") { _, _ -> importSelection(uri) }
                .setNegativeButton("取消", null).show()
        }
    }

    private fun importSelection(uri: Uri) = load({ importFile(uri) }) { showTab(Tab.STREAMS) }

    private fun confirmDelete() {
        AlertDialog.Builder(this).setTitle("删除订阅和本地清单？")
            .setPositiveButton("删除") { _, _ ->
                load({ clear() }) {
                    list.stars = emptySet()
                    prefs.edit().clear().apply()
                    showTab(Tab.STREAMS)
                }
            }.setNegativeButton("取消", null).show()
    }

    private fun refresh() {
        val url = subscription.url
        load({ fetch(url) }) {
            showTab(tab, current?.id)
            notifyUser("已更新 ${it.channels.size} 个频道")
        }
    }

    private fun load(
        operation: SubscriptionStore.() -> Subscription,
        silent: Boolean = false,
        complete: (Subscription) -> Unit,
    ) {
        if (busy) return
        busy = true
        render()
        worker.execute {
            val result = runCatching { store.operation() }
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                busy = false
                result.onSuccess {
                    subscription = it
                    complete(it)
                }.onFailure {
                    if (!silent) notifyUser("订阅读取失败，请检查网络、地址或文件格式。已保留原清单。")
                }
                render()
            }
        }
    }

    private fun notifyUser(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()
    private companion object { const val PICK_LIST = 71 }
}
