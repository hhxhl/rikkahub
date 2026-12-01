package me.rerere.locallm.litert

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    fun `LiteRT search declaration does not expose online examples`() {
        val json = describe(tool(name = "search_web", description =
            "Full online format: [citation,example.com](abc123) and items[].images[]"))
        val desc = json["description"]!!.jsonPrimitive.content
        assertFalse(desc.contains("example.com"))
        assertFalse(desc.contains("items[]"))
        assertTrue(desc.contains("Search the web"))
    }

    @Test
    fun `LiteRT compacting does not alter other tool declarations`() {
        val json = describe(tool(name = "termux_run_command", description =
            "Run a shell command after approval"))
        assertEquals("Run a shell command after approval", json["description"]!!.jsonPrimitive.content)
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


    private fun calendarTaskTool(
        name: String,
        fields: Map<String, String>,
        enums: Map<String, List<String>>,
    ): Tool {
        val properties = buildJsonObject {
            for ((key, type) in fields) {
                put(key, buildJsonObject {
                    put("type", type)
                    put("description", "Full online description for parameter $key.")
                    enums[key]?.let { put("enum", JsonArray(it.map { value -> JsonPrimitive(value) })) }
                })
            }
        }
        return tool(
            name = name,
            description = "Full online description for $name.",
            schema = InputSchema.Obj(
                properties = properties,
                required = listOf("action"),
            ),
        )
    }

    private fun calendarTaskTools(): List<Tool> = listOf(
        calendarTaskTool("calendar",
            mapOf("action" to "string", "calendar_id" to "integer", "event_id" to "integer",
                "begin" to "string", "end" to "string", "range" to "string", "query" to "string",
                "limit" to "integer", "title" to "string", "description" to "string",
                "location" to "string", "start" to "string", "all_day" to "boolean"),
            mapOf("action" to listOf("list", "query", "create", "update", "delete"),
                "range" to listOf("today", "week", "month"))),
        calendarTaskTool("task",
            mapOf("action" to "string", "list_id" to "integer", "task_id" to "integer",
                "status" to "string", "query" to "string", "range" to "string",
                "begin" to "string", "end" to "string", "limit" to "integer",
                "title" to "string", "description" to "string", "start" to "string",
                "due" to "string", "all_day" to "boolean", "priority" to "integer", "reminder" to "string"),
            mapOf("action" to listOf("list", "query", "create", "update", "delete", "complete", "reopen"),
                "status" to listOf("all", "pending", "completed"), "range" to listOf("today", "week", "month", "undated"))),
    )

    @Test
    fun `calendar and task declarations preserve schema and original online descriptions`() {
        for (t in calendarTaskTools()) {
            val original = t.parameters() as InputSchema.Obj
            val params = describe(t)["parameters"]!!.jsonObject
            val compact = params["properties"]!!.jsonObject
            assertEquals(original.properties.keys, compact.keys)
            for ((key, value) in original.properties) {
                assertEquals(
                    value.jsonObject.filterKeys { it != "description" },
                    compact[key]!!.jsonObject.filterKeys { it != "description" },
                )
                assertTrue(original.properties[key]!!.jsonObject["description"]!!.jsonPrimitive.content.startsWith("Full online"))
            }
            assertEquals(original.required.orEmpty(), params["required"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty())
            assertTrue(t.description.startsWith("Full online"))
            assertFalse(describe(t)["description"]!!.jsonPrimitive.content.startsWith("Full online"))
        }
    }

    @Test
    fun `both calendar and task tools fit a typical 4096 token tool budget`() {
        val tokens = calendarTaskTools().sumOf {
            LiteRtTokenEstimator.estimateToolTokens(it.name, LiteRtToolDeclaration(it).declarationJson)
        }
        val budget = LiteRtProvider.toolDeclarationTokenBudget(4096, 250, 25, 1280)
        assertTrue("Declarations use $tokens estimated tokens; budget is $budget", tokens <= budget)
    }

    @Test
    fun `JavaScript declaration is compact without changing its input schema`() {
        val originalDescription = "Execute JavaScript code using QuickJS engine (ES2020). " +
            "The result is the value of the last expression in the code. " +
            "For calculations with decimals, use toFixed() to control precision. " +
            "Console output (log/info/warn/error) is captured and returned in 'logs' field. " +
            "No DOM or Node.js APIs available. " +
            "Example: '1 + 2' returns 3; 'const x = 5; x * 2' returns 10."
        val schema = InputSchema.Obj(
            properties = buildJsonObject {
                put("code", buildJsonObject {
                    put("type", "string")
                    put("description", "The JavaScript code to execute")
                })
            },
            required = listOf("code"),
        )
        val t = tool(name = "eval_javascript", description = originalDescription, schema = schema)
        val declaration = LiteRtToolDeclaration(t)
        val compact = describe(t)
        val params = compact["parameters"]!!.jsonObject
        assertEquals("eval_javascript", compact["name"]!!.jsonPrimitive.content)
        assertEquals(setOf("code"), params["properties"]!!.jsonObject.keys)
        assertEquals("string", params["properties"]!!.jsonObject["code"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals(listOf("code"), params["required"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertTrue(compact["description"]!!.jsonPrimitive.content.contains("Last expression"))
        assertEquals(originalDescription, t.description)
        assertEquals("The JavaScript code to execute", schema.properties["code"]!!.jsonObject["description"]!!.jsonPrimitive.content)
        val bytes = declaration.declarationJson.toByteArray(Charsets.UTF_8).size + 48
        assertTrue("JavaScript declaration uses $bytes bytes", bytes <= 300)
    }

    @Test
    fun `ask user compacts nested descriptions without removing selection constraints`() {
        val properties = Json.parseToJsonElement("""
            {"questions":{"type":"array","description":"Long question array description","items":{"type":"object","properties":{"id":{"type":"string","description":"Unique identifier for this question"},"question":{"type":"string","description":"Question text"},"options":{"type":"array","description":"Optional suggested options","items":{"type":"string"}},"selection_type":{"type":"string","enum":["text","single","multi"],"description":"Long selection description"},"future":{"type":"string","description":"Keep this"}},"required":["id","question"]}}}
        """.trimIndent()).jsonObject
        val schema = InputSchema.Obj(properties, listOf("questions"))
        val t = tool(name = "ask_user", description = "Full online question description", schema = schema)
        val params = describe(t)["parameters"]!!.jsonObject
        val question = params["properties"]!!.jsonObject["questions"]!!.jsonObject
        val item = question["items"]!!.jsonObject
        val fields = item["properties"]!!.jsonObject
        assertFalse("description" in question)
        assertFalse("description" in fields["id"]!!.jsonObject)
        assertEquals(listOf("id", "question"), item["required"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(listOf("text", "single", "multi"), fields["selection_type"]!!.jsonObject["enum"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertTrue(fields["selection_type"]!!.jsonObject["description"]!!.jsonPrimitive.content.contains("custom text"))
        assertEquals("Keep this", fields["future"]!!.jsonObject["description"]!!.jsonPrimitive.content)
        assertEquals(listOf("questions"), params["required"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("Long question array description", schema.properties["questions"]!!.jsonObject["description"]!!.jsonPrimitive.content)
        assertEquals("Full online question description", t.description)
    }

    @Test
    fun `chart compaction preserves nested point types and required fields`() {
        val properties = Json.parseToJsonElement("""
            {"style":{"type":"string","enum":["line","bar","scatter"],"description":"Chart type"},"x_axis":{"type":"object","properties":{"data":{"type":"array","items":{"type":"string"},"description":"Long axis description"},"min":{"type":"number","description":"Lower bound"}}},"series":{"type":"array","description":"Long series description","items":{"type":"object","properties":{"values":{"type":"array","items":{"type":"number"},"description":"Aligned numeric data"},"points":{"type":"array","description":"Long point description","items":{"type":"object","properties":{"x":{"type":"number"},"y":{"type":"number"}},"required":["x","y"]}}}}}}
        """.trimIndent()).jsonObject
        val t = tool(name = "chart_display", description = "Full online chart description",
            schema = InputSchema.Obj(properties, listOf("style", "series")))
        val declaration = describe(t)
        val params = declaration["parameters"]!!.jsonObject
        val compact = params["properties"]!!.jsonObject
        val axis = compact["x_axis"]!!.jsonObject["properties"]!!.jsonObject
        val series = compact["series"]!!.jsonObject["items"]!!.jsonObject["properties"]!!.jsonObject
        val originalSeries = properties["series"]!!.jsonObject["items"]!!.jsonObject["properties"]!!.jsonObject
        assertEquals(originalSeries["points"]!!.jsonObject["items"], series["points"]!!.jsonObject["items"])
        assertEquals(originalSeries["values"]!!.jsonObject["items"], series["values"]!!.jsonObject["items"])
        assertFalse("description" in axis["min"]!!.jsonObject)
        assertEquals(properties["style"]!!.jsonObject["enum"], compact["style"]!!.jsonObject["enum"])
        assertEquals(listOf("style", "series"), params["required"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertTrue(declaration["description"]!!.jsonPrimitive.content.contains("no min/max"))
        assertEquals("Long series description", properties["series"]!!.jsonObject["description"]!!.jsonPrimitive.content)
        assertEquals("Full online chart description", t.description)
    }

    @Test
    fun `unknown tools and future parameters retain original descriptions`() {
        val properties = buildJsonObject {
            put("future_field", buildJsonObject {
                put("type", "string")
                put("description", "Important new field semantics")
            })
        }
        assertEquals(properties, localToolProperties("calendar", properties))
        val unrelated = tool()
        assertEquals((unrelated.parameters() as InputSchema.Obj).properties,
            describe(unrelated)["parameters"]!!.jsonObject["properties"])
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
}
