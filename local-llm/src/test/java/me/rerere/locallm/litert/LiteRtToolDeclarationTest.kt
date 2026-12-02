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
    fun `known tool compaction only changes reviewed prose and never schema constraints`() {
        val names = listOf(
            "search_web", "scrape_web", "get_time_info", "eval_javascript", "ask_user",
            "chart_display", "calendar", "task", "device_info", "device_control",
            "media_control", "alarm_control", "app_control", "communication",
            "clipboard_tool", "text_to_speech", "get_screen_time",
        )
        val properties = Json.parseToJsonElement(
            """{"action":{"type":"string","description":"Full action description","enum":["list","create"]},"query":{"type":"string","description":"Concise search keywords, not a full sentence. Use focused keywords and preserve names in the language of sources."},"target":{"type":"string","description":"Exact app name or package. Copy user wording. Do not translate or invent package names."},"questions":{"type":"array","description":"Questions description","items":{"type":"object","properties":{"id":{"type":"string","description":"Question identifier"},"selection_type":{"type":"string","enum":["single","multi"],"description":"Full selection semantics with custom text allowed"}},"required":["id"]}},"description":{"type":"string","description":"Notes field"},"future":{"type":"integer","minimum":1,"description":"Future parameter"}}"""
        ).jsonObject
        val schema = InputSchema.Obj(properties, listOf("action"))
        for (name in names) {
            val originalText = "Complete original description for $name. " + "Detailed prose. ".repeat(100)
            val source = tool(name, originalText, schema)
            val declaration = LiteRtToolDeclaration(source)
            val raw = Json.parseToJsonElement(declaration.originalDeclarationJson).jsonObject
            val compact = Json.parseToJsonElement(declaration.declarationJson).jsonObject
            val params = compact["parameters"]!!.jsonObject
            assertEquals(name, compact["name"]!!.jsonPrimitive.content)
            assertEquals(originalText, raw["description"]!!.jsonPrimitive.content)
            assertEquals(originalText, source.description)
            assertEquals(properties, raw["parameters"]!!.jsonObject["properties"])
            assertEquals(properties["future"], params["properties"]!!.jsonObject["future"])
            assertEquals(listOf("action"), params["required"]!!.jsonArray.map { it.jsonPrimitive.content })
            assertEquals(withoutSchemaProse(raw["parameters"]!!.jsonObject), withoutSchemaProse(params))
            assertTrue(declaration.declarationJson.toByteArray(Charsets.UTF_8).size < declaration.originalDeclarationJson.toByteArray(Charsets.UTF_8).size)
            assertTrue(LiteRtTokenEstimator.estimateToolTokens(name, declaration.declarationJson) <=
                LiteRtTokenEstimator.estimateToolTokens(name, declaration.originalDeclarationJson))
        }
    }

    private fun withoutSchemaProse(schema: JsonObject): JsonObject = JsonObject(schema.mapNotNull { (key, value) ->
        when {
            key == "description" -> null
            key == "properties" && value is JsonObject -> key to JsonObject(value.mapValues { (_, field) ->
                if (field is JsonObject) withoutSchemaProse(field) else field
            })
            key == "items" && value is JsonObject -> key to withoutSchemaProse(value)
            else -> key to value
        }
    }.toMap())

    @Test
    fun `unknown and phone automation declarations are unchanged`() {
        for (name in listOf("phone_use", "custom_mcp", "termux_run_command")) {
            val declaration = LiteRtToolDeclaration(tool(name = name, description = "Full safety workflow. ".repeat(100)))
            assertEquals(declaration.originalDeclarationJson, declaration.declarationJson)
        }
    }

    @Test
    fun `compaction keeps unknown search parameter semantics and never expands tiny declarations`() {
        val props = Json.parseToJsonElement(
            """{"query":{"type":"string","description":"Provider-specific query grammar"},"custom":{"type":"string","description":"Provider-specific flag"}}"""
        ).jsonObject
        val search = LiteRtToolDeclaration(tool("search_web", "Search", InputSchema.Obj(props, listOf("query"))))
        assertEquals(search.originalDeclarationJson, search.declarationJson)
        val expanded = LiteRtToolDeclaration(tool("search_web", "Long search description. ".repeat(100), InputSchema.Obj(props)))
        assertEquals(props, Json.parseToJsonElement(expanded.declarationJson).jsonObject["parameters"]!!.jsonObject["properties"])
    }

    @Test
    fun `compaction uses one original schema snapshot`() {
        var calls = 0
        val original = tool("calendar", "Long event description. ".repeat(100)).copy(
            parameters = { calls++; InputSchema.Obj(buildJsonObject {}) },
        )
        val declaration = LiteRtToolDeclaration(original)
        declaration.originalDeclarationJson
        declaration.declarationJson
        declaration.getToolDescriptionJsonString()
        assertEquals(1, calls)
    }

    @Test
    fun `app compaction keeps original language and known package restrictions`() {
        val properties = Json.parseToJsonElement(
            """{"target":{"type":"string","description":"App name exactly as written by user; do not translate. Exact known package also allowed; never invent one."}}"""
        ).jsonObject
        val source = tool("app_control", "Open a visible Launcher app. Copy the requested app name verbatim. Use a known exact package only; on failure choose the intended candidate or ask. Never repeat failed arguments.", InputSchema.Obj(properties, listOf("target")))
        val declaration = describe(source)
        val params = declaration["parameters"]!!.jsonObject
        val target = params["properties"]!!.jsonObject["target"]!!.jsonObject["description"]!!.jsonPrimitive.content
        assertTrue(target.contains("verbatim"))
        assertTrue(target.contains("known exact package"))
        assertTrue(target.contains("No translation/guess"))
        assertEquals(setOf("target"), params["properties"]!!.jsonObject.keys)
        assertEquals(listOf("target"), params["required"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(withoutSchemaProse(Json.parseToJsonElement(LiteRtToolDeclaration(source).originalDeclarationJson).jsonObject["parameters"]!!.jsonObject), withoutSchemaProse(params))
    }
}
