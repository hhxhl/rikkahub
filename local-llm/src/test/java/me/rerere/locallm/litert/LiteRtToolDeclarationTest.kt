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
    fun `device and clock declarations preserve schema and online descriptions`() {
        val cases = listOf(
            Triple("device_info", "kind", """{"kind":{"type":"string","enum":["battery","audio","wifi","mobile"]}}"""),
            Triple("device_control", "kind", """{"kind":{"type":"string","enum":["volume","brightness","torch"]},"percent":{"type":"integer","description":"Absolute 0-100; omit percent and delta to query"},"delta":{"type":"integer","description":"Relative percentage points, -100 to 100"},"stream":{"type":"string","enum":["media","ring","notification","alarm","voice_call","system"],"description":"Default media; volume only"},"on":{"type":"boolean","description":"Required for torch"}}"""),
            Triple("media_control", "action", """{"action":{"type":"string","enum":["play","pause","next","previous"]},"query":{"type":"string","description":"Song/artist; play only"},"app":{"type":"string","description":"App label or package; play only; defaults to configured app"}}"""),
            Triple("alarm_control", "action", """{"action":{"type":"string","enum":["set_alarm","dismiss_alarm","snooze_alarm","show_alarms","set_timer","dismiss_timer","show_timers"]},"time":{"type":"string","description":"HH:mm local 24-hour; set/dismiss alarm"},"date":{"type":"string","description":"YYYY-MM-DD for explicit one-time alarm date (today/tomorrow); must be next occurrence"},"days":{"type":"array","items":{"type":"integer","minimum":1,"maximum":7},"description":"Repeat weekdays: 1 Mon to 7 Sun; set_alarm only"},"label":{"type":"string","description":"Set alarm/timer label or dismiss alarm by label"},"seconds":{"type":"integer","description":"Timer length 1-86400"},"minutes":{"type":"integer","description":"Snooze duration; optional"}}"""),
        )
        for ((name, required, raw) in cases) {
            val properties = JsonObject(Json.parseToJsonElement(raw).jsonObject + (
                "future" to buildJsonObject {
                    put("type", "string")
                    put("description", "Keep unknown field")
                }
            ))
            val original = properties.toString()
            val schema = InputSchema.Obj(properties, listOf(required))
            val t = tool(name, "Full online description for $name", schema)
            val declaration = describe(t)
            val params = declaration["parameters"]!!.jsonObject
            val compact = params["properties"]!!.jsonObject
            assertEquals(properties.keys, compact.keys)
            for ((key, value) in properties) {
                assertEquals(
                    value.jsonObject.filterKeys { it != "description" },
                    compact[key]!!.jsonObject.filterKeys { it != "description" },
                )
            }
            assertEquals(properties["future"], compact["future"])
            assertEquals(listOf(required), params["required"]!!.jsonArray.map { it.jsonPrimitive.content })
            assertEquals(original, schema.properties.toString())
            assertEquals("Full online description for $name", t.description)
            assertFalse(declaration["description"]!!.jsonPrimitive.content.startsWith("Full online"))
        }
    }

    @Test
    fun `device and alarm compaction retains conditional argument semantics`() {
        fun compact(name: String, vararg fields: String): JsonObject =
            localToolProperties(name, buildJsonObject {
                for (field in fields) put(field, buildJsonObject {
                    put("type", "string")
                    put("description", "Full online parameter description")
                })
            })
        fun hint(properties: JsonObject, name: String): String =
            properties[name]!!.jsonObject["description"]!!.jsonPrimitive.content

        val device = compact("device_control", "percent", "delta", "stream", "on")
        assertTrue(hint(device, "percent").contains("omit both"))
        assertTrue(hint(device, "delta").contains("no percent"))
        assertTrue(hint(device, "stream").contains("default media"))
        assertTrue(hint(device, "on").contains("torch"))
        assertTrue(localToolDescription("device_control", "").contains("disables auto"))

        val media = compact("media_control", "query", "app")
        assertTrue(hint(media, "query").contains("play only"))
        assertTrue(hint(media, "app").contains("default configured app"))
        assertTrue(localToolDescription("media_control", "").contains("not confirmed playback"))

        val alarm = compact("alarm_control", "time", "date", "days", "label", "seconds", "minutes")
        assertTrue(hint(alarm, "date").contains("next occurrence only"))
        assertTrue(hint(alarm, "date").contains("no days"))
        assertTrue(hint(alarm, "days").contains("1 Mon..7 Sun"))
        assertTrue(hint(alarm, "seconds").contains("1..86400"))
        assertTrue(hint(alarm, "minutes").contains("1..1440"))
        val alarmDescription = localToolDescription("alarm_control", "")
        assertTrue(alarmDescription.contains("time OR label"))
        assertTrue(alarmDescription.contains("expired only"))
        assertTrue(alarmDescription.contains("not confirmed results"))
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
    fun `communication compact declaration keeps required fields and enums`() {
        for (name in listOf("communication")) {
            val props = Json.parseToJsonElement("""{"action":{"type":"string","enum":["test"],"description":"Full action description"},"target":{"type":"string","description":"Full target description"},"future":{"type":"integer","minimum":1,"description":"Unknown field"}}""").jsonObject
            val schema = InputSchema.Obj(props, listOf("action", "target"))
            val t = tool(name, "Online description", schema)
            val params = describe(t)["parameters"]!!.jsonObject
            val compact = params["properties"]!!.jsonObject
            assertEquals(props["action"]!!.jsonObject["enum"], compact["action"]!!.jsonObject["enum"])
            assertEquals(props["future"], compact["future"])
            assertEquals(listOf("action", "target"), params["required"]!!.jsonArray.map { it.jsonPrimitive.content })
            assertEquals("Online description", t.description)
            assertEquals("Full target description", props["target"]!!.jsonObject["description"]!!.jsonPrimitive.content)
        }
        assertTrue(localToolDescription("communication", "").contains("never guess"))
        assertTrue(localToolDescription("device_control", "").contains("DND app rule only"))
    }


    @Test
    fun `app compact declaration requires target only`() {
        val props = Json.parseToJsonElement("""{"target":{"type":"string","description":"Full target description"}}""").jsonObject
        val t = tool("app_control", "Online description", InputSchema.Obj(props, listOf("target")))
        val params = describe(t)["parameters"]!!.jsonObject
        val compact = params["properties"]!!.jsonObject
        assertEquals(setOf("target"), compact.keys)
        assertEquals(listOf("target"), params["required"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("Exact app name/package", compact["target"]!!.jsonObject["description"]!!.jsonPrimitive.content)
    }

    @Test
    fun `localized tool hints separate app launch device actions and calendar operations`() {
        val app = localToolDescription("app_control", "")
        val device = localToolDescription("device_control", "")
        val info = localToolDescription("device_info", "")
        val calendar = localToolDescription("calendar", "")
        val task = localToolDescription("task", "")
        for (example in listOf("打开日历", "打开天气", "打开相机", "打开设置", "target=应用名/包名")) {
            assertTrue(example, app.contains(example))
        }
        assertFalse(app.contains("open_app"))
        assertFalse(app.contains("action="))
        assertFalse(app.contains("手电筒"))
        assertFalse(app.contains("device_control"))
        assertTrue(device.contains("打开手电筒(kind=torch,on=true)"))
        assertTrue(device.contains("关闭手电筒(kind=torch,on=false)"))
        assertFalse(device.contains("打开App"))
        assertTrue(info.contains("查询电量=battery"))
        assertFalse(info.contains("天气"))
        assertFalse(info.contains("手电筒"))
        assertTrue(calendar.contains("查询日程=query"))
        assertTrue(calendar.contains("新建日程=create(title,start)"))
        assertFalse(calendar.contains("打开日历"))
        assertFalse(calendar.contains("app_control"))
        assertTrue(task.contains("新建待办=create(title)"))
        assertTrue(localToolDescription("ask_user", "").contains("请求必要确认"))
        assertTrue(localToolDescription("media_control", "").contains("播放音乐=play"))
        assertTrue(localToolDescription("alarm_control", "").contains("闹钟/倒计时"))
        assertTrue(localToolDescription("communication", "").contains("拨打电话=dial"))
        assertTrue(localToolDescription("clipboard_tool", "").contains("仅在用户明确要求时写入"))
        assertEquals("Full safety workflow", localToolDescription("phone_use", "Full safety workflow"))
    }

}
