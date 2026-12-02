package me.rerere.locallm.litert

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiteRtToolOutputTest {
    @Test
    fun `search result retains real citation and URL without bulky metadata`() {
        val original = """{"retrievedAt":"2026-11-15T23:00:00Z","answer":"Answer","items":[{"id":"abc123","index":1,"title":"Android Developers","url":"https://developer.android.com/","publishedDate":"2026-11-15","text":"${"x".repeat(600)}","highlights":["${"h".repeat(200)}","useful"],"extra":"discard"}],"images":["https://example.invalid/unused.png"]}"""
        val compact = compactLocalToolOutput("search_web", original)
        val parsed = Json.parseToJsonElement(compact).jsonObject
        assertFalse("retrievedAt" in parsed)
        assertFalse("images" in parsed)
        val item = parsed["items"]!!.jsonArray.single().jsonObject
        assertEquals("abc123", item["id"]!!.jsonPrimitive.content)
        assertEquals("https://developer.android.com/", item["url"]!!.jsonPrimitive.content)
        assertEquals(280, item["text"]!!.jsonPrimitive.content.length)
        assertFalse("extra" in item)
        assertTrue(compact.length < original.length)
    }

    @Test
    fun `compact search caps local results but leaves other tool outputs alone`() {
        val original = """{"items":[${(1..7).joinToString(",") { """{"id":"id$it","url":"https://source$it.invalid","title":"$it","text":"body"}""" }}]}"""
        val compact = compactLocalToolOutput("search_web", original)
        assertEquals(3, Json.parseToJsonElement(compact).jsonObject["items"]!!.jsonArray.size)
        assertEquals(original, compactLocalToolOutput("get_time_info", original))
    }

    @Test
    fun `generic tool output respects UTF8 budget without corrupting emoji`() {
        val raw = "中文😀".repeat(1000)
        val output = compactLocalToolOutput("scrape_web", raw, 512)
        assertTrue(output.toByteArray(Charsets.UTF_8).size <= 512)
        assertTrue(output.endsWith("[Tool output shortened for local context]"))
        assertEquals("中", utf8Prefix("中文😀", 4))
    }

    @Test
    fun `search budget preserves valid JSON`() {
        val original = """{"items":[{"id":"abc","url":"https://example.org","title":"Title","text":"${"x".repeat(500)}"}]}"""
        val output = compactLocalToolOutput("search_web", original, 180)
        assertTrue(output.toByteArray(Charsets.UTF_8).size <= 180)
        Json.parseToJsonElement(output).jsonObject
    }

    @Test
    fun `later tool batches never change the earlier output allowance`() {
        val first = "litert-one-tool-0"
        val second = "litert-one-tool-1"
        val later = "litert-two-tool-0"
        val initial = listOf(first, second)
        val expanded = initial + later
        assertEquals(878, stableToolOutputByteLimit(1756, first, initial))
        assertEquals(878, stableToolOutputByteLimit(1756, first, expanded))
        assertEquals(1756, stableToolOutputByteLimit(1756, later, expanded))
        val original = """{"success":true,"event_id":123,"title":"${"中文😀".repeat(500)}"}"""
        assertEquals(compactLocalToolOutput("calendar", original, stableToolOutputByteLimit(1756, first, initial)),
            compactLocalToolOutput("calendar", original, stableToolOutputByteLimit(1756, first, expanded)))
    }

    @Test
    fun `calendar write preserves status and IDs and stays valid JSON`() {
        val raw = """{"success":true,"action":"create","event_id":123,"calendar_id":456,"title":"${"中文😀".repeat(500)}"}"""
        val out = compactLocalToolOutput("calendar", raw, 180)
        val parsed = Json.parseToJsonElement(out).jsonObject
        assertTrue(out.toByteArray(Charsets.UTF_8).size <= 180)
        assertEquals("true", parsed["success"]!!.jsonPrimitive.content)
        assertEquals("123", parsed["event_id"]!!.jsonPrimitive.content)
        assertEquals("456", parsed["calendar_id"]!!.jsonPrimitive.content)
        assertEquals("true", parsed["truncated"]!!.jsonPrimitive.content)
    }

    @Test
    fun `task query truncates records without invalid JSON`() {
        val raw = """{"action":"query","read_only":true,"count":20,"tasks":[${(1..20).joinToString(",") { """{"task_id":$it,"title":"${"x".repeat(120)}"}""" }}]}"""
        val out = compactLocalToolOutput("task", raw, 300)
        val result = Json.parseToJsonElement(out).jsonObject
        assertTrue(out.toByteArray(Charsets.UTF_8).size <= 300)
        assertEquals("true", result["truncated"]!!.jsonPrimitive.content)
        assertEquals("20", result["count"]!!.jsonPrimitive.content)
        assertTrue(result["tasks"]!!.jsonArray.size < 20)
        assertEquals("1", result["tasks"]!!.jsonArray.first().jsonObject["task_id"]!!.jsonPrimitive.content)
    }

    @Test
    fun `search error is not converted into a successful empty search`() {
        val raw = """{"success":false,"error":"NETWORK_ERROR","message":"${"x".repeat(500)}"}"""
        val out = compactLocalToolOutput("search_web", raw, 160)
        val result = Json.parseToJsonElement(out).jsonObject
        assertEquals("false", result["success"]!!.jsonPrimitive.content)
        assertEquals("NETWORK_ERROR", result["error"]!!.jsonPrimitive.content)
    }

    @Test
    fun `non object JSON search result stays valid under budget`() {
        val raw = """[{"id":"abc","text":"${"x".repeat(1000)}"}]"""
        val out = compactLocalToolOutput("search_web", raw, 160)
        assertTrue(out.toByteArray(Charsets.UTF_8).size <= 160)
        val parsed = Json.parseToJsonElement(out).jsonObject
        assertEquals("true", parsed["truncated"]!!.jsonPrimitive.content)
        assertEquals("abc", parsed["items"]!!.jsonArray.first().jsonObject["id"]!!.jsonPrimitive.content)
    }

    @Test
    fun `malformed search output is safely bounded`() {
        val raw = "invalid".repeat(900)
        assertEquals(500, compactLocalToolOutput("search_web", raw).length)
    }
    @Test
    fun `app lookup retains complete candidates and correction guidance when compacted`() {
        val first = """{"name":"日历","package":"ws.xsoh.etar","launchable":true}"""
        val second = """{"name":"其他日历","package":"example.calendar.other","launchable":true}"""
        val raw = """{"error":"No matching launcher app found","code":"APP_NOT_FOUND","target":"Calendar","candidates":[$first,$second],"message":"${"x".repeat(400)}","client_repeat_blocked":true,"retry_instruction":"${"y".repeat(400)}"}"""
        val expected = """{"error":"No matching launcher app found","code":"APP_NOT_FOUND","target":"Calendar","client_repeat_blocked":true,"candidates":[$first],"message":"Use intended package or ask; never repeat failed target.","truncated":true}"""
        val budget = expected.toByteArray(Charsets.UTF_8).size
        val output = compactLocalToolOutput("app_control", raw, budget)
        val parsed = Json.parseToJsonElement(output).jsonObject
        assertTrue(output.toByteArray(Charsets.UTF_8).size <= budget)
        assertEquals(Json.parseToJsonElement(expected), parsed)
        assertEquals(Json.parseToJsonElement(first), parsed["candidates"]!!.jsonArray.single())
        assertTrue(runCatching { compactLocalToolOutput("app_control", raw, budget - 1) }.exceptionOrNull() is LocalContextBudgetException)
    }

    @Test
    fun `app result keeps all candidates when they fit and does not modify short output`() {
        val raw = """{"error":"Multiple apps match","code":"APP_AMBIGUOUS","target":"日历","candidates":[{"name":"日历","package":"ws.xsoh.etar","launchable":true},{"name":"日历","package":"example.calendar","launchable":true}],"message":"Use intended candidate or ask."}"""
        assertEquals(raw, compactLocalToolOutput("app_control", raw, 1024))
        val original = Json.parseToJsonElement(raw).jsonObject
        val bulky = raw.dropLast(1) + ""","extra":"${"x".repeat(1000)}"}"""
        val parsed = Json.parseToJsonElement(compactLocalToolOutput("app_control", bulky, 400)).jsonObject
        assertEquals(original["candidates"], parsed["candidates"])
        assertEquals(original["target"], parsed["target"])
    }

    @Test
    fun `app success preserves full package and target rather than shortening them`() {
        val raw = """{"status":"requested","target":"日历","package":"ws.xsoh.etar","extra":"${"x".repeat(500)}"}"""
        val out = Json.parseToJsonElement(compactLocalToolOutput("app_control", raw, 128)).jsonObject
        assertEquals("requested", out["status"]!!.jsonPrimitive.content)
        assertEquals("日历", out["target"]!!.jsonPrimitive.content)
        assertEquals("ws.xsoh.etar", out["package"]!!.jsonPrimitive.content)
        assertTrue(runCatching { compactLocalToolOutput("app_control", raw, 32) }.exceptionOrNull() is LocalContextBudgetException)
    }
    @Test
    fun `compacted repeated app launch preserves completion marker`() {
        val raw = """{"success":true,"status":"requested","target":"设置","package":"com.android.settings","client_repeat_success":true,"extra":"${"x".repeat(500)}"}"""
        val compact = compactLocalToolOutput("app_control", raw, 180)
        val result = Json.parseToJsonElement(compact).jsonObject
        assertEquals("true", result["success"]!!.jsonPrimitive.content)
        assertEquals("true", result["client_repeat_success"]!!.jsonPrimitive.content)
        assertEquals("com.android.settings", result["package"]!!.jsonPrimitive.content)
    }
}
