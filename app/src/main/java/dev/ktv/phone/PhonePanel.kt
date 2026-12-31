package dev.ktv.phone

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import androidx.core.view.isVisible
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import dev.ktv.databinding.HomeBinding
import dev.ktv.ui.SidePanel
import java.util.concurrent.Executors

internal class PhonePanel(
    ui: HomeBinding, private val menu: SidePanel, private val back: () -> Unit,
    private val api: SettingsApi
) {
    private val panel = ui.panel
    private val app = ui.root.context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private var session: PhoneServer? = null
    var active = false
        private set
    private var generation = 0
    private val expire = Runnable { if (active) back() }
    private val checkSession = object : Runnable {
        override fun run() {
            val server = session ?: return
            if (runCatching { PhoneServer.localAddress(app) }.getOrNull() != server.address) back()
            else main.postDelayed(this, 2000L)
        }
    }

    fun show() {
        menu.show("手机扫码配置  ·  正在连接局域网…", listOf("关闭手机配置"),
            back = back, onLeave = ::stop) { back() }
        active = true
        val opening = ++generation
        main.postDelayed(expire, PhoneServer.LIFETIME)
        worker.execute {
            var pending: PhoneServer? = null
            val bitmap = runCatching {
                val address = requireNotNull(PhoneServer.localAddress(app))
                val html = app.assets.open("phone.html").use { it.readBytes() }
                val server = PhoneServer(address, html) { data ->
                    check(generation == opening && active && PhoneServer.localAddress(app) == address)
                    api.handle(data)
                }
                pending = server
                server.start()
                qr(server.link)
            }.getOrNull()
            val server = pending
            main.post {
                if (generation != opening || bitmap == null || server == null) {
                    server?.close()
                    if (generation == opening) menu.updateTitle("请连接家庭 Wi-Fi 或有线局域网后重试")
                    return@post
                }
                session = server
                menu.updateTitle("手机扫码配置  ·  同一家庭网络\n仅限可信网络，10 分钟或离开此页后关闭")
                panel.qr.setImageBitmap(bitmap)
                panel.qr.isVisible = true
                panel.pairing.text = app.getString(dev.ktv.R.string.pairing_info, server.origin, server.pin)
                panel.pairing.isVisible = true
                main.post(checkSession)
            }
        }
    }

    private fun stop() {
        generation++
        active = false
        main.removeCallbacks(expire)
        main.removeCallbacks(checkSession)
        session?.close()
        session = null
        panel.qr.setImageDrawable(null)
        panel.qr.isVisible = false
        panel.pairing.text = ""
        panel.pairing.isVisible = false
    }

    companion object {
        private val worker = Executors.newSingleThreadExecutor()
        fun qr(link: String): Bitmap {
            val size = 480
            val matrix = QRCodeWriter().encode(link, BarcodeFormat.QR_CODE, size, size)
            val pixels = IntArray(size * size) { if (matrix[it % size, it / size]) Color.BLACK else Color.WHITE }
            return Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888)
        }
    }
}
