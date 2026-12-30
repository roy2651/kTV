package dev.ktv

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.content.Context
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
import java.io.File
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh-rCN-w960dp-h540dp-land-television-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HomeTest {
    private fun withHome(test: (MainActivity) -> Unit) {
        // Keep tests independent of public streams. The invalid local endpoint never leaves the device.
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("viewing", Context.MODE_PRIVATE).edit().putString("mode", "PERSONAL").apply()
        File(app.filesDir, "playlist.cache").writeText(
            "123\n\n新闻,#genre#\n本地新闻,http://127.0.0.1:1/one.m3u8\n" +
                "体育,#genre#\n体育频道,http://127.0.0.1:1/two.m3u8\n" +
                "体育频道,http://127.0.0.1:1/backup.m3u8\nCCTV-5,http://127.0.0.1:1/three.m3u8"
        )
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup().visible().windowFocusChanged(true)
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
}
