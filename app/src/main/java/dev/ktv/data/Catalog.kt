package dev.ktv.data

import java.net.URI
import java.util.Locale

/** Only the bundled community feed is filtered. Personal subscriptions may use LAN addresses. */
object Catalog {
    val mirrors = listOf(
        "https://live.zbds.top/tv/iptv4.txt",
        "https://raw.githubusercontent.com/vbskycn/iptv/master/tv/iptv4.txt",
    )
    private val groups = setOf("央视", "卫视", "地方", "体育", "新闻", "儿童", "纪录", "数字")
    private val cctv = Regex("""^CCTV[ -]?(\d{1,2})(\+|PLUS)?$""", RegexOption.IGNORE_CASE)

    fun key(name: String): String {
        val match = cctv.matchEntire(name) ?: return name
        return "CCTV-" + match.groupValues[1] + if (match.groupValues[2].isEmpty()) "" else "+"
    }

    /** Normalize preferences written by versions which used the original display name as ID. */
    fun canonicalId(id: String): String =
        if (id.startsWith("stream/")) "stream/${key(id.removePrefix("stream/"))}" else id

    private val nationalGroups = setOf("央视", "央视台", "央视频道", "卫视", "卫视台", "卫视频道")

    fun national(channel: Channel): Boolean =
        channel.name.startsWith("CCTV", ignoreCase = true) || channel.name.contains("卫视") ||
            channel.group in nationalGroups

    // Keep the order of the viewer's personal list, then promote national channels from both feeds.
    fun home(personal: List<Channel>, vararg feeds: List<Channel>): List<Channel> {
        val preferred = personal.mapTo(hashSetOf()) { it.id }
        return merge(personal, *feeds).sortedBy {
            when {
                it.id in preferred -> 0
                national(it) -> 1
                it.group == "地方" -> 3
                else -> 2
            }
        }
    }

    fun online(text: String): List<Channel> {
        val channels = Playlist.parse(text).mapNotNull { channel ->
            val group = channel.group.removeSuffix("频道")
            if (group !in groups || channel.name.contains("支持作者")) return@mapNotNull null
            val routes = channel.routes.filter { address ->
                val uri = URI(address)
                val host = uri.host.lowercase(Locale.ROOT)
                uri.path.endsWith(".m3u8", ignoreCase = true) &&
                    host.contains('.') && host.last().isLetter() &&
                    !host.endsWith(".local") && !host.endsWith(".localhost") && !host.endsWith(".lan")
            }
            if (routes.isEmpty()) null else channel.copy(name = key(channel.name), group = group, routes = routes)
        }
        // Reject placeholders, promotional clips and partially generated lists.
        require(channels.map { it.name }.distinct().size >= 3)
        return channels
    }

    fun merge(vararg sources: List<Channel>): List<Channel> {
        val first = linkedMapOf<String, Channel>()
        val routes = mutableMapOf<String, LinkedHashSet<String>>()
        for (source in sources) for (channel in source) {
            val key = key(channel.name)
            first.getOrPut(key) { channel }
            routes.getOrPut(key) { linkedSetOf() }.addAll(channel.routes)
        }
        return first.map { (key, channel) -> channel.copy(routes = routes.getValue(key).toList()) }
    }
}
