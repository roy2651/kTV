package dev.ktv.data

import java.net.URI
import java.util.Locale

/** Only the bundled community feed is filtered. Personal subscriptions may use LAN addresses. */
object Catalog {
    private const val INDEX = "https://raw.githubusercontent.com/roy2651/kTV/channel-index/"
    val mirrors = listOf(
        "https://live.zbds.top/tv/iptv4.txt",
        "https://raw.githubusercontent.com/vbskycn/iptv/master/tv/iptv4.txt",
        INDEX + "community.txt",
    )
    val directory = listOf(
        INDEX + "directory.txt",
        "https://raw.githubusercontent.com/iptv-org/iptv/master/streams/cn.m3u",
    )
    private val excludedDomains = setOf("local", "localhost", "lan", "internal", "arpa", "home")
    private val groups = setOf("央视", "卫视", "地方", "体育", "新闻", "儿童", "纪录", "数字")
    private val plainNumber = Regex("""^(?:CCTV|央视|中央)[ -]?([０-９]{1,2})""", RegexOption.IGNORE_CASE)
    private val cctv = Regex("""^(?:CCTV|中央|央视)[ \-－]?0?(\d{1,2})(\+|＋|PLUS)?(?:[ -]?(?:综合|财经|综艺|中文国际|体育赛事|体育|电影|国防军事|电视剧|纪录|科教|戏曲|社会与法|新闻|少儿|音乐|奥林匹克|农业农村))?$""", RegexOption.IGNORE_CASE)
    private val suffix = Regex("""(?:\s*[\[（(]?(?:高清|超清|标清|高清版|HD|FHD|1080[pi]|720p|576i|2160p|Not 24/7)[\]）)]?)+$""", RegexOption.IGNORE_CASE)
    private val aliases = mapOf(
        "BRTV 北京卫视" to "北京卫视", "BTV北京卫视" to "北京卫视", "上海东方卫视" to "东方卫视",
        "Anhui TV" to "安徽卫视", "Zhejiang TV International" to "浙江国际",
        "Dragon TV International" to "东方卫视国际", "Xizang TV Chinese" to "西藏卫视",
        "Xinjiang TV 1" to "新疆卫视", "Foshan News TV" to "佛山新闻",
        "Harbin Comprehensive News Channel" to "哈尔滨新闻综合", "Hunan Economy Channel" to "湖南经视",
        "Jiangxi City Channel" to "江西都市", "Jiangxi Children's Channel" to "江西少儿",
        "Jiangxi Movie Channel" to "江西影视", "Jiangxi Economy & Life Channel" to "江西经济生活",
        "Jilin City Channel" to "吉林都市", "Jilin Movie Channel" to "吉林影视",
        "Jilin Rural Channel" to "吉林乡村", "Jilin Lifestyle Channel" to "吉林生活",
        "餘姚姚江文化" to "余姚姚江文化", "新昌新聞綜合" to "新昌新闻综合",
        "蕭山生活頻道" to "萧山生活", "江苏 Ⅰ 连云港综合" to "连云港综合",
        "江苏 Ⅰ 连云港公共" to "连云港公共", "浙江 Ⅰ 绍兴综合" to "绍兴综合",
        "Guizhou TV" to "贵州卫视", "Hebei TV" to "河北卫视", "Hunan TV" to "湖南卫视",
        "Qinghai TV" to "青海卫视", "Nei Monggol TV" to "内蒙古卫视", "Shenzhen Satellite TV" to "深圳卫视",
        "Jiangsu Public & News Channel" to "江苏公共新闻", "CGTN Documentary" to "CGTN纪录",
        "CCTV-4 Europe" to "CCTV-4 欧洲", "CCTV-4 Asia" to "CCTV-4",
        "CGTN Spanish" to "CGTN西语", "Dongguan Comprehensive News Channel" to "东莞新闻综合",
        "Guangzhou TV" to "广州综合", "CCTV4K" to "CCTV-4K", "CCTV8K" to "CCTV-8K"
    )

    fun key(name: String): String {
        if (name.length > 160) return name
        val clean = name.trim().replace(suffix, "").trim().ifBlank { name }.replace(plainNumber) { match ->
            "CCTV-" + match.groupValues[1].map { it - '０' }.joinToString("")
        }
        aliases[clean]?.let { return it }
        val match = cctv.matchEntire(clean)
        if (match != null) {
            val number = match.groupValues[1].toInt()
            if (number in 1..17) {
                val plus = match.groupValues[2].isNotEmpty() || number == 5 && clean.endsWith("体育赛事")
                return "CCTV-$number" + if (plus) "+" else ""
            }
        }
        // Keep regional variants and dedicated UHD channels distinct.
        return if (clean.endsWith("卫视") || clean.startsWith("CGTN") || clean.startsWith("CCTV-") ||
            name.endsWith("p)") || name.endsWith("[Not 24/7]")) clean else name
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

    fun online(text: String, secondary: Boolean = false): List<Channel> {
        val channels = Playlist.parse(text).mapNotNull { channel ->
            val name = key(channel.name)
            val group = when {
                !secondary -> channel.group.removeSuffix("频道")
                name.startsWith("CCTV") || name.startsWith("CGTN") -> "央视"
                name.contains("卫视") -> "卫视"
                else -> "地方"
            }
            if (group !in groups || channel.name.contains("支持作者") || channel.name.contains("[Geo-blocked]")) return@mapNotNull null
            val routes = channel.routes.filter { address ->
                val uri = URI(address)
                val host = uri.host.lowercase(Locale.ROOT)
                uri.path.endsWith(".m3u8", ignoreCase = true) &&
                    host.contains('.') && host.last().isLetter() &&
                    host.substringAfterLast('.') !in excludedDomains
            }
            if (routes.isEmpty()) null else channel.copy(name = name, group = group, routes = routes)
        }
        // Reject placeholders, promotional clips and partially generated lists.
        require(channels.map { it.name }.distinct().size >= 3)
        return channels
    }

    fun merge(vararg sources: List<Channel>): List<Channel> {
        val first = linkedMapOf<String, Channel>()
        val routes = mutableMapOf<String, LinkedHashSet<String>>()
        for (source in sources) for (channel in source) {
            val key = channel.id
            if (first.size >= Lineup.MAX_CHANNELS && key !in first) continue
            first.getOrPut(key) { channel }
            routes.getOrPut(key) { linkedSetOf() }.addAll(channel.routes)
        }
        return first.map { (key, channel) -> channel.copy(routes = routes.getValue(key).toList()) }
    }
}
