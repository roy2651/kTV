package dev.ktv

import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.widget.AdapterView
import android.widget.EditText
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.core.view.doOnNextLayout
import androidx.core.view.isVisible
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import dev.ktv.data.*
import dev.ktv.databinding.ChannelBinding
import dev.ktv.databinding.HomeBinding
import dev.ktv.player.LivePlayer
import dev.ktv.ui.ChannelAdapter

class MainActivity : ComponentActivity() {
    private lateinit var ui: HomeBinding
    private lateinit var sources: Sources
    private val list = ChannelAdapter()
    private val prefs by lazy { getSharedPreferences("viewing", MODE_PRIVATE) }
    private var channels = emptyList<Channel>()
    private var player: LivePlayer? = null
    private var tab = Tab.STREAMS
    private var group: String? = null
    private var fullscreen = false
    private var sample = false
    private var savedId: String? = null
    private var pendingDocument: Uri? = null
    private val current get() = list.items.getOrNull(list.highlighted)
    private val playing get() = if (sample) LivePlayer.sample else current
    private val padding by lazy { with(ui.root) { intArrayOf(paddingLeft, paddingTop, paddingRight, paddingBottom) } }
    private val hideInfo = Runnable { ui.notice.visibility = View.GONE }

    private enum class Tab { STREAMS, GROUP, STARS }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val state = savedInstanceState
        ui = HomeBinding.inflate(layoutInflater)
        setContentView(ui.root)
        savedId = (state?.getString("current") ?: prefs.getString("lastChannel", null))
            ?.let(Catalog::canonicalId)
        pendingDocument = state?.getString("pendingDocument")?.toUri()
        group = state?.getString("group")
        tab = state?.getString("tab")?.let(Tab::valueOf) ?: Tab.STREAMS
        list.stars = prefs.getStringSet("stars", emptySet()).orEmpty().mapTo(mutableSetOf(), Catalog::canonicalId)
        ui.channels.adapter = list
        ui.channels.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (!fullscreen && ui.channels.hasFocus() && position != list.highlighted) select(position)
            }
        }
        ui.channels.setOnItemClickListener { _, _, index, _ -> select(index); expand() }
        ui.channels.setOnItemLongClickListener { _, _, index, _ ->
            select(index)
            toggleFavorite()
            true
        }
        ui.channels.setOnFocusChangeListener { _, focused -> list.focused = focused; paintRows() }
        ui.groups.setOnClickListener { chooseGroup() }
        ui.mine.setOnClickListener { showTab(Tab.STREAMS, current?.id) }
        ui.stars.setOnClickListener { showTab(Tab.STARS, current?.id) }
        ui.manage.setOnClickListener { manage() }
        ui.route.setOnClickListener { chooseRoute() }
        ui.star.setOnClickListener { toggleFavorite() }
        ui.video.setOnClickListener { if (fullscreen) player?.toggle() else expand() }
        ui.video.isFocusable = false
        listOf(ui.channels, ui.stage, ui.mine, ui.groups, ui.stars, ui.manage, ui.route, ui.star)
            .forEach { it.setOnKeyListener { _, _, event -> remoteKey(event) } }
        sources = Sources(this, { rebuild ->
            if (rebuild) {
                channels = sources.channels
                showTab(tab, current?.id ?: savedId, preserveFocus = list.count > 0)
            }
            render()
            handleDocument()
        }, ::notifyUser)
        sources.open()
        if (state?.getBoolean("full") == true) setFullscreen(true)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!fullscreen) return finish()
                sample = false
                setFullscreen(false)
                moveTo(list.highlighted)
            }
        })
    }

    override fun onStart() {
        super.onStart()
        player = LivePlayer(ui.video, ::render)
        playing?.let { player?.tune(it, immediate = true) }
        sources.start()
        handleDocument()
    }

    override fun onStop() {
        sources.stop()
        ui.notice.removeCallbacks(hideInfo)
        ui.notice.visibility = View.GONE
        player?.release()
        player = null
        super.onStop()
    }

    override fun onDestroy() {
        sources.close()
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("group", group)
        outState.putString("tab", tab.name)
        outState.putString("current", current?.id ?: savedId)
        outState.putString("pendingDocument", pendingDocument?.toString())
        outState.putBoolean("full", fullscreen && !sample)
        super.onSaveInstanceState(outState)
    }

    private fun setFullscreen(full: Boolean) {
        val pad = padding
        fullscreen = full
        listOf(ui.header, ui.channels, ui.strip, ui.footer).forEach {
            it.visibility = if (full) View.GONE else View.VISIBLE
        }
        if (full) ui.root.setPadding(0, 0, 0, 0)
        else ui.root.setPadding(pad[0], pad[1], pad[2], pad[3])
        ui.notice.visibility = View.GONE
        ui.stage.isFocusableInTouchMode = full
        ui.stage.isFocusable = full
        if (full) {
            ui.stage.requestFocus()
            showInfo()
        }
    }

    private fun expand() {
        val entry = current ?: return
        val engine = player ?: return
        if (engine.failed || engine.ended) return engine.toggle()
        engine.tune(entry, immediate = true)
        setFullscreen(true)
    }

    private fun updateInfoText() {
        val entry = playing ?: return
        val engine = player ?: return
        ui.notice.text = if (sample) "本地测试   ·   720p / 50 fps   ·   左右声道交替"
            else "${entry.name}   ${engine.size}    ·    线路 ${engine.index + 1}/${entry.routes.size}     ↑ ↓ 换台    ← → 切线路"
    }

    private fun showInfo() {
        updateInfoText()
        ui.notice.removeCallbacks(hideInfo)
        ui.notice.visibility = View.VISIBLE
        ui.notice.postDelayed(hideInfo, 3200)
    }

    private fun remoteKey(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (fullscreen) {
            if (event.action != KeyEvent.ACTION_DOWN) return false
            val step = when (code) {
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP -> -1
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> 1
                else -> 0
            }
            when {
                step != 0 -> if (!sample && list.count > 0) {
                    select((list.highlighted + step).mod(list.count))
                    showInfo()
                }
                code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    val entry = current
                    if (!sample && entry != null && entry.routes.size > 1) {
                        val delta = if (code == KeyEvent.KEYCODE_DPAD_LEFT) -1 else 1
                        player?.let { it.tune(entry, true, it.index + delta) }
                    }
                    showInfo()
                }
                code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER ||
                    code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> if (event.repeatCount == 0) player?.toggle()
                code == KeyEvent.KEYCODE_INFO || code == KeyEvent.KEYCODE_MENU -> showInfo()
                else -> return false
            }
            return true
        }
        if (event.action == KeyEvent.ACTION_DOWN && list.count > 0) {
            val focus = ui.root.findFocus()
            val fromList = focus == ui.channels
            val fromActions = focus == ui.route || focus == ui.star
            when (code) {
                KeyEvent.KEYCODE_MENU -> { if (event.repeatCount == 0) manage(); return true }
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
                    ui.channels -> return ui.route.requestFocus()
                    ui.route -> return ui.star.requestFocus()
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> when (focus) {
                    ui.star -> return ui.route.requestFocus()
                    ui.route -> { moveTo(list.highlighted); return true }
                }
            }
        }
        return false
    }

    private fun moveTo(index: Int) {
        if (index !in list.items.indices) return
        val rows = ui.channels
        val height = (rows.getChildAt(0)?.height ?: 0) + rows.dividerHeight
        val top = (index - rows.firstVisiblePosition) * height
        focusChannels()
        rows.setSelectionFromTop(index, top.coerceIn(0, (rows.height - height).coerceAtLeast(0)))
        select(index)
    }

    private fun focusChannels() {
        if (ui.channels.hasFocus() && !ui.channels.isInTouchMode && ui.channels.selectedItemPosition >= 0) return
        // TV launchers and file pickers can leave the window in touch mode with no focused view.
        ui.channels.requestFocusFromTouch()
        // ListView can clear its selection when it lays out its first rows or comes back from GONE.
        ui.channels.doOnNextLayout { view ->
            val rows = ui.channels
            if (!fullscreen && view.hasFocus() && rows.selectedItemPosition < 0 && current != null) {
                rows.post {
                    if (!fullscreen && rows.hasFocus() && rows.selectedItemPosition < 0) {
                        rows.requestFocusFromTouch()
                        rows.setSelection(list.highlighted)
                    }
                }
            }
        }
    }

    private fun chooseGroup() {
        val names = channels.map { it.group }.distinct()
        AlertDialog.Builder(this).setTitle("频道分组")
            .setItems(names.toTypedArray()) { _, index ->
                group = names[index]
                showTab(Tab.GROUP, current?.id)
            }.setNegativeButton("取消", null).show()
    }

    private fun showTab(next: Tab, selected: String? = null, preserveFocus: Boolean = false) {
        val items = when (next) {
            Tab.GROUP -> channels.filter { it.group == group }
            Tab.STREAMS -> channels
            Tab.STARS -> channels.filter { it.id in list.stars }
        }
        if (items.isEmpty()) {
            if (next == Tab.STARS) notifyUser("长按频道的确定键即可收藏")
            if (next != Tab.STREAMS && (tab == next || list.count == 0)) showTab(Tab.STREAMS, selected)
            return
        }
        tab = next
        ui.groups.isActivated = next == Tab.GROUP
        ui.mine.isActivated = next == Tab.STREAMS
        ui.stars.isActivated = next == Tab.STARS
        ui.channels.nextFocusUpId = when (next) {
            Tab.GROUP -> ui.groups.id
            Tab.STREAMS -> ui.mine.id
            Tab.STARS -> ui.stars.id
        }
        val index = items.indexOfFirst { it.id == selected }.coerceAtLeast(0)
        val oldTop = if (preserveFocus && !fullscreen && items[index].id == current?.id) {
            ui.channels.getChildAt(list.highlighted - ui.channels.firstVisiblePosition)?.top
        } else null
        list.items = items
        list.highlighted = index
        list.notifyDataSetChanged()
        if (!fullscreen && (!preserveFocus || ui.root.findFocus() == null)) focusChannels()
        if (oldTop != null) ui.channels.setSelectionFromTop(index, oldTop)
        else ui.channels.setSelection(index)
        select(index)
    }

    private fun select(index: Int) {
        val entry = list.items.getOrNull(index) ?: return
        val initial = ui.title.text.isEmpty()
        list.highlighted = index
        paintRows()
        if (!sample) player?.tune(entry, immediate = initial)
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
        val entry = playing ?: return
        val engine = player ?: return
        if (fullscreen && ui.notice.isVisible) updateInfoText()
        val starred = entry.id in list.stars
        ui.star.text = if (starred) "★  已收藏" else "☆  收藏"
        ui.star.isActivated = starred
        ui.title.text = entry.name
        ui.poster.variant = list.highlighted
        ui.poster.visibility = if (engine.hasFrame) View.GONE else View.VISIBLE
        ui.video.keepScreenOn = engine.hasFrame && !engine.paused
        ui.message.text = engine.status()
        ui.message.visibility = if (ui.message.text.isEmpty()) View.GONE else View.VISIBLE
        ui.message.setBackgroundColor(if (engine.hasFrame) 0xcc0b101a.toInt() else 0)
        ui.details.text = listOf(entry.group, engine.size).filter(String::isNotBlank).joinToString("   ·   ")
        ui.route.text = getString(R.string.route_number, engine.index + 1, entry.routes.size)
        ui.counter.text = getString(R.string.counter, list.highlighted + 1, list.count, sources.status)
    }

    private fun toggleFavorite() {
        val id = current?.id ?: return
        list.stars = if (id in list.stars) list.stars - id else list.stars + id
        prefs.edit { putStringSet("stars", list.stars) }
        if (tab == Tab.STARS) {
            if (list.count == 1) showTab(Tab.STREAMS, id)
            else {
                val neighbor = list.items.getOrNull(list.highlighted + 1) ?: list.items[list.highlighted - 1]
                showTab(Tab.STARS, neighbor.id)
            }
        } else {
            list.notifyDataSetChanged()
            render()
        }
    }

    private fun chooseRoute() {
        val entry = current ?: return
        val options = entry.routes.mapIndexed { i, address ->
            "线路 ${i + 1}     ${address.toUri().host}"
        }
        AlertDialog.Builder(this).setTitle("${entry.name}  ·  切换线路")
            .setSingleChoiceItems(options.toTypedArray(), player?.index ?: 0) { dialog, i ->
                dialog.dismiss()
                val active = current
                if (active != null && entry.id == active.id) {
                    val index = active.routes.indexOf(entry.routes[i])
                    if (index >= 0) player?.tune(active, true, index)
                }
            }.setNegativeButton("返回", null).show()
    }

    private fun manage() {
        val options = mutableListOf<Pair<String, () -> Unit>>()
        options.add("频道来源  ·  ${sources.mode.label}" to { chooseSources() })
        if (sources.mode == Sources.Mode.ALL || sources.mode == Sources.Mode.PERSONAL && sources.personal.url.isNotBlank()) {
            options.add("立即更新" to { sources.refresh(manual = true) })
        }
        options.add("输入订阅网址" to { urlDialog() })
        options.add("导入本地 M3U / TXT 文件" to { pickFile() })
        options.add("播放本地测试片" to {
            sample = true
            player?.tune(LivePlayer.sample, immediate = true)
            setFullscreen(true)
        })
        if (sources.personal.channels.isNotEmpty()) options.add("删除个人订阅" to { confirmDelete() })
        AlertDialog.Builder(this).setTitle("播放源  ·  ${channels.size} 个频道")
            .setItems(options.map { it.first }.toTypedArray()) { _, i -> options[i].second() }
            .setNegativeButton("返回", null).show()
    }

    private fun chooseSources() {
        val modes = Sources.Mode.entries.filter { it != Sources.Mode.PERSONAL || sources.personal.channels.isNotEmpty() }
        val labels = modes.map {
            if (it == Sources.Mode.ALL) "合并固定、在线和个人清单" else it.label
        }
        AlertDialog.Builder(this).setTitle("频道来源")
            .setSingleChoiceItems(labels.toTypedArray(), modes.indexOf(sources.mode)) { dialog, i ->
                sources.choose(modes[i])
                dialog.dismiss()
            }.setNegativeButton("返回", null).show()
    }

    private fun urlDialog() {
        val input = EditText(this).apply {
            hint = "https://…"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true
            setText(sources.personal.url)
            selectAll()
        }
        val dialog = AlertDialog.Builder(this).setTitle("添加或替换订阅")
            .setMessage("输入可信的 M3U、TXT 或 HLS 地址。导入成功后会替换个人清单，保留内置频道。")
            .setView(input).setNegativeButton("取消", null).setPositiveButton("导入", null).show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val address = input.text.toString().trim()
            if (!Playlist.isHttpUrl(address)) input.error = "请输入 HTTP 或 HTTPS 网址"
            else {
                dialog.dismiss()
                sources.edit { fetch(address) }
            }
        }
    }

    private val documents = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        pendingDocument = uri
        handleDocument()
    }

    private fun handleDocument() {
        val uri = pendingDocument ?: return
        // After process recreation the picker can return before the previous subscription is read.
        if (!sources.loaded || player == null || isFinishing) return
        pendingDocument = null
        if (sources.personal.channels.isEmpty()) importSelection(uri)
        else AlertDialog.Builder(this).setTitle("替换个人订阅？")
            .setMessage("新文件解析成功后会替换原来的个人清单及其自动更新地址。")
            .setPositiveButton("替换") { _, _ -> importSelection(uri) }
            .setNegativeButton("取消", null).show()
    }

    private fun pickFile() {
        try {
            documents.launch(arrayOf("*/*"))
        } catch (_: ActivityNotFoundException) {
            notifyUser("系统没有文件选择器，请用订阅网址导入")
        }
    }

    private fun importSelection(uri: Uri) = sources.edit { importFile(uri) }

    private fun confirmDelete() {
        AlertDialog.Builder(this).setTitle("删除个人订阅？")
            .setMessage("内置清单和收藏会保留。")
            .setPositiveButton("删除") { _, _ -> sources.edit { clear() } }
            .setNegativeButton("取消", null).show()
    }

    private fun notifyUser(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()
}
