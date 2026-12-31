package dev.ktv.data

import android.content.SharedPreferences
import androidx.core.content.edit
import org.json.JSONArray

internal class RecentlyWatched(private val prefs: SharedPreferences) {
    var ids = runCatching {
        val list = JSONArray(prefs.getString("recentChannels", "[]"))
        List(minOf(20, list.length())) { Catalog.canonicalId(list.getString(it)) }.distinct()
    }.getOrDefault(emptyList())
        private set

    fun watched(channel: Channel) {
        if (ids.firstOrNull() == channel.id) return
        ids = (listOf(channel.id) + (ids - channel.id)).take(20)
        prefs.edit { putString("recentChannels", JSONArray(ids).toString()) }
    }

    fun clear() {
        ids = emptyList()
        prefs.edit { remove("recentChannels") }
    }
}
