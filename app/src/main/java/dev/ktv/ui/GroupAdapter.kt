package dev.ktv.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import dev.ktv.R
import dev.ktv.data.ChannelGroup
import dev.ktv.databinding.CategoryBinding

class GroupAdapter : BaseAdapter() {
    var items = emptyList<ChannelGroup>()
    var active = ChannelGroup.ALL
    override fun getCount() = items.size
    override fun getItem(position: Int) = items[position]
    override fun getItemId(position: Int) = position.toLong()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val row = convertView?.let { CategoryBinding.bind(it) }
            ?: CategoryBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        val group = items[position]
        row.label.text = group.name
        row.total.text = parent.context.getString(R.string.group_count, group.items.size)
        row.root.isActivated = group.key == active
        return row.root
    }
}
