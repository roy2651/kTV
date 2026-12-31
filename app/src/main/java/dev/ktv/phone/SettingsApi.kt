package dev.ktv.phone

import android.content.SharedPreferences
import androidx.core.net.toUri
import dev.ktv.data.Channel
import dev.ktv.data.Playlist
import dev.ktv.data.Profile
import dev.ktv.data.Sources
import dev.ktv.player.RouteHistory
import org.json.JSONArray
import org.json.JSONObject

/** Operations run on the UI thread. Only return display data, never a playlist or a stream URL. */
internal class SettingsApi(
    private val prefs: SharedPreferences,
    private val sources: Sources,
    private val history: RouteHistory,
    private val channels: () -> List<Channel>,
    private val save: (Profile) -> Unit
) {
    private var version = 0
    private var notice = ""

    fun handle(request: JSONObject): JSONObject {
        val action = request.getString("action")
        if (action == "ping") return JSONObject().put("version", version)
        if (action == "state") return state()
        if (sources.busy) return error("正在保存订阅，请稍后再试")
        if (request.getInt("version") != version) return error("其他页面刚修改过设置，请刷新后再试")
        val slot = request.optInt("slot", -1)
        val existing = sources.subscriptions[slot]
        notice = ""
        when (action) {
            "save" -> {
                val profile = Profile.parse(request.getJSONObject("profile"))
                if (profile.json().toString().toByteArray().size > 2 * 1024 * 1024)
                    return error("配置超过 2 MB，请减少排序或分类条目")
                if (channels().all { it.id in profile.lineup.hidden }) return error("请至少保留一个可见频道")
                save(profile)
                notice = "已保存到电视"
            }
            "add", "replace" -> {
                val target = if (action == "add") sources.freeSlot ?: return error("订阅已满，请选择替换")
                    else slot.also { require(existing != null) }
                val url = request.optString("url").trim()
                if (url.isNotEmpty()) {
                    if (url.length > 4096 || !Playlist.isHttpUrl(url)) return error("请输入有效的 HTTP 或 HTTPS 网址")
                    if (sources.subscriptions.any { it.key != target && it.value.url == url })
                        return error("这份订阅已存在")
                    sources.edit(target, ::finished) { fetch(url) }
                } else {
                    val body = request.get("text") as String
                    require(body.isNotBlank())
                    sources.edit(target, ::finished) { importText(body) }
                }
            }
            "delete" -> {
                require(existing != null)
                sources.edit(slot, ::finished) { clear() }
            }
            "toggle" -> {
                require(existing != null)
                sources.setEnabled(slot, request.get("enable") as Boolean)
            }
            "refresh" -> {
                require(sources.canUpdate)
                sources.refresh(manual = true)
                notice = "已请求更新，可稍后刷新进度"
            }
            "clear" -> {
                val row = channels().first { it.id == request.getString("id") }
                history.clearNetworkFailures(row)
                notice = "已清除网络失败记录，保留解码隔离"
            }
            else -> return error("未知操作")
        }
        version++
        return state()
    }

    private fun finished(ok: Boolean) {
        notice = if (ok) "订阅已保存" else "订阅保存失败，原清单已保留"
    }

    private fun error(message: String) = JSONObject().put("error", message)

    private fun state(): JSONObject {
        val profile = Profile.current(prefs)
        val rows = JSONArray()
        for (channel in channels()) {
            rows.put(JSONObject().put("id", channel.id).put("name", channel.name).put("group", channel.group)
                .put("count", channel.routes.size).put("suspect", history.suspect(channel)))
        }
        val subs = JSONArray()
        for ((i, item) in sources.subscriptions) {
            val host = if (item.url.isEmpty()) "本地文件" else item.url.toUri().host
            subs.put(JSONObject().put("slot", i).put("name", host).put("count", item.channels.size)
                .put("status", sources.state(i)).put("enabled", sources.enabled(i)))
        }
        return JSONObject().put("channels", rows).put("profile", profile.json()).put("version", version)
            .put("subscriptions", subs).put("mode", sources.mode.label).put("canUpdate", sources.canUpdate)
            .put("providers", JSONArray(sources.providers.indices.map(sources::providerState)))
            .put("busy", sources.busy).put("notice", notice)
    }
}
