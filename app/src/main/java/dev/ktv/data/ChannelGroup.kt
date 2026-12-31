package dev.ktv.data

data class ChannelGroup(val key: String, val name: String, val items: List<Channel>) {
    companion object {
        const val ALL = "all"
        const val FAVORITES = "favorites"
        const val RECENT = "recent"
        const val PLAYABLE = "playable"
        const val TELECOM = "telecom"

        private val number = Regex("""^CCTV[- ]?(\d{1,2})(?!\d)""", RegexOption.IGNORE_CASE)
        private val central = setOf("央视", "央视频道", "央视台")
        private val satellite = setOf("卫视", "卫视频道", "卫视台")

        fun build(channels: List<Channel>, stars: Set<String>, telecom: List<Channel>,
                  recent: List<String> = emptyList(), playable: List<Channel> = emptyList(),
                  custom: Map<String, List<String>> = emptyMap(), ordered: Boolean = false) = buildList {
            fun section(id: String, name: String, rows: List<Channel>) {
                if (rows.isNotEmpty()) add(ChannelGroup(id, name, rows))
            }
            section(ALL, "全部频道", channels)
            for ((name, ids) in custom) {
                val members = ids.toHashSet()
                section("custom/$name", name, channels.filter { it.id in members })
            }
            val national = channels.filter {
                it.group in central || it.name.startsWith("CCTV", true)
            }
            section("cctv", "央视", if (ordered) national else national.sortedWith(compareBy({ number.find(it.name)?.groupValues?.get(1)?.toIntOrNull() ?: 100 },
                { it.name.length })))
            section("satellite", "卫视", channels.filter { it.group in satellite || it.name.contains("卫视") })
            // Only the bundled groups, without any same-named internet fallbacks.
            section(TELECOM, "江苏电信", telecom)
            if (recent.isNotEmpty()) {
                val byId = channels.associateBy { it.id }
                section(RECENT, "最近观看", recent.mapNotNull(byId::get))
            }
            section(PLAYABLE, "近期可播", playable)
            section(FAVORITES, "我的收藏", channels.filter { it.id in stars })
            channels.groupBy(Channel::group).forEach { (name, rows) ->
                if (name !in central && name !in satellite) section("group/$name", name, rows)
            }
        }
    }
}
