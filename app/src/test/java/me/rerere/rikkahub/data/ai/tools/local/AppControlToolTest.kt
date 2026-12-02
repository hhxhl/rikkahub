package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppControlToolTest {
    @Test
    fun `launch requires only a nonblank string target`() {
        assertEquals("日历", parseAppLaunchTarget(Json.parseToJsonElement("""{"target":" 日历 "}""")))
        assertEquals("example.weather", parseAppLaunchTarget(Json.parseToJsonElement("""{"target":"example.weather"}""")))
        for (invalid in listOf(
            """{"action":"camera","target":"weather"}""",
            """{"action":"open_app","target":"日历"}""",
            """{"action":"camera"}""",
            """{"target":""}""",
            """{"target":null}""",
            """{"target":42}""",
            """{}""",
        )) {
            assertTrue(invalid, runCatching { parseAppLaunchTarget(Json.parseToJsonElement(invalid)) }.isFailure)
        }
    }

    @Test
    fun `suggestions exclude hidden and unrelated apps even if hidden names match exactly`() {
        val hidden = AppLookupCandidate("天气", "天气", "example.weather", false)
        val related = AppLookupCandidate("天气预报", "天气预报", "example.forecast", true)
        val other = AppLookupCandidate("相册", "相册", "example.photos", true)
        assertEquals(listOf(related), relatedAppCandidates("天气", listOf(other, related, hidden)))
        assertEquals(emptyList<AppLookupCandidate>(), relatedAppCandidates("天气", listOf(hidden)))
        assertEquals(emptyList<AppLookupCandidate>(), relatedAppCandidates("example.weather", listOf(hidden)))
        assertEquals(emptyList<AppLookupCandidate>(), relatedAppCandidates("音乐", listOf(other, hidden)))
    }

    @Test
    fun `suggestions match application labels and deduplicate packages`() {
        val first = AppLookupCandidate("Forecast", "Weather", "example.weather", true)
        val alias = first.copy(name = "Weather")
        val matches = relatedAppCandidates("weather", listOf(first, alias))
        assertEquals(1, matches.size)
        assertEquals("example.weather", matches.single().packageName)
    }
    @Test
    fun `exact matching uses both labels but never fuzzy names`() {
        val calendar = AppLookupCandidate("Etar", "日历", "ws.xsoh.etar", true)
        val weather = AppLookupCandidate("天气", "Weather", "example.weather", true)
        val apps = listOf(calendar, weather)
        assertEquals(listOf(calendar.packageName), exactAppPackages("日历", apps))
        assertEquals(listOf(calendar.packageName), exactAppPackages("etar", apps))
        assertEquals(listOf(weather.packageName), exactAppPackages("Weather", apps))
        assertEquals(emptyList<String>(), exactAppPackages("Calendar", apps))
        assertEquals(emptyList<String>(), exactAppPackages("weath", apps))
        assertEquals(emptyList<String>(), exactAppPackages("日历", listOf(calendar.copy(launchable = false))))
    }

    @Test
    fun `package match takes precedence and conflicting labels remain ambiguous`() {
        val first = AppLookupCandidate("日历", "Etar", "ws.xsoh.etar", true)
        val alias = first.copy(name = "Calendar")
        val second = AppLookupCandidate("Calendar", "日历", "example.calendar", true)
        val misleadingLabel = AppLookupCandidate("ws.xsoh.etar", "Other", "example.other", true)
        val apps = listOf(first, alias, second, misleadingLabel)
        assertEquals(listOf(first.packageName), exactAppPackages("ws.xsoh.etar", apps))
        assertEquals(listOf(first.packageName, second.packageName), exactAppPackages("日历", apps))
        assertEquals(listOf(first.packageName), exactAppPackages("日历", listOf(first, alias)))
        assertEquals(emptyList<String>(), exactAppPackages("ws.xsoh.etar", listOf(first.copy(launchable = false))))
    }
    @Test
    fun `reuse checks actual package and preserves success without a new request`() {
        val original = UIMessagePart.Tool("old", "app_control", """{"target":"设置"}""", listOf(
            UIMessagePart.Text("""{"success":true,"status":"requested","target":"设置","package":"com.android.settings"}""")
        ))
        val result = priorAppLaunchResult("com.android.settings", "com.android.settings", listOf(original))!!
        val json = Json.parseToJsonElement((result.single() as UIMessagePart.Text).text).jsonObject
        assertEquals("true", json["success"]!!.jsonPrimitive.content)
        assertEquals("true", json["client_repeat_success"]!!.jsonPrimitive.content)
        assertEquals("requested", json["status"]!!.jsonPrimitive.content)
        assertEquals("com.android.settings", json["package"]!!.jsonPrimitive.content)
        assertEquals(null, priorAppLaunchResult("日历", "ws.xsoh.etar", listOf(original)))
        assertEquals(null, priorAppLaunchResult("设置", "com.android.settings", emptyList()))
        val failed = original.copy(output = listOf(UIMessagePart.Text("""{"success":false,"error":"failed","status":"requested","package":"com.android.settings"}""")))
        assertEquals(null, priorAppLaunchResult("设置", "com.android.settings", listOf(failed)))
    }
}
