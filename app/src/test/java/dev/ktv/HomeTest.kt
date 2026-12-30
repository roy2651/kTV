package dev.ktv

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.content.Intent
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.widget.ListView
import android.widget.TextView
import dev.ktv.player.PlayerActivity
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
    private fun capture(activity: MainActivity, name: String) {
        val root = activity.window.decorView
        val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(bitmap))
        File("build/reports/$name.png").apply {
            parentFile?.mkdirs()
            outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    private fun withHome(test: (MainActivity) -> Unit) {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup().visible().windowFocusChanged(true)
        try {
            val activity = controller.get()
            val main = shadowOf(Looper.getMainLooper())
            val counter = activity.findViewById<TextView>(R.id.counter)
            val deadline = System.nanoTime() + 5_000_000_000L
            while (counter.text.contains(activity.getString(R.string.updating)) && System.nanoTime() < deadline) {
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

    @Test fun sampleOpensInMedia3AndReleasesOnStop() {
        val intent = Intent(RuntimeEnvironment.getApplication(), PlayerActivity::class.java)
            .putExtra(PlayerActivity.EXTRA_SAMPLE, true)
        val controller = Robolectric.buildActivity(PlayerActivity::class.java, intent).setup()
        try {
            val owner = controller.get()
            val content = owner.findViewById<android.view.ViewGroup>(android.R.id.content)
            val surface = (content.getChildAt(0) as android.view.ViewGroup).getChildAt(0)
                as androidx.media3.ui.PlayerView
            assertEquals("asset:///check.mp4", surface.player?.currentMediaItem?.localConfiguration?.uri.toString())
            controller.pause().stop()
            assertNull(surface.player)
        } finally {
            controller.destroy()
        }
    }

    @Test fun noSourceLaunchOffersOfflinePlayback() = withHome { activity ->
        activity.findViewById<View>(R.id.add_url).requestFocusFromTouch()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.setup).visibility)
        capture(activity, "ktv-setup")
        activity.findViewById<View>(R.id.play).performClick()
        val launch = shadowOf(activity).nextStartedActivity
        assertEquals(PlayerActivity::class.java.name, launch.component?.className)
        assertTrue(launch.getBooleanExtra(PlayerActivity.EXTRA_SAMPLE, false))
        activity.assets.open("check.mp4").use { assertTrue(it.read() != -1) }
    }

    @Test fun tvLaunchFocusNavigationFavoriteAndNativeIntent() {
        val files = RuntimeEnvironment.getApplication().filesDir
        File(files, "playlist.cache").writeText(
            "123\n\n体育,#genre#\nCCTV-5,https://example.org/5.m3u8\n" +
                "CCTV-5+,https://example.org/plus.m3u8\nCCTV-16,https://example.org/16.m3u8\n" +
                "综合,#genre#\nCCTV-1,https://example.org/1.m3u8\n" +
                "新闻,#genre#\nCCTV-13,https://example.org/13.m3u8\n纪录,#genre#\nCCTV-9,https://example.org/9.m3u8"
        )
        withHome { activity ->
            val main = shadowOf(Looper.getMainLooper())
            fun key(code: Int) {
                activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
                activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
                main.idleFor(Duration.ofMillis(150))
            }
            val list = activity.findViewById<ListView>(R.id.channels)
            list.requestFocusFromTouch()
            val title = activity.findViewById<TextView>(R.id.title)
            main.idleFor(Duration.ofMillis(200))
            assertTrue(list.hasFocus())
            assertEquals("CCTV-5", title.text)
            capture(activity, "ktv-home")
            key(KeyEvent.KEYCODE_DPAD_DOWN)
            assertEquals("CCTV-5+", title.text)
            key(KeyEvent.KEYCODE_DPAD_RIGHT)
            assertTrue(activity.findViewById<View>(R.id.play).hasFocus())
            key(KeyEvent.KEYCODE_DPAD_RIGHT)
            assertTrue(activity.findViewById<View>(R.id.star).hasFocus())
            key(KeyEvent.KEYCODE_DPAD_CENTER)
            assertTrue(activity.findViewById<View>(R.id.star).isActivated)
            activity.findViewById<View>(R.id.stars).performClick()
            main.idleFor(Duration.ofMillis(100))
            assertEquals(1, list.count)
            key(KeyEvent.KEYCODE_DPAD_CENTER)
            val launch = shadowOf(activity).nextStartedActivity
            assertEquals(PlayerActivity::class.java.name, launch.component?.className)
            assertTrue(launch.getBooleanExtra(PlayerActivity.EXTRA_STARS_ONLY, false))
            assertEquals("stream/CCTV-5+", launch.getStringExtra(PlayerActivity.EXTRA_ID))
            assertNull(launch.data)
        }
    }
}
