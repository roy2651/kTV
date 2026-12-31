package dev.ktv.data

import java.net.URI
import java.util.Locale

data class Channel(val name: String, val group: String, val routes: List<String>, val hls: Boolean = false,
    val guideId: String? = null, val guideName: String? = null) {
    init { require(routes.isNotEmpty()) }
    val id = Catalog.canonicalId("stream/$name")
    val multicastOnly = routes.all { it.startsWith("rtp://") || it.startsWith("udp://") }
}

object Playlist {
    private val tvgId = Regex("""\btvg-id\s*=\s*"([^"]{1,160})"""", RegexOption.IGNORE_CASE)
    private val tvgName = Regex("""\btvg-name\s*=\s*"([^"]{1,160})"""", RegexOption.IGNORE_CASE)
    private val groupTitle = Regex("""\bgroup-title\s*=\s*"([^"]*)"""", RegexOption.IGNORE_CASE)

    private val groupAddress = Regex("""(?:rtp|udp)://239[.](\d{1,3})[.](\d{1,3})[.](\d{1,3}):(\d{1,5})""")

    fun isMulticast(text: String): Boolean {
        val parts = groupAddress.matchEntire(text)?.groupValues ?: return false
        return (1..3).all { parts[it].toInt() <= 255 && parts[it].toInt().toString() == parts[it] } &&
            parts[4].toInt() in 1..65535
    }

    fun isHttpUrl(text: String): Boolean = runCatching {
        val uri = URI(text)
        uri.scheme?.lowercase(Locale.ROOT) in setOf("http", "https") &&
            !uri.host.isNullOrBlank() && uri.userInfo == null && uri.port in -1..65535
    }.getOrDefault(false)

    // An error response or incomplete HLS header must not replace a cached channel list.
    private fun hasMedia(input: String, sourceUrl: String): Boolean {
        val base = URI(sourceUrl)
        val lines = input.lineSequence().map(String::trim).filter(String::isNotEmpty).iterator()
        if (!lines.hasNext() || !lines.next().equals("#EXTM3U", true)) return false
        var expectUri = false
        for (line in lines) {
            when {
                line.startsWith("#EXT-X-STREAM-INF:", true) -> expectUri = true
                line.startsWith("#EXTINF:", true) ->
                    expectUri = (line.substringAfter(':').substringBefore(',').toDoubleOrNull() ?: 0.0) > 0
                line.startsWith('#') -> continue
                expectUri -> {
                    val target = runCatching { base.resolve(line) }.getOrNull()
                    if (target != null && isHttpUrl(target.toString())) return true
                    expectUri = false
                }
            }
        }
        return false
    }

    // A media manifest describes one channel. Never show segments or bitrate variants as stations.
    fun parse(text: String, sourceUrl: String? = null, multicast: Boolean = false): List<Channel> {
        val input = text.removePrefix("\uFEFF")
        if (input.trimStart().startsWith("<")) return emptyList()
        if (input.lineSequence().any { it.trimStart().startsWith("#EXT-X-", true) }) {
            if (sourceUrl == null || !isHttpUrl(sourceUrl) || !hasMedia(input, sourceUrl)) return emptyList()
            return listOf(Channel(URI(sourceUrl).host, "HLS", listOf(sourceUrl), hls = true))
        }

        val routes = linkedMapOf<String, LinkedHashSet<String>>()
        val groups = mutableMapOf<String, String>()
        val metadata = mutableMapOf<String, Pair<String?, String?>>()
        fun add(name: String, group: String, address: String, header: String? = null) {
            if (name.isBlank() || name.length > 120 || name.any { it.isISOControl() } ||
                address.length > 8192) return
            val route = when {
                isHttpUrl(address) -> address
                multicast -> address.replaceFirst("://@", "://").takeIf(::isMulticast) ?: return
                else -> return
            }
            // A long legacy list should remain usable up to the limit, not disappear on upgrade.
            if (routes.size >= Lineup.MAX_CHANNELS && name !in routes) return
            val urls = routes.getOrPut(name) { linkedSetOf() }
            if (urls.size < 64) urls.add(route)
            if (header != null && name !in metadata) {
                metadata[name] = tvgId.find(header)?.groupValues?.get(1) to tvgName.find(header)?.groupValues?.get(1)
            }
            groups.getOrPut(name) { group.take(48).ifBlank { "直播" } }
        }
        var txtGroup = ""
        var pending: Triple<String, String, String>? = null
        input.lineSequence().map(String::trim).filter(String::isNotEmpty).forEach { line ->
            if (line.length > 16384) {
                pending = null
                return@forEach
            }
            when {
                line.startsWith("#EXTINF:", true) -> {
                    var quoted = false
                    val split = line.indexOfFirst { c ->
                        if (c == '"') quoted = !quoted
                        !quoted && c == ','
                    }
                    val group = groupTitle.find(line)?.groupValues?.get(1).orEmpty()
                    pending = if (split == -1) null else Triple(line.substring(split + 1).trim(), group, line.substring(0, split))
                }
                line.startsWith('#') -> Unit
                pending != null -> {
                    pending?.let { (name, group, header) -> add(name, group, line, header) }
                    pending = null
                }
                line.startsWith("http", ignoreCase = true) && isHttpUrl(line) -> add(URI(line).host, "直播", line)
                line.contains(',') -> {
                    val name = line.substringBefore(',').trim()
                    val address = line.substringAfter(',').trim()
                    if (address.equals("#genre#", true)) txtGroup = name
                    else add(name, txtGroup, address)
                }
            }
        }
        return routes.map { (name, urls) ->
            Channel(name, groups.getValue(name), urls.toList(), guideId = metadata[name]?.first,
                guideName = metadata[name]?.second)
        }
    }
}
