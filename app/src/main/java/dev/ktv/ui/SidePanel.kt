package dev.ktv.ui

import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.ArrayAdapter
import androidx.core.view.isVisible
import dev.ktv.R
import dev.ktv.databinding.HomeBinding

/** Browse settings inside the existing column. Never add a window above the video surface. */
class SidePanel(private val home: HomeBinding, private val onClose: () -> Unit) {
    private val panel = home.panel
    private val options = panel.options
    private val context = home.root.context
    private var parentMenu: (() -> Unit)? = null
    private var leave: (() -> Unit)? = null
    val visible get() = panel.root.isVisible

    init {
        options.setOnKeyListener { _, key, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (key) {
                KeyEvent.KEYCODE_MENU -> { if (event.repeatCount == 0) close(); true }
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> true
                KeyEvent.KEYCODE_DPAD_UP -> options.selectedItemPosition == 0 && !panel.address.isVisible
                KeyEvent.KEYCODE_DPAD_DOWN -> options.selectedItemPosition == options.count - 1
                else -> false
            }
        }
        panel.address.setOnEditorActionListener { _, action, _ ->
            if (action != EditorInfo.IME_ACTION_DONE) false else {
                hideKeyboard()
                options.requestFocusFromTouch()
                options.setSelection(0)
                true
            }
        }
    }

    private fun hideKeyboard() {
        if (panel.address.isShown) {
            context.getSystemService(InputMethodManager::class.java)
                ?.hideSoftInputFromWindow(panel.address.windowToken, 0)
        }
    }

    fun updateTitle(text: String) {
        panel.heading.text = text
    }

    fun show(
        title: String, labels: List<String>, selected: Int = 0,
        back: (() -> Unit)? = null, address: String? = null,
        onLeave: (() -> Unit)? = null, choose: (Int) -> Unit
    ) {
        leave?.invoke()
        leave = onLeave
        if (!visible) {
            home.browser.visibility = View.INVISIBLE
            home.help.setText(R.string.panel_help)
        }
        parentMenu = back
        panel.heading.text = title
        if (address == null) hideKeyboard()
        panel.address.isVisible = address != null
        panel.address.setText(address)
        panel.root.isVisible = true
        options.adapter = ArrayAdapter(context, R.layout.side_option, labels)
        options.setOnItemClickListener { _, _, index, _ -> choose(index) }
        if (address != null) {
            panel.address.requestFocusFromTouch()
            panel.address.selectAll()
        } else {
            options.requestFocusFromTouch()
            options.setSelection(selected.coerceIn(0, labels.lastIndex))
        }
    }

    fun back() {
        parentMenu?.invoke() ?: close()
    }

    fun close() {
        if (!visible) return
        leave?.invoke()
        leave = null
        parentMenu = null
        options.onItemClickListener = null
        hideKeyboard()
        panel.address.text.clear()
        panel.root.isVisible = false
        home.browser.isVisible = true
        onClose()
    }
}
