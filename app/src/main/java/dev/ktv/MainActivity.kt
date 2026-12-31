package dev.ktv

import android.content.ActivityNotFoundException
import android.net.Uri
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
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
import dev.ktv.databinding.ExitPromptBinding
import dev.ktv.databinding.HomeBinding
import dev.ktv.player.LivePlayer
import dev.ktv.ui.ChannelAdapter
import dev.ktv.ui.GroupAdapter
import dev.ktv.ui.SidePanel

class MainActivity : ComponentActivity() {
    private lateinit var ui: HomeBinding
    private lateinit var exit: ExitPromptBinding
    private var previousFocus: View? = null
    private lateinit var sources: Sources
    private lateinit var menu: SidePanel
    private val list = ChannelAdapter()
    private val prefs by lazy { getSharedPreferences("viewing", MODE_PRIVATE) }
    private var channels = emptyList<Channel>()
    private var player: LivePlayer? = null
    private var pausedId: String? = null
    private val categories = GroupAdapter()
    private val peek = ChannelAdapter()
    private var browsing: String? = null
    private var sections = emptyList<ChannelGroup>()
    private var fullscreen = false
    private var sample = false
    private var savedId: String? = null
    private var pendingDocument: Uri? = null
    private val current get() = list.items.getOrNull(list.highlighted)
    private val playing get() = if (sample) LivePlayer.sample else current
    private val padding by lazy { with(ui.root) { intArrayOf(paddingLeft, paddingTop, paddingRight, paddingBottom) } }
    private val hideInfo = Runnable { ui.notice.visibility = View.GONE }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val state = savedInstanceState
        ui = HomeBinding.inflate(layoutInflater)
        setContentView(ui.root)
        // Keep the prompt in this Activity's window and the video surface in place underneath.
        exit = ExitPromptBinding.inflate(layoutInflater, findViewById(android.R.id.content), true)
        exit.continueWatching.setOnClickListener { dismissExit() }
        exit.confirmExit.setOnClickListener {
            releasePlayback()
            finish()
        }
        listOf(exit.continueWatching, exit.confirmExit).forEach { button ->
            button.setOnKeyListener { _, code, event ->
                val target = when (code) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> exit.continueWatching
                    KeyEvent.KEYCODE_DPAD_RIGHT -> exit.confirmExit
                    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> return@setOnKeyListener true
                    else -> return@setOnKeyListener false
                }
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) target.requestFocusFromTouch()
                true
            }
        }
        androidx.core.view.ViewCompat.setAccessibilityPaneTitle(exit.root, getString(R.string.exit_question))
        menu = SidePanel(ui)
        savedId = (state?.getString("current") ?: prefs.getString("lastChannel", null))
            ?.let(Catalog::canonicalId)
        pausedId = state?.getString("paused")
        pendingDocument = state?.getString("pendingDocument")?.toUri()
        categories.active = state?.getString("section") ?: ChannelGroup.ALL
        ui.categories.adapter = categories
        ui.categories.setOnItemClickListener { _, _, index, _ ->
            sections.getOrNull(index)?.let { openSection(it.key, current?.id) }
        }
        list.stars = prefs.getStringSet("stars", emptySet()).orEmpty().mapTo(mutableSetOf(), Catalog::canonicalId)
        ui.channels.adapter = list
        ui.channels.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (!fullscreen && !menu.visible && browsing == null && ui.channels.hasFocus() && position != list.highlighted) select(position)
            }
        }
        ui.channels.setOnItemClickListener { _, _, index, _ ->
            pick(index)
            expand()
        }
        ui.channels.setOnItemLongClickListener { _, _, index, _ ->
            pick(index)
            toggleFavorite()
            true
        }
        ui.channels.setOnFocusChangeListener { _, focused -> list.focused = focused; paintRows() }
        ui.stars.setOnClickListener {
            menu.close()
            if (sections.none { it.key == ChannelGroup.FAVORITES }) notifyUser("长按频道的确定键即可收藏")
            else openSection(ChannelGroup.FAVORITES, current?.id)
        }
        ui.manage.setOnClickListener { if (menu.visible) menu.close() else manage() }
        ui.route.setOnClickListener { chooseRoute() }
        ui.star.setOnClickListener { menu.close(); cancelBrowse(); toggleFavorite() }
        ui.video.setOnClickListener { if (fullscreen) player?.toggle() else expand() }
        ui.video.isFocusable = false
        listOf(ui.channels, ui.stage, ui.categories, ui.stars, ui.manage, ui.route, ui.star)
            .forEach { it.setOnKeyListener { _, _, event -> remoteKey(event) } }
        sources = Sources(this, { rebuild ->
            if (rebuild) {
                channels = sources.channels
                refreshSections()
                openSection(categories.active, current?.id ?: savedId, preserveFocus = list.count > 0)
            }
            render()
            handleDocument()
        }, ::notifyUser)
        sources.open()
        if (state?.getBoolean("full") == true) setFullscreen(true)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (exit.root.isVisible) return dismissExit()
                if (menu.visible) return menu.back()
                if (fullscreen) return leaveFullscreen()
                if (browsing != null) return cancelBrowse()
                previousFocus = ui.root.findFocus()
                exit.root.isVisible = true
                ui.root.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                ui.root.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                exit.continueWatching.requestFocusFromTouch()
            }
        })
    }

    private fun dismissExit() {
        ui.root.descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
        ui.root.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        exit.root.isVisible = false
        val target = previousFocus
        previousFocus = null
        if (target == null || target == ui.channels || !target.requestFocusFromTouch()) {
            focusChannels()
            if (list.count > 0 && ui.channels.selectedItemPosition != list.highlighted) {
                ui.channels.setSelection(list.highlighted)
            }
        }
        handleDocument()
    }

    override fun onResume() {
        super.onResume()
        if (isFinishing) return
        player = LivePlayer(ui.video, ::render)
        playing?.let { tuneSelected(it, immediate = true) }
        if (exit.root.isVisible) exit.continueWatching.requestFocusFromTouch()
        sources.start()
        handleDocument()
    }

    override fun onPause() {
        releasePlayback()
        super.onPause()
    }

    private fun releasePlayback() {
        sources.stop()
        ui.notice.removeCallbacks(hideInfo)
        ui.notice.visibility = View.GONE
        ui.video.keepScreenOn = false
        val active = player ?: return
        pausedId = playing?.id?.takeIf { active.paused }
        player = null
        active.release()
    }

    override fun onDestroy() {
        sources.close()
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("section", categories.active)
        outState.putString("current", current?.id ?: savedId)
        outState.putString("paused", if (player?.paused == true) playing?.id else pausedId)
        outState.putString("pendingDocument", pendingDocument?.toString())
        outState.putBoolean("full", fullscreen && !sample)
        super.onSaveInstanceState(outState)
    }

    private fun setFullscreen(full: Boolean) {
        val pad = padding
        if (full) menu.close()
        fullscreen = full
        listOf(ui.header, ui.sidebar, ui.channels, ui.strip, ui.footer).forEach {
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

    private fun leaveFullscreen() {
        sample = false
        setFullscreen(false)
        moveTo(list.highlighted)
    }

    private fun expand() {
        menu.close()
        if (browsing != null) cancelBrowse()
        val entry = current ?: return
        val engine = player ?: return
        if (engine.failed || engine.ended || engine.paused) return engine.toggle()
        engine.tune(entry, immediate = true)
        setFullscreen(true)
    }

    private fun updateInfoText() {
        val entry = playing ?: return
        val engine = player ?: return
        ui.notice.text = if (sample) "本地测试   ·   720p / 50 fps   ·   左右声道交替"
            else "${entry.name}   ${engine.size}    ·    线路 ${engine.index + 1}/${entry.routes.size}     ↑ ↓ 换台    ← 频道    → 换线"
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
                code == KeyEvent.KEYCODE_DPAD_LEFT -> if (event.repeatCount == 0) leaveFullscreen()
                code == KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    val entry = current
                    if (!sample && entry != null && entry.routes.size > 1 && event.repeatCount == 0) {
                        player?.let { it.tune(entry, true, it.index + 1) }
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
            if (focus == ui.categories) {
                val pos = sections.indexOfFirst { it.key == browsing }.coerceAtLeast(0)
                when (code) {
                    KeyEvent.KEYCODE_DPAD_UP -> if (pos == 0) {
                        cancelBrowse()
                        ui.stars.requestFocus()
                    } else browse(pos - 1)
                    KeyEvent.KEYCODE_DPAD_DOWN -> browse((pos + 1).coerceAtMost(sections.lastIndex))
                    KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER ->
                        if (event.repeatCount == 0) openSection(sections[pos].key, current?.id)
                    KeyEvent.KEYCODE_DPAD_LEFT -> Unit
                    KeyEvent.KEYCODE_MENU -> if (event.repeatCount == 0) manage()
                    else -> return false
                }
                return true
            }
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
                    ui.channels -> {
                        if (event.repeatCount == 0) browse(sections.indexOfFirst { it.key == categories.active })
                        return true
                    }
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

    private fun refreshSections() {
        sections = ChannelGroup.build(channels, list.stars, sources.homeNetwork)
        categories.items = sections
        categories.notifyDataSetChanged()
    }

    private fun positionGroup(index: Int) {
        val rows = ui.categories
        val height = rows.getChildAt(0)?.height ?: 0
        val step = height + rows.dividerHeight
        val top = rows.getChildAt(index - rows.firstVisiblePosition)?.top
            ?: if (index <= rows.firstVisiblePosition) 0 else minOf(step * index, rows.height - height)
        rows.setSelectionFromTop(index, top.coerceIn(0, (rows.height - height).coerceAtLeast(0)))
    }

    // Wait for Right/OK before tuning. The channel column can show a different group in the meantime.
    private fun browse(index: Int) {
        val section = sections.getOrNull(index) ?: return
        browsing = section.key
        if (!ui.categories.hasFocus()) ui.categories.requestFocusFromTouch()
        positionGroup(index)
        ui.help.setText(R.string.category_help)
        ui.channelHeading.text = getString(R.string.group_title, section.name)
        peek.items = section.items
        peek.stars = list.stars
        peek.highlighted = section.items.indexOfFirst { it.id == current?.id }
        if (ui.channels.adapter !== peek) ui.channels.adapter = peek else peek.notifyDataSetChanged()
        val row = peek.highlighted.coerceAtLeast(0)
        val height = ui.channels.getChildAt(0)?.height ?: 0
        ui.channels.setSelectionFromTop(row, minOf(row, 2) * (height + ui.channels.dividerHeight))
    }

    private fun cancelBrowse() {
        if (browsing == null) return
        browsing = null
        ui.help.setText(R.string.help)
        ui.channels.adapter = list
        val index = sections.indexOfFirst { it.key == categories.active }
        sections.getOrNull(index)?.let { section ->
            positionGroup(index)
            ui.channelHeading.text = getString(R.string.group_title, section.name)
        }
        focusChannels()
        ui.channels.setSelection(list.highlighted)
    }

    private fun pick(index: Int) {
        val key = browsing
        if (key == null) select(index)
        else openSection(key, peek.items.getOrNull(index)?.id)
    }

    private fun openSection(key: String, selected: String?, preserveFocus: Boolean = false) {
        val section = sections.find { it.key == key } ?: sections.firstOrNull() ?: return
        val items = section.items
        val restoreBrowse = browsing.takeIf { preserveFocus && !menu.visible }
        browsing = null
        categories.active = section.key
        categories.notifyDataSetChanged()
        positionGroup(sections.indexOf(section))
        ui.stars.isActivated = section.key == ChannelGroup.FAVORITES
        ui.channelHeading.text = getString(R.string.group_title, section.name)
        if (!menu.visible) ui.help.setText(R.string.help)
        val index = items.indexOfFirst { it.id == selected }.coerceAtLeast(0)
        val oldTop = when {
            fullscreen -> null
            ui.channels.adapter === peek && peek.items == items ->
                ui.channels.getChildAt(index - ui.channels.firstVisiblePosition)?.top
            preserveFocus && items[index].id == current?.id ->
                ui.channels.getChildAt(list.highlighted - ui.channels.firstVisiblePosition)?.top
            else -> null
        }
        list.items = items
        list.highlighted = index
        if (ui.channels.adapter !== list) ui.channels.adapter = list else list.notifyDataSetChanged()
        if (!fullscreen && !exit.root.isVisible && !menu.visible && (!preserveFocus || ui.root.findFocus() == null)) focusChannels()
        if (oldTop != null) ui.channels.setSelectionFromTop(index, oldTop)
        else ui.channels.setSelection(index)
        select(index)
        if (restoreBrowse != null) browse(sections.indexOfFirst { it.key == restoreBrowse }.coerceAtLeast(0))
    }

    private fun select(index: Int) {
        val entry = list.items.getOrNull(index) ?: return
        val initial = ui.title.text.isEmpty()
        list.highlighted = index
        paintRows()
        if (!sample) tuneSelected(entry, immediate = initial)
        render()
    }

    private fun tuneSelected(entry: Channel, immediate: Boolean) {
        val active = player ?: return
        active.tune(entry, immediate = immediate, startPaused = pausedId == entry.id)
        pausedId = null
    }

    private fun paintRows() {
        with(ui.channels) {
            val visibleList = adapter as? ChannelAdapter ?: return
            for (i in 0 until childCount) {
                visibleList.paint(ChannelBinding.bind(getChildAt(i)), firstVisiblePosition + i)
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
        val onLan = entry.routes.getOrNull(engine.index)?.let(Playlist::isMulticast) == true
        val origin = if (onLan) "IPTV 组播" else entry.group
        ui.details.text = listOf(origin, engine.size).filter(String::isNotBlank).joinToString("   ·   ")
        ui.route.text = getString(R.string.route_number, engine.index + 1, entry.routes.size)
        ui.counter.text = getString(R.string.counter, list.highlighted + 1, list.count, sources.status)
    }

    private fun toggleFavorite() {
        val id = current?.id ?: return
        list.stars = if (id in list.stars) list.stars - id else list.stars + id
        prefs.edit { putStringSet("stars", list.stars) }
        refreshSections()
        if (categories.active == ChannelGroup.FAVORITES) {
            if (list.count == 1) openSection(ChannelGroup.ALL, id)
            else {
                val neighbor = list.items.getOrNull(list.highlighted + 1) ?: list.items[list.highlighted - 1]
                openSection(ChannelGroup.FAVORITES, neighbor.id)
            }
        } else {
            list.notifyDataSetChanged()
            render()
        }
    }

    private fun chooseRoute() {
        if (browsing != null) cancelBrowse()
        val entry = current ?: return
        val options = entry.routes.mapIndexed { i, address ->
            val host = if (Playlist.isMulticast(address)) "IPTV 组播" else address.toUri().host
            "线路 ${i + 1}     $host"
        }
        menu.show("${entry.name}  ·  切换线路", options, player?.index ?: 0) { i ->
            menu.close()
            val active = current
            if (active != null && entry.id == active.id) {
                val index = active.routes.indexOf(entry.routes[i])
                if (index >= 0) player?.tune(active, true, index)
            }
        }
    }

    private fun manage() {
        if (!sources.loaded) return
        if (browsing != null) cancelBrowse()
        val options = mutableListOf<Pair<String, () -> Unit>>()
        options.add("频道来源  ·  ${sources.mode.label}" to ::chooseSources)
        if (sources.mode == Sources.Mode.ALL || sources.mode == Sources.Mode.PERSONAL && sources.personal.url.isNotBlank()) {
            options.add("立即更新" to { menu.close(); sources.refresh(manual = true) })
        }
        options.add("输入订阅网址" to ::editAddress)
        options.add("导入本地 M3U / TXT 文件" to { menu.close(); pickFile() })
        options.add("播放本地测试片" to {
            menu.close()
            sample = true
            player?.tune(LivePlayer.sample, immediate = true)
            setFullscreen(true)
        })
        if (sources.personal.channels.isNotEmpty()) options.add("删除个人订阅" to ::confirmDelete)
        menu.show("播放源  ·  清单中有 ${channels.size} 个频道", options.map { it.first }) { i ->
            options[i].second()
        }
    }

    private fun chooseSources() {
        val modes = Sources.Mode.entries.filter { it != Sources.Mode.PERSONAL || sources.personal.channels.isNotEmpty() }
        val labels = modes.map {
            val mark = if (it == sources.mode) "✓  " else ""
            mark + it.label
        }
        menu.show("频道来源", labels, modes.indexOf(sources.mode), back = ::manage) { i ->
            menu.close()
            if (modes[i] != sources.mode) sources.choose(modes[i])
        }
    }

    private fun editAddress() {
        menu.show("输入可信的 M3U、TXT 或 HLS 网址。导入后替换个人订阅。", listOf("导入", "取消"),
            back = ::manage, address = sources.personal.url) { i ->
            if (i == 1) return@show manage()
            val address = ui.panel.address.text.toString().trim()
            if (!Playlist.isHttpUrl(address)) {
                ui.panel.heading.setText(R.string.address_error)
                ui.panel.address.requestFocus()
            } else {
                menu.close()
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
        if (!sources.loaded || player == null || isFinishing || exit.root.isVisible) return
        pendingDocument = null
        if (sources.personal.channels.isEmpty()) importSelection(uri)
        else menu.show("替换个人订阅？新文件解析成功后会替换原清单及自动更新地址。", listOf("取消", "替换")) { i ->
            menu.close()
            if (i == 1) importSelection(uri)
        }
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
        menu.show("删除个人订阅？内置清单和收藏会保留。", listOf("取消", "删除"), back = ::manage) { i ->
            menu.close()
            if (i == 1) sources.edit { clear() }
        }
    }

    private fun notifyUser(text: String) {
        if (player != null && !isFinishing) Toast.makeText(this, text, Toast.LENGTH_LONG).show()
    }
}
