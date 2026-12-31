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
import dev.ktv.phone.PhonePanel
import dev.ktv.phone.SettingsApi
import dev.ktv.ui.LineupPanel
import dev.ktv.player.LivePlayer
import dev.ktv.player.RouteHistory
import dev.ktv.ui.PlaybackPanel
import dev.ktv.ui.ChannelAdapter
import dev.ktv.ui.GroupAdapter
import dev.ktv.ui.ChannelLogos
import dev.ktv.ui.GuidePanel
import dev.ktv.ui.SidePanel
import dev.ktv.ui.SubscriptionPanel

class MainActivity : ComponentActivity() {
    private lateinit var ui: HomeBinding
    private lateinit var exit: ExitPromptBinding
    private var previousFocus: View? = null
    private lateinit var sources: Sources
    private lateinit var menu: SidePanel
    private lateinit var playbackPanel: PlaybackPanel
    private val subscriptions by lazy { SubscriptionPanel(ui, menu, sources, ::manage, ::pickFile) }
    private val recent by lazy { RecentlyWatched(prefs) }
    private val guides by lazy { GuideStore(this, ::refreshGuide) }
    private val logos by lazy { ChannelLogos(this) }
    private lateinit var guidePanel: GuidePanel
    private val guideTick = object : Runnable {
        override fun run() {
            if (!foreground) return
            refreshGuide()
            ui.root.postDelayed(this, 60_000 - System.currentTimeMillis() % 60_000)
        }
    }
    private val history by lazy { RouteHistory(this) }
    private var foreground = false
    private var waiting = false
    private var interrupted = false
    private val list = ChannelAdapter()
    private val prefs by lazy { getSharedPreferences("viewing", MODE_PRIVATE) }
    private var lineup = Lineup()
    private var allChannels = emptyList<Channel>()
    private val phone by lazy {
        PhonePanel(ui, menu, ::manage, SettingsApi(prefs, sources, history, { allChannels }, ::saveProfile))
    }
    private val organizer by lazy {
        LineupPanel(menu, ::manage, prefs, sources, history, { allChannels }, { current }, ::saveProfile)
    }
    private var channels = emptyList<Channel>()
    private var player: LivePlayer? = null
    private var pausedId: String? = null
    private val categories = GroupAdapter()
    private val peek = ChannelAdapter()
    private var browsing: String? = null
    private var channelTopBeforeBrowse: Int? = null
    private val sections get() = categories.items
    private var favorites: ChannelGroup? = null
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
        menu = SidePanel(ui) {
            returnToChannels()
            render()
        }
        playbackPanel = PlaybackPanel(this, menu, history, { player }, ::manage, ::browseOnly) { channels }
        guidePanel = GuidePanel(ui, menu, guides, prefs, { sources.mode }, ::manage,
            ::clearRecent, ::configureLogos)
        list.logos = logos
        peek.logos = logos
        interrupted = prefs.getBoolean("playerActive", false)
        waiting = interrupted || history.compatible || prefs.getBoolean("browseFirst", false) || state?.getBoolean("waiting") == true
        savedId = (state?.getString("current") ?: prefs.getString("lastChannel", null))
            ?.let(Catalog::canonicalId)
        pausedId = state?.getString("paused")
        pendingDocument = state?.getString("pendingDocument")?.toUri()
        categories.active = state?.getString("section") ?: ChannelGroup.ALL
        ui.categories.adapter = categories
        ui.categories.setOnItemClickListener { _, _, index, _ ->
            sections.getOrNull(index)?.let { openSection(it.key, current?.id) }
        }
        lineup = Lineup.load(prefs)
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
        ui.channels.setOnFocusChangeListener { _, focused ->
            list.focused = focused
            paintRows()
            if (focused) updateHelp()
        }
        listOf(ui.stars, ui.manage, ui.route, ui.star).forEach { action ->
            action.setOnFocusChangeListener { _, focused -> if (focused) updateHelp() }
        }
        ui.stars.setOnClickListener {
            if (favorites == null) {
                cancelBrowse()
                ui.stars.requestFocusFromTouch()
                updateHelp()
            } else openSection(ChannelGroup.FAVORITES, current?.id)
        }
        ui.manage.setOnClickListener { manage() }
        ui.guide.root.setOnClickListener { showGuide() }
        ui.guide.root.setOnFocusChangeListener { _, focused ->
            guidePanel.focus(focused)
            if (focused) updateHelp()
        }
        ui.route.setOnClickListener { chooseRoute() }
        ui.star.setOnClickListener { menu.close(); cancelBrowse(); toggleFavorite() }
        ui.video.setOnClickListener { if (fullscreen) player?.toggle() else expand() }
        ui.video.isFocusable = false
        listOf(ui.channels, ui.stage, ui.categories, ui.stars, ui.manage, ui.route, ui.star, ui.guide.root)
            .forEach { it.setOnKeyListener { _, _, event -> remoteKey(event) } }
        sources = Sources(this, { rebuild ->
            if (rebuild) rebuildChannels()
            render()
            handleDocument()
        }, ::notifyUser)
        sources.open()
        if (!waiting && state?.getBoolean("full") == true) setFullscreen(true)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (exit.root.isVisible) return dismissExit()
                if (menu.visible) return menu.back()
                if (fullscreen) return leaveFullscreen()
                if (browsing != null) return cancelBrowse()
                if (ui.stars.hasFocus() || ui.manage.hasFocus() ||
                    ui.guide.root.hasFocus() || ui.route.hasFocus() || ui.star.hasFocus()) return returnToChannels()
                previousFocus = ui.root.findFocus()
                exit.root.isVisible = true
                ui.root.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                ui.root.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                exit.continueWatching.requestFocusFromTouch()
            }
        })
    }

    private fun saveProfile(next: Profile) {
        val previous = Profile.current(prefs)
        if (previous == next) return
        next.save(prefs)
        lineup = next.lineup
        list.stars = next.stars
        if (previous.flags["compatible"] != next.flags["compatible"]) browseOnly()
        else if (previous.flags["highBitrate"] != next.flags["highBitrate"]) player?.applyQuality()
        sources.settingsChanged()
    }

    private fun rebuildChannels() {
        val before = current?.id
        allChannels = sources.channels
        channels = lineup.arrange(allChannels)
        if (channels.isEmpty() && allChannels.isNotEmpty()) {
            // A newly selected source may contain only hidden stations. Keep navigation reachable.
            browseOnly()
            lineup = lineup.copy(hidden = lineup.hidden - allChannels.first().id)
            prefs.edit { putString(Lineup.KEY, lineup.toJson().toString()) }
            channels = lineup.arrange(allChannels)
            notifyUser("当前来源没有可见频道，已恢复第一台并暂停播放")
        }
        if (foreground) {
            configureLogos()
            guides.sync(sources.mode)
        }
        refreshSections()
        var key = categories.active
        if (before != null && sectionFor(key)?.items?.any { it.id == before } != true) {
            key = ChannelGroup.ALL
            if (!sample && channels.none { it.id == before }) browseOnly()
        }
        openSection(key, before ?: savedId, preserveFocus = list.count > 0)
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
        foreground = true
        playing?.let { tuneSelected(it, immediate = true) }
        render()
        if (exit.root.isVisible) exit.continueWatching.requestFocusFromTouch()
        if (sources.loaded) {
            configureLogos()
            guides.sync(sources.mode)
        }
        ui.root.post(guideTick)
        sources.start()
        handleDocument()
    }

    override fun onPause() {
        releasePlayback()
        super.onPause()
    }

    private fun releasePlayback() {
        foreground = false
        if (playbackPanel.testing || phone.active) menu.close()
        ui.root.removeCallbacks(guideTick)
        guides.stop()
        logos.allow(emptySet())
        sources.stop()
        stopPlayer()
        if (history.compatible || prefs.getBoolean("browseFirst", false)) {
            waiting = true
            if (fullscreen) leaveFullscreen()
        }
    }

    private fun browseOnly() {
        waiting = true
        stopPlayer()
        pausedId = null
        render()
    }

    private fun startPlayer(): LivePlayer {
        player?.let { return it }
        // Clear only after a clean release. Process death or power loss can also leave this set.
        prefs.edit { putBoolean("playerActive", true) }
        return LivePlayer(ui.video, history, ::watched, ::render).also { player = it }
    }

    private fun stopPlayer() {
        ui.notice.removeCallbacks(hideInfo)
        ui.notice.visibility = View.GONE
        ui.video.keepScreenOn = false
        val active = player ?: return
        pausedId = playing?.id?.takeIf { active.paused }
        player = null
        active.release()
        if (!interrupted) prefs.edit { remove("playerActive") }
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
        outState.putBoolean("waiting", waiting)
        outState.putBoolean("full", fullscreen && !sample)
        super.onSaveInstanceState(outState)
    }

    private fun setFullscreen(full: Boolean) {
        val pad = padding
        if (full) menu.close()
        fullscreen = full
        listOf(ui.header, ui.sidebar, ui.channels, ui.guide.root, ui.strip, ui.footer).forEach {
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
        if (sample && waiting) stopPlayer()
        sample = false
        setFullscreen(false)
        moveTo(list.highlighted)
    }

    private fun expand() {
        menu.close()
        if (browsing != null) cancelBrowse()
        val entry = current ?: return
        if (!foreground) return
        if (waiting) {
            waiting = false
            interrupted = false
            pausedId = null
            startPlayer().tune(entry, immediate = true)
            if (player?.failed == false) setFullscreen(true)
            return
        }
        val engine = player ?: return
        if (engine.failed || engine.ended || engine.paused) return engine.toggle()
        engine.tune(entry, immediate = true)
        setFullscreen(true)
    }

    private fun updateInfoText() {
        val entry = playing ?: return
        val engine = player ?: return
        val programme = guides.guide.current(entry, System.currentTimeMillis())?.let {
            "    ${Guide.clock(it.start)}  ${it.title.take(26)}"
        }.orEmpty()
        ui.notice.text = if (sample) "本地测试   ·   720p / 50 fps   ·   左右声道交替"
            else "${entry.name}$programme\n${engine.formatInfo}    ·    线路 ${engine.index + 1}/${entry.routes.size}\n↑ ↓ 换台    ← 频道    → 换线"
    }

    private fun showInfo() {
        updateInfoText()
        ui.notice.removeCallbacks(hideInfo)
        ui.notice.visibility = View.VISIBLE
        ui.notice.postDelayed(hideInfo, 3200)
    }

    private fun updateHelp() {
        if (fullscreen || menu.visible) return
        ui.help.setText(when (ui.root.findFocus()) {
            ui.stars -> if (favorites == null) R.string.empty_stars else R.string.shortcut_help
            ui.manage -> R.string.shortcut_help
            ui.categories -> R.string.category_help
            ui.guide.root -> R.string.guide_help
            ui.route, ui.star -> R.string.action_help
            else -> R.string.help
        })
    }

    private fun remoteKey(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (code == KeyEvent.KEYCODE_GUIDE) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 && sources.loaded) showGuide()
            return true
        }
        if (code == KeyEvent.KEYCODE_MENU) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 && sources.loaded) {
                if (fullscreen) leaveFullscreen()
                manage()
            }
            return true
        }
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
                code == KeyEvent.KEYCODE_INFO -> showInfo()
                else -> return false
            }
            return true
        }
        if (event.action == KeyEvent.ACTION_DOWN && list.count > 0) {
            val focus = ui.root.findFocus()
            // One horizontal press crosses a single column, even on remotes with fast repeats.
            if (event.repeatCount > 0 &&
                (code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT)) return true
            if (focus == ui.stars || focus == ui.manage) {
                when (code) {
                    KeyEvent.KEYCODE_DPAD_UP -> ui.stars.requestFocus()
                    KeyEvent.KEYCODE_DPAD_DOWN -> if (focus == ui.stars) ui.manage.requestFocus() else beginBrowse(ChannelGroup.ALL)
                    KeyEvent.KEYCODE_DPAD_RIGHT -> focus.performClick()
                    KeyEvent.KEYCODE_DPAD_LEFT -> Unit
                    else -> return false
                }
                return true
            }
            if (focus == ui.categories) {
                val pos = sections.indexOfFirst { it.key == browsing }.coerceAtLeast(0)
                when (code) {
                    KeyEvent.KEYCODE_DPAD_UP -> if (pos == 0) {
                        cancelBrowse()
                        ui.manage.requestFocus()
                    } else browse(pos - 1)
                    KeyEvent.KEYCODE_DPAD_DOWN -> browse((pos + 1).coerceAtMost(sections.lastIndex))
                    KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER ->
                        if (event.repeatCount == 0) openSection(sections[pos].key, current?.id)
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        cancelBrowse()
                        ui.stars.requestFocus()
                    }
                    else -> return false
                }
                return true
            }
            if (focus == ui.guide.root) {
                when (code) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> returnToChannels()
                    KeyEvent.KEYCODE_DPAD_DOWN -> ui.route.requestFocus()
                    KeyEvent.KEYCODE_DPAD_UP -> ui.manage.requestFocus()
                    KeyEvent.KEYCODE_DPAD_RIGHT -> Unit
                    else -> return false
                }
                return true
            }
            val fromList = focus == ui.channels
            val fromActions = focus == ui.route || focus == ui.star
            when (code) {
                KeyEvent.KEYCODE_DPAD_DOWN -> when {
                    fromList -> { moveTo(list.highlighted + 1); return true }
                }
                KeyEvent.KEYCODE_DPAD_UP -> when {
                    fromList && list.highlighted > 0 -> { moveTo(list.highlighted - 1); return true }
                    fromList -> return ui.stars.requestFocus()
                    fromActions -> return ui.guide.root.requestFocus()
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> when (focus) {
                    ui.channels -> return ui.route.requestFocus()
                    ui.route -> return ui.star.requestFocus()
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> when (focus) {
                    ui.channels -> {
                        if (categories.active == ChannelGroup.FAVORITES) ui.stars.requestFocus()
                        else beginBrowse(categories.active)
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

    private fun showGuide() {
        if (fullscreen) leaveFullscreen()
        if (browsing != null) cancelBrowse()
        current?.let(guidePanel::schedule)
    }

    private fun configureLogos() {
        logos.allow(if (sources.mode == Sources.Mode.ALL && guidePanel.logosEnabled)
            sources.logoNames else emptySet())
        refreshGuide()
    }

    // Refresh metadata in place. A list adapter reset can move the cursor and tune another station.
    private fun refreshGuide() {
        if (!foreground) return
        list.guide = guides.guide
        peek.guide = guides.guide
        with(ui.channels) {
            val visible = adapter as? ChannelAdapter ?: return
            for (i in 0 until childCount) {
                visible.updateDetails(ChannelBinding.bind(getChildAt(i)), firstVisiblePosition + i)
            }
        }
        current?.let(guidePanel::render)
        if (fullscreen && ui.notice.isVisible) updateInfoText()
    }

    private fun watched(entry: Channel) {
        if (recent.ids.firstOrNull() == entry.id) return
        recent.watched(entry)
        // Keep the open channel list still. Update just the recent group after a successful tune.
        val index = sections.indexOfFirst { it.key == ChannelGroup.RECENT }
        if (index < 0) refreshSections() else {
            val previous = sections[index]
            val selected = channels.firstOrNull { it.id == entry.id } ?: return
            val items = (listOf(selected) + previous.items.filterNot { it.id == entry.id }).take(20)
            categories.items = sections.toMutableList().apply { set(index, previous.copy(items = items)) }
            categories.notifyDataSetChanged()
        }
        browsing?.let { key -> positionGroup(sections.indexOfFirst { it.key == key }) }
    }

    private fun clearRecent() {
        recent.clear()
        refreshSections()
        if (categories.active == ChannelGroup.RECENT) openSection(ChannelGroup.ALL, current?.id)
    }

    private var lastSectionRevision = -1L
    private var sectionTime = 0L

    private fun refreshSections() {
        lastSectionRevision = history.revision
        sectionTime = System.currentTimeMillis()
        val groups = ChannelGroup.build(channels, list.stars, lineup.arrange(sources.homeNetwork), recent.ids,
            channels.filter(history::playable), lineup.groups, lineup.order.isNotEmpty())
        favorites = groups.find { it.key == ChannelGroup.FAVORITES }
        categories.items = groups.filterNot { it.key == ChannelGroup.FAVORITES }
        categories.notifyDataSetChanged()
    }

    private fun sectionFor(key: String) = if (key == ChannelGroup.FAVORITES) favorites
        else sections.find { it.key == key }

    private fun positionGroup(index: Int) {
        if (index !in sections.indices) return
        val rows = ui.categories
        val height = rows.getChildAt(0)?.height ?: 0
        val step = height + rows.dividerHeight
        val top = rows.getChildAt(index - rows.firstVisiblePosition)?.top
            ?: if (index <= rows.firstVisiblePosition) 0 else minOf(step * index, rows.height - height)
        rows.setSelectionFromTop(index, top.coerceIn(0, (rows.height - height).coerceAtLeast(0)))
    }

    // Wait for Right/OK before tuning. The channel column can show a different group in the meantime.
    private fun beginBrowse(key: String) {
        // A snapshot when leaving the channel column prevents a late failure moving the cursor.
        if (history.revision != lastSectionRevision || System.currentTimeMillis() - sectionTime !in 0..59_999L) {
            refreshSections()
        }
        browse(sections.indexOfFirst { it.key == key }.coerceAtLeast(0))
    }

    private fun browse(index: Int) {
        val section = sections.getOrNull(index) ?: return
        if (browsing == null) {
            channelTopBeforeBrowse = ui.channels.getChildAt(list.highlighted - ui.channels.firstVisiblePosition)?.top
        }
        browsing = section.key
        if (!ui.categories.hasFocus()) ui.categories.requestFocusFromTouch()
        positionGroup(index)
        ui.help.setText(R.string.category_help)
        ui.channelHeading.text = getString(R.string.group_title, section.name)
        peek.items = section.items
        peek.stars = list.stars
        peek.highlighted = section.items.indexOfFirst { it.id == current?.id }
        val row = peek.highlighted.coerceAtLeast(0)
        val height = ui.channels.getChildAt(0)?.height ?: 0
        val top = channelTopBeforeBrowse?.takeIf { section.key == categories.active }
            ?: minOf(row, 2) * (height + ui.channels.dividerHeight)
        if (ui.channels.adapter !== peek) ui.channels.adapter = peek else peek.notifyDataSetChanged()
        ui.channels.setSelectionFromTop(row, top)
    }

    private fun cancelBrowse() {
        if (browsing == null) return
        browsing = null
        ui.channels.adapter = list
        val section = sectionFor(categories.active)
        if (section != null) {
            positionGroup(sections.indexOf(section))
            ui.channelHeading.text = getString(R.string.group_title, section.name)
        } else if (categories.active == ChannelGroup.PLAYABLE) {
            // The last working route may have failed while the user browsed other groups.
            ui.channelHeading.text = getString(R.string.group_title, "近期可播")
        }
        returnToChannels()
        channelTopBeforeBrowse?.let { ui.channels.setSelectionFromTop(list.highlighted, it) }
        channelTopBeforeBrowse = null
    }

    private fun returnToChannels() {
        focusChannels()
        if (ui.channels.selectedItemPosition != list.highlighted) ui.channels.setSelection(list.highlighted)
        updateHelp()
    }

    private fun pick(index: Int) {
        val key = browsing
        if (key != null) return openSection(key, peek.items.getOrNull(index)?.id)
        // When OK follows a direction key before the next layout, ListView can still
        // deliver the old row. Touch events always use the row that was tapped.
        val rows = ui.channels
        if (rows.hasFocus() && !rows.isInTouchMode && rows.isLayoutRequested) return
        select(index)
    }

    private fun openSection(key: String, selected: String?, preserveFocus: Boolean = false) {
        val section = sectionFor(key) ?: sections.firstOrNull() ?: return
        val items = if (preserveFocus && section.key == ChannelGroup.RECENT &&
            categories.active == ChannelGroup.RECENT) {
            val oldOrder = list.items.map { it.id }
            section.items.sortedBy { oldOrder.indexOf(it.id).let { position -> if (position < 0) Int.MAX_VALUE else position } }
        } else section.items
        val restoreBrowse = browsing.takeIf { preserveFocus && !menu.visible }
        browsing = restoreBrowse
        if (restoreBrowse == null) channelTopBeforeBrowse = null
        categories.active = section.key
        categories.notifyDataSetChanged()
        positionGroup(sections.indexOf(section))
        ui.stars.isActivated = section.key == ChannelGroup.FAVORITES
        ui.channelHeading.text = getString(R.string.group_title, section.name)
        updateHelp()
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
        if (!foreground || (waiting && !sample)) return
        val active = startPlayer()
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
        val engine = player
        playbackPanel.updateFormat()
        if (!sample) guidePanel.render(entry)
        if (fullscreen && ui.notice.isVisible) updateInfoText()
        val starred = entry.id in list.stars
        ui.star.text = if (starred) "★  已收藏" else "☆  收藏"
        ui.star.isActivated = starred
        ui.title.text = entry.name
        ui.poster.variant = list.highlighted
        ui.poster.isVisible = engine?.hasFrame != true
        ui.video.keepScreenOn = engine?.hasFrame == true && !engine.paused
        ui.message.text = engine?.status() ?: when {
            interrupted -> "上次播放未正常结束\n已暂停自动播放  ·  确定播放"
            waiting && history.compatible -> "投影兼容模式  ·  确定播放"
            waiting -> "正在浏览频道  ·  确定播放"
            else -> ""
        }
        ui.message.visibility = if (ui.message.text.isEmpty()) View.GONE else View.VISIBLE
        ui.message.setBackgroundColor(if (engine?.hasFrame == true) 0xcc0b101a.toInt() else 0)
        val index = engine?.index ?: history.order(entry).index
        val onLan = entry.routes.getOrNull(index)?.let(Playlist::isMulticast) == true
        val origin = if (onLan) "IPTV 组播" else entry.group
        ui.details.text = listOf(origin, engine?.size.orEmpty()).filter(String::isNotBlank).joinToString("   ·   ")
        ui.route.text = getString(R.string.route_number, index + 1, entry.routes.size)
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
            val host = if (Playlist.isMulticast(address)) "IPTV" else address.toUri().host.orEmpty()
            val result = history.describe(address)
            "${i + 1}   $result   $host"
        }
        menu.show("${entry.name}  ·  ${history.mode.label}", options, player?.index ?: history.order(entry).index) { i ->
            menu.close()
            val active = current
            if (active != null && entry.id == active.id) {
                val index = active.routes.indexOf(entry.routes[i])
                if (foreground && index >= 0) {
                    waiting = false
                    interrupted = false
                    pausedId = null
                    startPlayer().tune(active, true, index)
                }
            }
        }
    }

    private fun manage() {
        if (!sources.loaded) return
        if (browsing != null) cancelBrowse()
        val options = mutableListOf<Pair<String, () -> Unit>>()
        options.add("频道来源  ·  ${sources.mode.label}" to ::chooseSources)
        options.add("播放设置  ·  画质、选线与兼容模式" to { playbackPanel.settings() })
        options.add("手机扫码配置  ·  整理频道与备份" to { phone.show() })
        options.add("频道管理  ·  排序、隐藏与失效" to { organizer.show() })
        options.add("在线目录与定时更新" to { organizer.providers() })
        if (sources.homeNetwork.isNotEmpty()) {
            options.add("家庭 IPTV 检测" to {
                playbackPanel.diagnose(sources.homeNetwork, ::browseOnly)
            })
        }
        if (sources.canUpdate) {
            options.add("立即更新" to { menu.close(); sources.refresh(manual = true) })
        }
        options.add("节目单、台标与最近观看" to guidePanel::openSettings)
        options.add("我的订阅  ·  ${sources.subscriptions.size} / ${Sources.LIMIT}" to { subscriptions.show() })
        options.add("输入订阅网址" to { subscriptions.address() })
        options.add("导入本地 M3U / TXT 文件" to { menu.close(); pickFile() })
        options.add("播放本地测试片" to playSample@{
            menu.close()
            if (!foreground) return@playSample
            sample = true
            startPlayer().tune(LivePlayer.sample, immediate = true)
            setFullscreen(true)
        })
        menu.show("播放源  ·  清单中有 ${channels.size} 个频道", options.map { it.first }) { i ->
            options[i].second()
        }
    }

    private fun chooseSources() {
        val modes = Sources.Mode.entries.filter { it != Sources.Mode.PERSONAL || sources.hasPersonal }
        val labels = modes.map {
            val mark = if (it == sources.mode) "✓  " else ""
            mark + it.label
        }
        menu.show("频道来源", labels, modes.indexOf(sources.mode), back = ::manage) { i ->
            menu.close()
            if (modes[i] != sources.mode) sources.choose(modes[i])
        }
    }

    private val documents = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        pendingDocument = uri
        handleDocument()
    }

    private fun handleDocument() {
        val uri = pendingDocument ?: return
        // After process recreation the picker can return before the previous subscription is read.
        if (!sources.loaded || !foreground || isFinishing || exit.root.isVisible) return
        pendingDocument = null
        subscriptions.importFile(uri)
    }

    private fun pickFile() {
        try {
            documents.launch(arrayOf("*/*"))
        } catch (_: ActivityNotFoundException) {
            notifyUser("系统没有文件选择器，请用订阅网址导入")
        }
    }

    private fun notifyUser(text: String) {
        if (foreground && !isFinishing) Toast.makeText(this, text, Toast.LENGTH_LONG).show()
    }
}
