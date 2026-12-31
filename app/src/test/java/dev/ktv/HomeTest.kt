package dev.ktv

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.content.Context
import android.os.Bundle
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.widget.ListView
import android.widget.TextView
import androidx.media3.ui.PlayerView
import dev.ktv.data.Playlist
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.android.controller.ActivityController
import org.robolectric.shadows.ShadowAlertDialog
import java.io.File
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh-rCN-w960dp-h540dp-land-television-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HomeTest {
    private lateinit var controller: ActivityController<MainActivity>

    private fun withHome(state: Bundle? = null, extra: String = "", test: (MainActivity) -> Unit) {
        // Keep tests independent of public streams. The invalid local endpoint never leaves the device.
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("viewing", Context.MODE_PRIVATE).edit().putString("mode", "PERSONAL").apply()
        File(app.filesDir, "playlist.cache").writeText(
            "123\n\n新闻,#genre#\n本地新闻,http://127.0.0.1:1/one.m3u8\n" +
                "体育,#genre#\n体育频道,http://127.0.0.1:1/two.m3u8\n" +
                "体育频道,http://127.0.0.1:1/backup.m3u8\nCCTV-5,http://127.0.0.1:1/three.m3u8\n" + extra
        )
        controller = Robolectric.buildActivity(MainActivity::class.java)
        if (state == null) controller.setup() else controller.setup(state)
        controller.visible().windowFocusChanged(true)
        try {
            val activity = controller.get()
            val main = shadowOf(Looper.getMainLooper())
            val counter = activity.findViewById<TextView>(R.id.counter)
            val deadline = System.nanoTime() + 5_000_000_000L
            while (counter.text.isEmpty() && System.nanoTime() < deadline) {
                main.idleFor(Duration.ofMillis(20))
                Thread.sleep(5)
            }
            main.idleFor(Duration.ofMillis(200))
            test(activity)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun wordmarkHasSpaceOnBothSides() = withHome { activity ->
        val mark = activity.getDrawable(R.drawable.wordmark)!!
        val bitmap = Bitmap.createBitmap(256, 112, Bitmap.Config.ARGB_8888)
        mark.setBounds(0, 0, 256, 112)
        mark.draw(Canvas(bitmap))
        for (y in 0 until bitmap.height) {
            assertEquals(0, Color.alpha(bitmap.getPixel(4, y)))
            assertEquals(0, Color.alpha(bitmap.getPixel(251, y)))
        }
        assertEquals(255, Color.alpha(bitmap.getPixel(242, 33)))
        val banner = activity.getDrawable(R.drawable.tv_banner)!!
        val canvas = Bitmap.createBitmap(320, 180, Bitmap.Config.ARGB_8888)
        banner.setBounds(0, 0, 320, 180)
        banner.draw(Canvas(canvas))
        File("build/reports/ktv-banner.png").apply {
            parentFile?.mkdirs()
            outputStream().use { canvas.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    @Test fun fixedListNeedsNoNetworkOrPersonalSubscription() {
        val assets = RuntimeEnvironment.getApplication().assets
        val fixed = assets.open("stations.txt").bufferedReader().use { Playlist.parse(it.readText()) }
        assertTrue(fixed.size >= 15)
        assertTrue(fixed.map { it.group }.distinct().size >= 6)
        assertTrue(fixed.any { it.routes.size > 1 })
        assertTrue(fixed.all { c -> c.routes.all { it.endsWith(".m3u8") } })
        assets.open("check.mp4").use { assertTrue(it.read() != -1) }
    }

    private fun key(activity: MainActivity, code: Int) {
        activity.window.superDispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        activity.window.superDispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
    }

    private fun settle() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))

    @Test fun holdingHorizontalKeysCannotSkipAColumnOrOpenAMenu() = withHome { activity ->
        fun hold(code: Int) {
            repeat(4) { repeat ->
                activity.window.superDispatchKeyEvent(KeyEvent(0L, 10L * repeat, KeyEvent.ACTION_DOWN, code, repeat))
            }
            activity.window.superDispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
            settle()
        }
        hold(KeyEvent.KEYCODE_DPAD_LEFT)
        assertTrue(activity.findViewById<View>(R.id.categories).hasFocus())
        hold(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertTrue(activity.findViewById<View>(R.id.channels).hasFocus())
        hold(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertTrue(activity.findViewById<View>(R.id.route).hasFocus())
        assertFalse(activity.findViewById<View>(R.id.panel).isShown)
    }

    @Test fun shortcutsStayVisibleAndBackRestoresThePlayingStation() = withHome(
        extra = (1..12).joinToString("\n") { "分组$it,#genre#\n频道$it,http://127.0.0.1:1/$it.m3u8" }
    ) { activity ->
        val screen = activity.findViewById<PlayerView>(R.id.video)
        val channels = activity.findViewById<ListView>(R.id.channels)
        val groups = activity.findViewById<ListView>(R.id.categories)
        val stars = activity.findViewById<View>(R.id.stars)
        val manage = activity.findViewById<View>(R.id.manage)
        val engine = requireNotNull(screen.player)
        repeat(8) { key(activity, KeyEvent.KEYCODE_DPAD_DOWN) }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(230))
        val station = engine.currentMediaItem
        val firstVisible = channels.firstVisiblePosition
        assertTrue(firstVisible in 1..7)
        key(activity, KeyEvent.KEYCODE_DPAD_LEFT)
        settle()
        assertEquals(firstVisible, channels.firstVisiblePosition)
        repeat(9) { key(activity, KeyEvent.KEYCODE_DPAD_DOWN) }
        settle()
        assertTrue(groups.hasFocus() && groups.firstVisiblePosition > 0)
        assertTrue(stars.isShown && manage.isShown)
        key(activity, KeyEvent.KEYCODE_DPAD_LEFT)
        settle()
        assertTrue(stars.hasFocus())
        key(activity, KeyEvent.KEYCODE_DPAD_CENTER)
        settle()
        assertTrue(stars.hasFocus())
        assertEquals(activity.getString(R.string.empty_stars), activity.findViewById<TextView>(R.id.help).text)
        key(activity, KeyEvent.KEYCODE_DPAD_DOWN)
        assertTrue(manage.hasFocus())
        key(activity, KeyEvent.KEYCODE_DPAD_RIGHT)
        settle()
        assertTrue(activity.findViewById<View>(R.id.options).hasFocus())
        activity.onBackPressedDispatcher.onBackPressed()
        settle()
        assertTrue(channels.hasFocus())
        assertEquals(8, channels.selectedItemPosition)
        assertEquals(firstVisible, channels.firstVisiblePosition)
        assertSame(station, engine.currentMediaItem)
        activity.onBackPressedDispatcher.onBackPressed()
        settle()
        assertTrue(activity.findViewById<View>(R.id.continueWatching).hasFocus())
    }

    @Test fun favoritesHaveOneEntryAndRemovingTheLastKeepsTheChannel() = withHome { activity ->
        val channels = activity.findViewById<ListView>(R.id.channels)
        val groups = activity.findViewById<ListView>(R.id.categories)
        val stars = activity.findViewById<View>(R.id.stars)
        val count = groups.count
        key(activity, KeyEvent.KEYCODE_DPAD_UP)
        assertTrue(stars.hasFocus())
        key(activity, KeyEvent.KEYCODE_DPAD_DOWN)
        key(activity, KeyEvent.KEYCODE_DPAD_DOWN)
        settle()
        assertTrue(groups.hasFocus())
        assertEquals(0, groups.selectedItemPosition)
        key(activity, KeyEvent.KEYCODE_DPAD_UP)
        assertTrue(activity.findViewById<View>(R.id.manage).hasFocus())
        activity.onBackPressedDispatcher.onBackPressed()
        settle()
        assertTrue(channels.hasFocus())
        key(activity, KeyEvent.KEYCODE_DPAD_DOWN)
        settle()
        activity.findViewById<View>(R.id.star).performClick()
        assertEquals(count, groups.count)
        key(activity, KeyEvent.KEYCODE_DPAD_LEFT)
        key(activity, KeyEvent.KEYCODE_DPAD_LEFT)
        key(activity, KeyEvent.KEYCODE_DPAD_RIGHT)
        settle()
        assertTrue(stars.isActivated && channels.hasFocus())
        assertEquals(1, channels.count)
        key(activity, KeyEvent.KEYCODE_DPAD_LEFT)
        assertTrue(stars.hasFocus())
        key(activity, KeyEvent.KEYCODE_DPAD_DOWN)
        key(activity, KeyEvent.KEYCODE_DPAD_DOWN)
        settle()
        activity.onBackPressedDispatcher.onBackPressed()
        settle()
        assertEquals(1, channels.count)
        assertTrue(activity.findViewById<TextView>(R.id.channelHeading).text.contains("我的收藏"))
        activity.findViewById<View>(R.id.star).performClick()
        settle()
        assertFalse(stars.isActivated)
        assertEquals(3, channels.count)
        assertEquals(1, channels.selectedItemPosition)
        assertEquals("体育频道", activity.findViewById<TextView>(R.id.title).text)
    }

    @Test fun menuFromFullscreenKeepsThePlayerAndBackReturnsToChannels() = withHome { activity ->
        val screen = activity.findViewById<PlayerView>(R.id.video)
        val channels = activity.findViewById<ListView>(R.id.channels)
        key(activity, KeyEvent.KEYCODE_DPAD_DOWN)
        val title = activity.findViewById<TextView>(R.id.title)
        assertEquals("体育频道", title.text)
        key(activity, KeyEvent.KEYCODE_DPAD_CENTER)
        settle()
        assertFalse(channels.isShown)
        assertEquals("体育频道", title.text)
        val engine = requireNotNull(screen.player)
        val station = engine.currentMediaItem
        key(activity, KeyEvent.KEYCODE_MENU)
        settle()
        assertTrue(activity.findViewById<View>(R.id.options).hasFocus())
        assertEquals("体育频道", title.text)
        assertSame(engine, screen.player)
        assertSame(station, engine.currentMediaItem)
        assertNull(ShadowAlertDialog.getLatestAlertDialog())
        activity.onBackPressedDispatcher.onBackPressed()
        settle()
        assertTrue(channels.hasFocus())
        assertEquals(1, channels.selectedItemPosition)
        key(activity, KeyEvent.KEYCODE_DPAD_RIGHT)
        assertTrue(activity.findViewById<View>(R.id.route).hasFocus())
        activity.onBackPressedDispatcher.onBackPressed()
        settle()
        assertTrue(channels.hasFocus())
        assertFalse(activity.findViewById<View>(R.id.continueWatching).isShown)
    }

    @Test fun returningFromPickerWaitsForExistingSubscriptionBeforeConfirming() {
        val state = Bundle().apply { putString("pendingDocument", "content://test/playlist") }
        withHome(state) { activity ->
            assertTrue(activity.findViewById<TextView>(R.id.heading).text.startsWith("导入本地文件"))
            assertNull(ShadowAlertDialog.getLatestAlertDialog())
            activity.onBackPressedDispatcher.onBackPressed()
            assertEquals(3, activity.findViewById<ListView>(R.id.channels).count)
        }
    }

    @Test fun openingSourceMenuStaysInSameWindowAndPreservesVideo() = withHome { activity ->
        val main = shadowOf(Looper.getMainLooper())
        val video = activity.findViewById<PlayerView>(R.id.video)
        val engine = requireNotNull(video.player)
        val initial = engine.currentMediaItem
        val size = video.width to video.height
        val panel = activity.findViewById<View>(R.id.panel)
        val options = activity.findViewById<ListView>(R.id.options)
        val manage = activity.findViewById<View>(R.id.manage)
        val channels = activity.findViewById<ListView>(R.id.channels)
        assertTrue(size.first > 0 && size.second > 0)
        repeat(4) { i ->
            if (i % 2 == 0) {
                manage.requestFocusFromTouch()
                manage.performClick()
            } else {
                channels.requestFocusFromTouch()
                key(activity, KeyEvent.KEYCODE_MENU)
            }
            main.idleFor(Duration.ofMillis(100))
            assertEquals(View.VISIBLE, panel.visibility)
            assertTrue(options.hasFocus())
            assertEquals(0, options.selectedItemPosition)
            assertNull(ShadowAlertDialog.getLatestAlertDialog())
            assertEquals(size, video.width to video.height)
            assertTrue(video.isShown)
            key(activity, KeyEvent.KEYCODE_DPAD_CENTER)
            main.idleFor(Duration.ofMillis(100))
            assertEquals("频道来源", activity.findViewById<TextView>(R.id.heading).text)
            activity.onBackPressedDispatcher.onBackPressed()
            assertTrue(panel.isShown)
            activity.onBackPressedDispatcher.onBackPressed()
            main.idleFor(Duration.ofMillis(100))
            assertFalse(panel.isShown)
            assertTrue(channels.hasFocus())
            assertSame(engine, video.player)
            assertSame(initial, engine.currentMediaItem)
            assertFalse(activity.isFinishing)
        }
    }

    @Test fun pauseReleasesBeforeStopAndReturningCannotConfirmExitByAccident() = withHome { activity ->
        val view = activity.findViewById<PlayerView>(R.id.video)
        val engine = requireNotNull(view.player)
        activity.onBackPressedDispatcher.onBackPressed()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(80))
        assertTrue(activity.findViewById<View>(R.id.continueWatching).hasFocus())
        key(activity, KeyEvent.KEYCODE_DPAD_RIGHT)
        assertTrue(activity.findViewById<View>(R.id.confirmExit).hasFocus())
        assertSame(engine, view.player)
        controller.pause()
        assertNull(view.player)
        assertFalse(view.keepScreenOn)
        controller.resume()
        assertNotNull(view.player)
        assertNotSame(engine, view.player)
        assertTrue(activity.findViewById<View>(R.id.continueWatching).hasFocus())
        assertFalse(activity.isFinishing)
    }

    @Test fun leftFromFullscreenOpensChannelsThenCategoriesWithoutRetuning() = withHome(
        extra = "江苏卫视,http://127.0.0.1:1/jiangsu.m3u8"
    ) { activity ->
        val main = shadowOf(Looper.getMainLooper())
        val channels = activity.findViewById<ListView>(R.id.channels)
        val categories = activity.findViewById<ListView>(R.id.categories)
        val screen = activity.findViewById<PlayerView>(R.id.video)
        val engine = requireNotNull(screen.player)
        val title = activity.findViewById<TextView>(R.id.title)
        assertTrue(categories.isShown && channels.isShown)
        key(activity, KeyEvent.KEYCODE_DPAD_DOWN)
        main.idleFor(Duration.ofMillis(40))
        key(activity, KeyEvent.KEYCODE_DPAD_CENTER)
        main.idleFor(Duration.ofMillis(50))
        assertFalse(categories.isShown)
        key(activity, KeyEvent.KEYCODE_DPAD_LEFT)
        main.idleFor(Duration.ofMillis(60))
        assertTrue(channels.hasFocus())
        assertEquals(1, channels.selectedItemPosition)
        val initial = engine.currentMediaItem
        key(activity, KeyEvent.KEYCODE_DPAD_LEFT)
        main.idleFor(Duration.ofMillis(50))
        assertTrue(categories.hasFocus())
        key(activity, KeyEvent.KEYCODE_DPAD_DOWN)
        main.idleFor(Duration.ofMillis(180))
        assertEquals(1, channels.count)
        assertEquals("体育频道", title.text)
        assertSame(initial, engine.currentMediaItem)
        key(activity, KeyEvent.KEYCODE_DPAD_RIGHT)
        main.idleFor(Duration.ofMillis(200))
        assertEquals("CCTV-5", title.text)
        assertTrue(channels.hasFocus())
        key(activity, KeyEvent.KEYCODE_DPAD_LEFT)
        key(activity, KeyEvent.KEYCODE_DPAD_DOWN)
        main.idleFor(Duration.ofMillis(60))
        key(activity, KeyEvent.KEYCODE_DPAD_CENTER)
        main.idleFor(Duration.ofMillis(200))
        assertEquals("江苏卫视", title.text)
        assertSame(engine, screen.player)
    }

    @Test fun backCancelsBrowseAndOnlyExplicitExitFinishes() = withHome { activity ->
        val main = shadowOf(Looper.getMainLooper())
        val menu = activity.findViewById<ListView>(R.id.options)
        val channels = activity.findViewById<ListView>(R.id.channels)
        fun back() {
            activity.onBackPressedDispatcher.onBackPressed()
            main.idleFor(Duration.ofMillis(100))
        }
        key(activity, KeyEvent.KEYCODE_DPAD_LEFT)
        key(activity, KeyEvent.KEYCODE_DPAD_DOWN)
        back()
        assertTrue(channels.hasFocus())
        assertEquals(3, channels.count)
        assertFalse(menu.isShown)
        back()
        val stay = activity.findViewById<View>(R.id.continueWatching)
        val confirm = activity.findViewById<View>(R.id.confirmExit)
        assertTrue(stay.isShown && stay.hasFocus())
        assertTrue(channels.isShown)
        assertFalse(menu.isShown)
        assertNull(ShadowAlertDialog.getLatestAlertDialog())
        assertFalse(activity.isFinishing)
        key(activity, KeyEvent.KEYCODE_DPAD_DOWN)
        key(activity, KeyEvent.KEYCODE_DPAD_UP)
        assertTrue(stay.hasFocus())
        assertFalse(channels.requestFocus())
        key(activity, KeyEvent.KEYCODE_DPAD_CENTER)
        main.idleFor(Duration.ofMillis(100))
        assertTrue(channels.hasFocus())
        back()
        key(activity, KeyEvent.KEYCODE_DPAD_RIGHT)
        assertTrue(confirm.hasFocus())
        back()
        assertFalse(activity.isFinishing)
        assertTrue(channels.hasFocus())
        back()
        assertTrue(stay.hasFocus())
        key(activity, KeyEvent.KEYCODE_DPAD_RIGHT)
        main.idleFor(Duration.ofMillis(80))
        assertTrue(confirm.hasFocus())
        key(activity, KeyEvent.KEYCODE_DPAD_CENTER)
        main.idleFor(Duration.ofMillis(80))
        assertTrue(activity.isFinishing)
        assertNull(activity.findViewById<PlayerView>(R.id.video).player)
    }

    @Test fun restoresLegacyFavoritesAndRemovingLastSelectsThePreviousStation() {
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("viewing", Context.MODE_PRIVATE)
        prefs.edit().putString("lastChannel", "stream/CCTV5")
            .putStringSet("stars", setOf("stream/本地新闻", "stream/体育频道", "stream/CCTV5")).apply()
        withHome { activity ->
            val title = activity.findViewById<TextView>(R.id.title)
            val list = activity.findViewById<ListView>(R.id.channels)
            assertEquals("CCTV-5", title.text)
            assertTrue(activity.findViewById<View>(R.id.star).isActivated)
            activity.findViewById<View>(R.id.stars).performClick()
            assertEquals(3, list.count)
            activity.findViewById<View>(R.id.star).performClick()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
            assertEquals("体育频道", title.text)
            assertEquals(1, list.selectedItemPosition)
        }
    }

    @Test fun leavingFullscreenRevealsThePlayingStationBeyondTheOriginalViewport() {
        val extra = (4..15).joinToString("\n") { "本地台$it,http://127.0.0.1:1/$it.m3u8" }
        withHome(extra = extra) { activity ->
            val main = shadowOf(Looper.getMainLooper())
            val list = activity.findViewById<ListView>(R.id.channels)
            assertTrue(list.hasFocus())
            assertEquals(0, list.selectedItemPosition)
            // The first localhost request may already have failed. Enter on the second
            // channel while its tune is pending, so OK cannot be treated as "retry".
            key(activity, KeyEvent.KEYCODE_DPAD_DOWN)
            main.idleFor(Duration.ofMillis(50))
            assertEquals(1, list.selectedItemPosition)
            key(activity, KeyEvent.KEYCODE_DPAD_CENTER)
            main.idleFor(Duration.ofMillis(100))
            assertEquals(View.GONE, list.visibility)
            repeat(9) { key(activity, KeyEvent.KEYCODE_DPAD_DOWN) }
            activity.onBackPressedDispatcher.onBackPressed()
            main.idleFor(Duration.ofMillis(100))
            assertEquals("本地台11", activity.findViewById<TextView>(R.id.title).text)
            assertEquals(10, list.selectedItemPosition)
            assertTrue(list.hasFocus())
            assertTrue(10 in list.firstVisiblePosition..list.lastVisiblePosition)
        }
    }

    @Test fun autoPreviewDebouncesAndUsesTheSamePlayerInFullscreen() = withHome { activity ->
        val main = shadowOf(Looper.getMainLooper())
        val list = activity.findViewById<ListView>(R.id.channels)
        list.requestFocusFromTouch()
        val screen = activity.findViewById<PlayerView>(R.id.video)
        val engine = requireNotNull(screen.player)
        val title = activity.findViewById<TextView>(R.id.title)
        fun address() = engine.currentMediaItem?.localConfiguration?.uri?.lastPathSegment
        assertEquals("本地新闻", title.text)
        assertEquals("one.m3u8", address())
        key(activity, KeyEvent.KEYCODE_DPAD_DOWN)
        assertEquals("体育频道", title.text)
        main.idleFor(Duration.ofMillis(75))
        assertEquals("one.m3u8", address())
        key(activity, KeyEvent.KEYCODE_DPAD_DOWN)
        main.idleFor(Duration.ofMillis(180))
        assertEquals("three.m3u8", address())
        key(activity, KeyEvent.KEYCODE_DPAD_UP)
        main.idleFor(Duration.ofMillis(180))
        assertEquals("two.m3u8", address())
        key(activity, KeyEvent.KEYCODE_DPAD_CENTER)
        main.idleFor(Duration.ofMillis(100))
        assertSame(engine, screen.player)
        assertEquals(View.GONE, list.visibility)
        key(activity, KeyEvent.KEYCODE_DPAD_RIGHT)
        assertEquals("backup.m3u8", address())
        key(activity, KeyEvent.KEYCODE_DPAD_DOWN)
        main.idleFor(Duration.ofMillis(180))
        activity.onBackPressedDispatcher.onBackPressed()
        main.idleFor(Duration.ofMillis(120))
        assertSame(engine, screen.player)
        assertEquals(View.VISIBLE, list.visibility)
        assertEquals("CCTV-5", title.text)
        assertEquals("three.m3u8", address())
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test fun canFavoriteWithoutLaunchingAnotherActivity() = withHome { activity ->
        val main = shadowOf(Looper.getMainLooper())
        val list = activity.findViewById<ListView>(R.id.channels)
        list.requestFocusFromTouch()
        key(activity, KeyEvent.KEYCODE_DPAD_DOWN)
        main.idleFor(Duration.ofMillis(170))
        key(activity, KeyEvent.KEYCODE_DPAD_RIGHT)
        assertTrue(activity.findViewById<View>(R.id.route).hasFocus())
        key(activity, KeyEvent.KEYCODE_DPAD_RIGHT)
        assertTrue(activity.findViewById<View>(R.id.star).hasFocus())
        key(activity, KeyEvent.KEYCODE_DPAD_CENTER)
        main.idleFor(Duration.ofMillis(100))
        assertTrue(activity.findViewById<View>(R.id.star).isActivated)
        activity.findViewById<View>(R.id.stars).performClick()
        main.idleFor(Duration.ofMillis(100))
        assertEquals(1, list.count)
        assertEquals("体育频道", activity.findViewById<TextView>(R.id.title).text)
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test fun interruptedSessionCannotAutoplayAfterNavigationOrResume() {
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("viewing", Context.MODE_PRIVATE)
        prefs.edit().putBoolean("playerActive", true).apply()
        withHome(Bundle().apply { putBoolean("full", true) }) { activity ->
            val video = activity.findViewById<PlayerView>(R.id.video)
            val channels = activity.findViewById<ListView>(R.id.channels)
            assertNull(video.player)
            assertTrue(channels.isShown)
            assertTrue(activity.findViewById<TextView>(R.id.message).text.contains("未正常结束"))
            key(activity, KeyEvent.KEYCODE_DPAD_DOWN)
            settle()
            assertEquals(1, channels.selectedItemPosition)
            key(activity, KeyEvent.KEYCODE_MENU)
            settle()
            assertTrue(activity.findViewById<View>(R.id.panel).isShown)
            activity.onBackPressedDispatcher.onBackPressed()
            controller.pause().resume()
            settle()
            assertNull(video.player)
            assertFalse(video.keepScreenOn)
            key(activity, KeyEvent.KEYCODE_DPAD_CENTER)
            settle()
            assertNotNull(video.player)
            assertFalse(channels.isShown)
            assertTrue(prefs.getBoolean("playerActive", false))
        }
        assertFalse(prefs.getBoolean("playerActive", false))
    }

    @Test fun playbackPreferencesKeepTheSamePlayerUntilTheNextForeground() = withHome { activity ->
        val prefs = activity.getSharedPreferences("viewing", Context.MODE_PRIVATE)
        val video = activity.findViewById<PlayerView>(R.id.video)
        val engine = requireNotNull(video.player)
        fun press(vararg codes: Int) = codes.forEach { key(activity, it); settle() }
        val ok = KeyEvent.KEYCODE_DPAD_CENTER
        val down = KeyEvent.KEYCODE_DPAD_DOWN
        press(KeyEvent.KEYCODE_MENU, down, ok, ok, down, ok)
        assertSame(engine, video.player)
        assertTrue(engine.trackSelectionParameters.forceHighestSupportedBitrate)
        press(down, ok, down, ok)
        assertEquals("IPTV", prefs.getString("routeMode", null))
        press(down, ok, down, ok)
        assertTrue(prefs.getBoolean("browseFirst", false))
        assertNull(ShadowAlertDialog.getLatestAlertDialog())
        repeat(2) { activity.onBackPressedDispatcher.onBackPressed(); settle() }
        controller.pause().resume()
        settle()
        assertNull(video.player)
        press(down)
        assertNull(video.player)
        press(ok)
        assertTrue(requireNotNull(video.player).trackSelectionParameters.forceHighestSupportedBitrate)
    }

    @Test fun localSampleInBrowseModeDoesNotRestartLivePlayback() {
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("viewing", Context.MODE_PRIVATE)
        prefs.edit().putBoolean("browseFirst", true).apply()
        withHome { activity ->
            val video = activity.findViewById<PlayerView>(R.id.video)
            key(activity, KeyEvent.KEYCODE_MENU)
            settle()
            val options = activity.findViewById<ListView>(R.id.options)
            val sample = (0 until options.count).first { options.getItemAtPosition(it) == "播放本地测试片" }
            options.performItemClick(null, sample, sample.toLong())
            settle()
            assertEquals("asset", video.player?.currentMediaItem?.localConfiguration?.uri?.scheme)
            activity.onBackPressedDispatcher.onBackPressed()
            settle()
            assertNull(video.player)
            assertFalse(prefs.getBoolean("playerActive", false))
        }
    }

    @Test fun guideShortcutAndBackKeepStationAndPlayer() = withHome { activity ->
        val engine = requireNotNull(activity.findViewById<PlayerView>(R.id.video).player)
        val station = engine.currentMediaItem
        val guide = activity.findViewById<View>(R.id.guide)
        val panel = activity.findViewById<View>(R.id.panel)
        key(activity, KeyEvent.KEYCODE_DPAD_RIGHT)
        key(activity, KeyEvent.KEYCODE_DPAD_UP)
        settle()
        assertTrue(guide.hasFocus())
        key(activity, KeyEvent.KEYCODE_DPAD_CENTER)
        settle()
        assertTrue(panel.isShown)
        assertTrue(activity.findViewById<TextView>(R.id.heading).text.contains("暂无节目单"))
        activity.onBackPressedDispatcher.onBackPressed()
        settle()
        assertTrue(activity.findViewById<View>(R.id.channels).hasFocus())
        key(activity, KeyEvent.KEYCODE_GUIDE)
        settle()
        assertTrue(panel.isShown)
        assertSame(engine, activity.findViewById<PlayerView>(R.id.video).player)
        assertSame(station, engine.currentMediaItem)
        assertNull(ShadowAlertDialog.getLatestAlertDialog())
    }

    @Test fun browsingRecentAndClearingItPreserveTheSelectedStation() {
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("viewing", Context.MODE_PRIVATE)
        prefs.edit().putBoolean("browseFirst", true)
            .putString("recentChannels", """["stream/体育频道","stream/CCTV-5"]""").apply()
        withHome { activity ->
            val channels = activity.findViewById<ListView>(R.id.channels)
            val groups = activity.findViewById<ListView>(R.id.categories)
            val recent = (0 until groups.count).first {
                (groups.getItemAtPosition(it) as dev.ktv.data.ChannelGroup).key == dev.ktv.data.ChannelGroup.RECENT
            }
            groups.performItemClick(null, recent, recent.toLong())
            settle()
            assertEquals(2, channels.count)
            assertEquals("体育频道", activity.findViewById<TextView>(R.id.title).text)
            fun choose(label: String) {
                val options = activity.findViewById<ListView>(R.id.options)
                val row = (0 until options.count).first { options.getItemAtPosition(it) == label }
                options.performItemClick(null, row, row.toLong())
                settle()
            }
            key(activity, KeyEvent.KEYCODE_MENU)
            settle()
            choose("节目单、台标与最近观看")
            choose("清空最近观看")
            choose("取消")
            assertTrue(prefs.contains("recentChannels"))
            choose("清空最近观看")
            choose("清空")
            assertFalse(prefs.contains("recentChannels"))
            assertEquals(3, channels.count)
            assertTrue(channels.hasFocus())
            assertEquals("体育频道", activity.findViewById<TextView>(R.id.title).text)
            assertNull(activity.findViewById<PlayerView>(R.id.video).player)
        }
    }

    @Test fun compatibilityStopsPlaybackUntilConfirmedAndRestoresSavedQuality() = withHome { activity ->
        val prefs = activity.getSharedPreferences("viewing", Context.MODE_PRIVATE)
        prefs.edit().putBoolean("highBitrate", true).apply()
        val video = activity.findViewById<PlayerView>(R.id.video)
        fun choose(label: String) {
            val rows = activity.findViewById<ListView>(R.id.options)
            val row = (0 until rows.count).first { rows.getItemAtPosition(it).toString().startsWith(label) }
            rows.performItemClick(null, row, row.toLong())
            settle()
        }
        key(activity, KeyEvent.KEYCODE_MENU)
        settle()
        choose("播放设置")
        choose("投影兼容模式")
        choose("开启")
        assertNull(video.player)
        assertFalse(prefs.contains("playerActive"))
        assertTrue(prefs.getBoolean("compatible", false))
        assertTrue(prefs.getBoolean("highBitrate", false))
        repeat(2) { activity.onBackPressedDispatcher.onBackPressed(); settle() }
        key(activity, KeyEvent.KEYCODE_DPAD_DOWN)
        settle()
        assertNull(video.player)
        key(activity, KeyEvent.KEYCODE_DPAD_CENTER)
        settle()
        assertFalse(requireNotNull(video.player).trackSelectionParameters.forceHighestSupportedBitrate)
        controller.pause().resume()
        settle()
        assertNull(video.player)
        assertTrue(activity.findViewById<View>(R.id.channels).isShown)
        key(activity, KeyEvent.KEYCODE_MENU)
        settle()
        choose("播放设置")
        choose("投影兼容模式")
        choose("关闭")
        assertTrue(dev.ktv.player.RouteHistory(activity).preferQuality)
        assertNull(video.player)
    }

    @Test fun subscriptionManagerDoesNotExposePrivatePathOrDeleteOnCancel() {
        val app = RuntimeEnvironment.getApplication()
        File(app.filesDir, "playlist-1.cache").writeText(
            "${System.currentTimeMillis()}\nhttps://example.org/private?token=secret\n新增,http://localhost/new")
        withHome { activity ->
            val rows = activity.findViewById<ListView>(R.id.options)
            fun choose(label: String) {
                val row = (0 until rows.count).first { rows.getItemAtPosition(it).toString().contains(label) }
                rows.performItemClick(null, row, row.toLong())
                settle()
            }
            key(activity, KeyEvent.KEYCODE_MENU)
            settle()
            choose("我的订阅  ·")
            assertTrue(rows.getItemAtPosition(1).toString().contains("example.org"))
            assertFalse(rows.getItemAtPosition(1).toString().contains("secret"))
            choose("example.org")
            choose("删除这一份")
            assertEquals("取消", rows.selectedItem)
            choose("取消")
            choose("停用这一份")
            assertEquals(3, activity.findViewById<ListView>(R.id.channels).count)
            assertTrue(File(app.filesDir, "playlist-1.cache").isFile)
            assertTrue(app.getSharedPreferences("viewing", Context.MODE_PRIVATE).getBoolean("disabledFeed/1", false))
        }
    }

    @Test fun playableGroupOnlyUsesSuccessfulCurrentRoutes() {
        val app = RuntimeEnvironment.getApplication()
        val history = dev.ktv.player.RouteHistory(app)
        history.record("http://127.0.0.1:1/two.m3u8", dev.ktv.player.Outcome.TIMEOUT)
        history.record("http://127.0.0.1:1/backup.m3u8", dev.ktv.player.Outcome.STABLE)
        history.record("http://127.0.0.1:1/one.m3u8", dev.ktv.player.Outcome.OUTPUT)
        app.getSharedPreferences("viewing", Context.MODE_PRIVATE).edit().putBoolean("browseFirst", true).apply()
        withHome { activity ->
            val groups = activity.findViewById<ListView>(R.id.categories)
            val rows = (0 until groups.count).map { groups.getItemAtPosition(it) as dev.ktv.data.ChannelGroup }
            val index = rows.indexOfFirst { it.key == dev.ktv.data.ChannelGroup.PLAYABLE }
            assertEquals("体育频道", rows[index].items.single().name)
            groups.performItemClick(null, index, index.toLong())
            settle()
            assertEquals(1, activity.findViewById<ListView>(R.id.channels).count)
            assertNull(activity.findViewById<PlayerView>(R.id.video).player)
        }
    }

    @Test fun sortingKeepsPlayerButHidingCurrentStopsAndRestoresFocus() = withHome { activity ->
        val player = activity.findViewById<PlayerView>(R.id.video)
        val before = requireNotNull(player.player)
        val rows = activity.findViewById<ListView>(R.id.options)
        val list = activity.findViewById<ListView>(R.id.channels)
        fun choose(prefix: String) {
            val i = (0 until rows.count).first { rows.getItemAtPosition(it).toString().startsWith(prefix) }
            rows.performItemClick(null, i, i.toLong())
            settle()
        }
        key(activity, KeyEvent.KEYCODE_MENU)
        settle()
        choose("频道管理")
        choose("下移")
        assertSame(before, player.player)
        assertTrue(rows.hasFocus())
        choose("隐藏频道")
        assertEquals(2, list.count)
        assertNull(player.player)
        assertTrue(list.hasFocus())
        key(activity, KeyEvent.KEYCODE_MENU)
        settle()
        choose("频道管理")
        choose("恢复隐藏频道")
        choose("恢复全部")
        assertEquals(3, list.count)
        assertNull(player.player)
    }
}
