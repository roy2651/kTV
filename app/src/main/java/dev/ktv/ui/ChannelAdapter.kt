package dev.ktv.ui

import android.graphics.drawable.GradientDrawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import dev.ktv.R
import dev.ktv.data.Channel
import dev.ktv.data.Guide
import dev.ktv.databinding.ChannelBinding

internal class ChannelAdapter : BaseAdapter() {
    var logos: ChannelLogos? = null
    var guide = Guide()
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
        row.number.text = parent.context.getString(R.string.channel_number, position + 1)
        row.name.text = if (entry.id in stars) "★  ${entry.name}" else entry.name
        updateDetails(row, position)
        paint(row, position)
        return row.root
    }

    fun updateDetails(row: ChannelBinding, position: Int) {
        val entry = items.getOrNull(position) ?: return
        logos?.bind(row.logo, entry)
        val title = guide.current(entry, System.currentTimeMillis())?.title ?: entry.group
        row.group.text = if (entry.multicastOnly) "组播  ·  $title" else title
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
            current -> 0xffc1fc62
            else -> 0xff8293ae
        }.toInt())
    }
}
