package dev.ktv.ui

import android.graphics.drawable.GradientDrawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import dev.ktv.data.Channel
import dev.ktv.databinding.ChannelBinding

class ChannelAdapter : BaseAdapter() {
    var items: List<Channel> = emptyList()
    var stars = setOf<String>()
    var highlighted = 0
    var focused = false

    override fun getCount() = items.size
    override fun getItem(position: Int) = items[position]
    override fun getItemId(position: Int) = position.toLong()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val row = convertView?.let { ChannelBinding.bind(it) }
            ?: ChannelBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        val entry = items[position]
        row.number.text = if (entry.id in stars) "★" else (position + 1).toString().padStart(2, '0')
        row.name.text = entry.name
        row.group.text = if (entry.multicastOnly) "组播" else entry.group
        paint(row, position)
        return row.root
    }

    fun paint(row: ChannelBinding, position: Int) {
        val current = position == highlighted
        val lit = current && focused
        val color = when {
            lit -> 0xffc1fc62
            current -> 0xff23364a
            else -> 0xff151f2e
        }
        row.root.background = GradientDrawable().apply {
            setColor(color.toInt())
            cornerRadius = row.root.resources.displayMetrics.density * 9
        }
        row.name.setTextColor((if (lit) 0xff101c13 else 0xfff0f5fc).toInt())
        row.group.setTextColor((if (lit) 0xff293e20 else 0xffbcc8d8).toInt())
        row.number.setTextColor(when {
            lit -> 0xff344c26
            row.number.text == "★" || current -> 0xffc1fc62
            else -> 0xff8293ae
        }.toInt())
    }
}
