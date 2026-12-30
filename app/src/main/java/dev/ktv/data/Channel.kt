package dev.ktv.data

import java.net.URI
import java.util.Locale

data class Channel(val name: String, val group: String, val routes: List<String>, val hls: Boolean = false) {
    init { require(routes.isNotEmpty()) }
    val id = "stream/$name"
}

object Playlist {
    private val groupTitle = Regex("""\bgroup-title\s*=\s*"([^"]*)"""", RegexOption.IGNORE_CASE)

    fun isHttpUrl(text: String): Boolean = runCatching {
        val uri = URI(text)
        uri.scheme?.lowercase(Locale.ROOT) in setOf("http", "https") &&
            !uri.host.isNullOrBlank() && uri.userInfo == null && uri.port in -1..65535
    }.getOrDefault(false)

    // A media manifest describes one channel. Never show segments or bitrate variants as stations.
    fun parse(text: String, sourceUrl: String? = null): List<Channel> {
        val input = text.removePrefix("\uFEFF")
        if (input.trimStart().startsWith("<")) return emptyList()
        if (input.lineSequence().any { it.trimStart().startsWith("#EXT-X-", true) }) {
            if (sourceUrl == null || !isHttpUrl(sourceUrl)) return emptyList()
            return listOf(Channel(URI(sourceUrl).host, "HLS", listOf(sourceUrl), hls = true))
        }

        val routes = linkedMapOf<String, LinkedHashSet<String>>()
        val groups = mutableMapOf<String, String>()
        fun add(name: String, group: String, address: String) {
            if (name.isBlank() || name.length > 120 || !isHttpUrl(address)) return
            routes.getOrPut(name) { linkedSetOf() }.add(address)
            groups.getOrPut(name) { group.take(48).ifBlank { "直播" } }
        }
        var txtGroup = ""
        var pending: Pair<String, String>? = null
        input.lineSequence().map(String::trim).filter(String::isNotEmpty).forEach { line ->
            when {
                line.startsWith("#EXTINF:", true) -> {
                    var quoted = false
                    val split = line.indexOfFirst { c ->
                        if (c == '"') quoted = !quoted
                        !quoted && c == ','
                    }
                    val group = groupTitle.find(line)?.groupValues?.get(1).orEmpty()
                    pending = if (split == -1) null else line.substring(split + 1).trim() to group
                }
                line.startsWith('#') -> Unit
                pending != null -> {
                    pending?.let { (name, group) -> add(name, group, line) }
                    pending = null
                }
                line.contains(',') -> {
                    val name = line.substringBefore(',').trim()
                    val address = line.substringAfter(',').trim()
                    if (address.equals("#genre#", true)) txtGroup = name
                    else add(name, txtGroup, address)
                }
                isHttpUrl(line) -> add(URI(line).host, "直播", line)
            }
        }
        return routes.map { (name, urls) -> Channel(name, groups.getValue(name), urls.toList()) }
    }
}
