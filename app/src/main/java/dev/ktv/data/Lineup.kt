package dev.ktv.data

import android.content.SharedPreferences
import androidx.core.content.edit
import org.json.JSONArray
import org.json.JSONObject

/** Stable channel IDs only. No playlist URLs, guide credentials or viewing history. */
internal data class Lineup(
    val order: List<String> = emptyList(),
    val hidden: Set<String> = emptySet(),
    val groups: Map<String, List<String>> = emptyMap()
) {
    private val rank = order.withIndex().associate { it.value to it.index }

    fun arrange(rows: List<Channel>, showHidden: Boolean = false): List<Channel> {
        val visible = if (showHidden || hidden.isEmpty()) rows else rows.filterNot { it.id in hidden }
        return if (order.isEmpty()) visible else visible.sortedBy { rank[it.id] ?: Int.MAX_VALUE }
    }

    fun toJson() = JSONObject().put("order", JSONArray(order)).put("hidden", JSONArray(hidden))
        .put("groups", JSONArray().also { out ->
            for ((name, ids) in groups) out.put(JSONObject().put("name", name).put("ids", JSONArray(ids)))
        })

    companion object {
        const val KEY = "channelLayout"
        const val MAX_CHANNELS = 10000
        const val MAX_GROUPS = 32
        fun load(prefs: SharedPreferences) = runCatching {
            parse(JSONObject(prefs.getString(KEY, null) ?: return Lineup()))
        }.getOrDefault(Lineup())

        fun ids(array: JSONArray): List<String> {
            require(array.length() <= MAX_CHANNELS)
            return List(array.length()) { n ->
                val id = array.get(n) as String
                require(id.startsWith("stream/") && id.length in 8..160 && id.none { it.isISOControl() })
                Catalog.canonicalId(id)
            }.distinct()
        }

        fun validGroup(name: String) = name.isNotBlank() && name.length <= 20 &&
            name.none { it.isISOControl() }

        fun parse(data: JSONObject): Lineup {
            val groups = linkedMapOf<String, List<String>>()
            val list = data.getJSONArray("groups")
            require(list.length() <= MAX_GROUPS)
            var total = 0
            for (i in 0 until list.length()) {
                val group = list.getJSONObject(i)
                val name = (group.get("name") as String).trim()
                require(validGroup(name) && name !in groups)
                val members = ids(group.getJSONArray("ids"))
                total += members.size
                require(total <= 20_000)
                groups[name] = members
            }
            return Lineup(ids(data.getJSONArray("order")), ids(data.getJSONArray("hidden")).toSet(), groups)
        }
    }
}

internal data class Profile(
    val lineup: Lineup,
    val stars: Set<String>,
    val hours: Int,
    val flags: Map<String, Boolean>,
    val routeMode: String
) {
    fun json() = JSONObject().put("format", "ktv-settings-1").put("layout", lineup.toJson())
        .put("stars", JSONArray(stars)).put("hours", hours).put("flags", JSONObject(flags))
        .put("routeMode", routeMode)

    fun save(prefs: SharedPreferences) {
        val encoded = lineup.toJson().toString()
        prefs.edit {
            putString(Lineup.KEY, encoded)
            putStringSet("stars", stars)
            putInt("updateHours", hours)
            putString("routeMode", routeMode)
            flags.forEach { (key, value) -> putBoolean(key, value) }
        }
    }

    companion object {
        private val defaults = mapOf("provider0" to true, "provider1" to true, "compatible" to false,
            "browseFirst" to false, "highBitrate" to false, "stationLogos" to true, "guideEnabled" to true)
        fun current(prefs: SharedPreferences) = Profile(Lineup.load(prefs),
            prefs.getStringSet("stars", emptySet()).orEmpty().mapTo(linkedSetOf(), Catalog::canonicalId),
            prefs.getInt("updateHours", 6), defaults.mapValues { prefs.getBoolean(it.key, it.value) },
            prefs.getString("routeMode", null) ?: "AUTO")

        fun parse(data: JSONObject): Profile {
            require(data.getString("format") == "ktv-settings-1")
            val hours = data.get("hours") as Int
            val mode = data.get("routeMode") as String
            require(hours in Sources.HOURS && mode in setOf("AUTO", "IPTV", "INTERNET"))
            val flags = data.getJSONObject("flags")
            return Profile(Lineup.parse(data.getJSONObject("layout")), Lineup.ids(data.getJSONArray("stars")).toSet(),
                hours, defaults.mapValues { flags.get(it.key) as Boolean }, mode)
        }
    }
}
