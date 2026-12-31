package dev.ktv

import android.content.Context
import dev.ktv.data.*
import dev.ktv.phone.SettingsApi
import dev.ktv.player.RouteHistory
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LineupTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val prefs get() = app.getSharedPreferences("viewing", Context.MODE_PRIVATE)
    private val rows = Playlist.parse("央视,#genre#\nCCTV1,http://local/secret\nCCTV5,http://local/b\nCCTV6,http://local/c")
    private val ids = rows.map { it.id }
    private val layout = Lineup(ids.reversed(), setOf(ids[1]), mapOf("常看" to ids))

    @Test fun groupsFavoritesAndOrderOnlyUseVisibleChannels() {
        val visible = layout.arrange(rows)
        val result = ChannelGroup.build(visible, ids.toSet(), emptyList(), ids, custom = layout.groups, ordered = true)
        assertEquals(listOf("all", "custom/常看", "cctv", "recent", "favorites"), result.map { it.key })
        for (g in result) {
            assertEquals(if (g.key == "recent") visible.reversed() else visible, g.items)
        }
        assertEquals(rows.reversed(), layout.arrange(rows, true))
        assertEquals(layout, Lineup.parse(layout.toJson()))
    }

    @Test fun settingsRoundTripExcludesCredentialsAndHistory() {
        prefs.edit().putString("xmltv", "https://example.org/secret").putString("lastChannel", "private")
            .putBoolean("compatible", true).putBoolean("stationLogos", false).apply()
        val before = Profile.current(prefs).copy(lineup = layout, hours = 3, stars = ids.toSet())
        val backup = before.json().toString()
        assertFalse(backup.contains("secret"))
        assertFalse(backup.contains("private"))
        Profile.parse(JSONObject(backup)).save(prefs)
        assertEquals(before, Profile.current(prefs))
        assertEquals("https://example.org/secret", prefs.getString("xmltv", null))
    }

    @Test fun rejectInvalidBackupBeforeChangingAnySetting() {
        val profile = Profile.current(prefs)
        val invalid = listOf(profile.json().put("hours", 23), profile.json().put("format", "future"),
            profile.json().put("routeMode", "none"), profile.json().put("stars", JSONArray().put("other")),
            profile.json().put("layout", layout.toJson().put("groups", JSONArray().put(JSONObject()
                .put("name", " ").put("ids", JSONArray())))))
        invalid.forEach { assertTrue(runCatching { Profile.parse(it).save(prefs) }.isFailure) }
        assertEquals(profile, Profile.current(prefs))
    }

    @Test fun phoneSavesOnlyValidVersionsAndRefusesLastChannelHidden() {
        val source = Sources(app, {}, {})
        try {
            val api = SettingsApi(prefs, source, RouteHistory(app), { rows }, { it.save(prefs) })
            val state = api.handle(JSONObject().put("action", "state"))
            assertFalse(state.toString().contains("secret"))
            val profile = Profile.current(prefs).copy(lineup = layout)
            val change = JSONObject().put("action", "save").put("version", state.getInt("version"))
            assertTrue(api.handle(change.put("profile", profile.copy(lineup = layout.copy(hidden = ids.toSet())).json())).has("error"))
            assertFalse(api.handle(change.put("profile", profile.json())).has("error"))
            assertTrue(api.handle(change).has("error"))
            assertEquals(profile, Profile.current(prefs))
        } finally { source.close() }
    }
}
