package me.rerere.locallm.litert

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LiteRtToolDeclarationTest {

    private fun tool(
        name: String = "web_fetch",
        description: String = "Fetch a URL",
        schema: InputSchema? = InputSchema.Obj(
            properties = buildJsonObject {
                put("url", buildJsonObject {
                    put("type", "string")
                    put("description", "The URL to fetch")
                })
            },
            required = listOf("url"),
        ),
    ) = Tool(
        name = name,
        description = description,
        parameters = { schema },
        execute = { emptyList() },
    )

    private fun describe(t: Tool): JsonObject =
        Json.parseToJsonElement(LiteRtToolDeclaration(t).getToolDescriptionJsonString()).jsonObject

    @Test
    fun `declaration carries the tool's real name and description`() {
        val json = describe(tool())
        assertEquals("web_fetch", json["name"]?.jsonPrimitive?.content)
        assertEquals("Fetch a URL", json["description"]?.jsonPrimitive?.content)
    }

    @Test
    fun `parameters are emitted as a JSON-Schema object with properties and required`() {
        val params = describe(tool())["parameters"]!!.jsonObject
        assertEquals("object", params["type"]?.jsonPrimitive?.content)
        val props = params["properties"]!!.jsonObject
        assertEquals("string", props["url"]!!.jsonObject["type"]?.jsonPrimitive?.content)
        assertEquals(
            listOf("url"),
            params["required"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
    }

    @Test
    fun `a tool with no schema still declares a well-formed empty object`() {
        val params = describe(tool(schema = null))["parameters"]!!.jsonObject
        assertEquals("object", params["type"]?.jsonPrimitive?.content)
        assertTrue(params["properties"]!!.jsonObject.isEmpty())
    }

    @Test
    fun `required is omitted rather than emitted empty when the tool has no required args`() {
        val noRequired = tool(
            schema = InputSchema.Obj(properties = buildJsonObject {}, required = emptyList()),
        )
        assertTrue("required" !in describe(noRequired)["parameters"]!!.jsonObject)
    }

    @Test
    fun `execute refuses instead of running the tool, so approval can never be bypassed`() {
        var ran = false
        val t = Tool(
            name = "termux_run_command",
            description = "Run a shell command",
            parameters = { null },
            execute = { ran = true; emptyList() },
        )
        val out = Json
            .parseToJsonElement(LiteRtToolDeclaration(t).execute("""{"command":"rm -rf /"}"""))
            .jsonObject
        assertEquals("tool_execution_not_permitted_here", out["error"]?.jsonPrimitive?.content)
        assertTrue("the tool must not have been executed", !ran)
    }

    @Test
    fun `compact tool estimates charge ASCII and localized bytes separately`() {
        val names = listOf("device_info", "device_control", "media_control", "alarm_control", "app_control", "communication")
        val ascii = """{"type":"object"}"""
        val nonAscii = """{"label":"闹钟"}"""
        val overhead = LiteRtTokenEstimator.TOOL_OVERHEAD_TOKENS
        for (name in names) {
            assertEquals(
                (ascii.toByteArray(Charsets.UTF_8).size + 2) / 3 + overhead,
                LiteRtTokenEstimator.estimateToolTokens(name, ascii),
            )
            assertEquals(
                (2 * nonAscii.count { it.code <= 0x7F } +
                    3 * (nonAscii.toByteArray(Charsets.UTF_8).size - nonAscii.count { it.code <= 0x7F }) + 5) / 6 + overhead,
                LiteRtTokenEstimator.estimateToolTokens(name, nonAscii),
            )
        }
        assertEquals(
            (ascii.toByteArray(Charsets.UTF_8).size + 1) / 2 + overhead,
            LiteRtTokenEstimator.estimateToolTokens("unknown_tool", ascii),
        )
    }

    @Test
    fun `all formerly compacted tools preserve shared descriptions and full nested schemas`() {
        val names = listOf(
            "search_web", "scrape_web", "get_time_info", "eval_javascript", "ask_user",
            "chart_display", "calendar", "task", "device_info", "device_control",
            "media_control", "alarm_control", "app_control", "communication",
            "clipboard_tool", "text_to_speech", "get_screen_time", "phone_use", "custom_mcp",
        )
        val properties = Json.parseToJsonElement(
            """{"action":{"type":"string","description":"Full action description","enum":["list","create"]},"query":{"type":"string","description":"Concise search keywords, not a full sentence. Keep this original wording."},"target":{"type":"string","description":"Exact app label or package."},"questions":{"type":"array","description":"Questions description","items":{"type":"object","properties":{"id":{"type":"string","description":"Question identifier"},"selection_type":{"type":"string","enum":["single","multi"],"description":"Full selection semantics"}},"required":["id"]}},"future":{"type":"integer","minimum":1,"description":"Future parameter"}}"""
        ).jsonObject
        val schema = InputSchema.Obj(properties, listOf("action"))
        for (name in names) {
            val source = tool(name, "Complete original description for $name; example.com and full guidance.", schema)
            val declaration = describe(source)
            val params = declaration["parameters"]!!.jsonObject
            assertEquals(name, declaration["name"]!!.jsonPrimitive.content)
            assertEquals(source.description, declaration["description"]!!.jsonPrimitive.content)
            assertEquals(properties, params["properties"])
            assertEquals(listOf("action"), params["required"]!!.jsonArray.map { it.jsonPrimitive.content })
        }
    }

    @Test
    fun `app declaration keeps the shared single target schema unchanged`() {
        val properties = Json.parseToJsonElement(
            """{"target":{"type":"string","description":"Exact app name or package."}}"""
        ).jsonObject
        val source = tool("app_control", "Open a visible Launcher app.", InputSchema.Obj(properties, listOf("target")))
        val declaration = describe(source)
        val params = declaration["parameters"]!!.jsonObject
        assertEquals(source.description, declaration["description"]!!.jsonPrimitive.content)
        assertEquals(properties, params["properties"])
        assertEquals(listOf("target"), params["required"]!!.jsonArray.map { it.jsonPrimitive.content })
    }
}
