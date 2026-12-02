package me.rerere.locallm.litert

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import org.junit.Assert.*
import org.junit.Test

class LiteRtAtomicToolsTest {
    private fun json(value: String) = Json.parseToJsonElement(value).jsonObject
    private fun tool(
        name: String, fields: List<String>, required: List<String>,
        approval: (JsonElement) -> Boolean = { false },
        execute: suspend (JsonElement) -> Unit = {},
    ) = Tool(
        name = name,
        description = "Original",
        parameters = { InputSchema.Obj(JsonObject(fields.associateWith {
            json("""{"type":"string","description":"Original field"}""")
        }), required) },
        needsApproval = approval,
        execute = { execute(it); emptyList() },
    )

    @Test
    fun `flashlight aliases have no arguments and call original with fixed boolean`() = runBlocking {
        val calls = mutableListOf<JsonElement>()
        val source = tool("device_control", listOf("kind", "percent", "delta", "stream", "on", "mode"), listOf("kind"), execute = { calls += it })
        val aliases = adaptLiteRtTools(listOf(source))
        val on = aliases.first { it.name == "flashlight_on" }
        val off = aliases.first { it.name == "flashlight_off" }
        assertEquals(13, aliases.size)
        assertEquals(emptySet<String>(), (on.parameters() as InputSchema.Obj).properties.keys)
        on.execute(json("{}"))
        off.execute(json("{}"))
        assertEquals(listOf(json("""{"kind":"torch","on":true}"""), json("""{"kind":"torch","on":false}""")), calls)
        val error = on.execute(json("""{"on":false}"""))
        assertTrue(error.isNotEmpty())
        assertEquals(2, calls.size)
        assertEquals("Original", source.description)
    }

    @Test
    fun `app uses target unchanged and has no action`() = runBlocking {
        val calls = mutableListOf<JsonElement>()
        val source = tool("app_control", listOf("target"), listOf("target"), execute = { calls += it })
        val alias = adaptLiteRtTools(listOf(source)).single()
        assertEquals("open_app", alias.name)
        assertEquals(setOf("target"), (alias.parameters() as InputSchema.Obj).properties.keys)
        alias.execute(json("""{"target":"天气"}"""))
        assertEquals(listOf(json("""{"target":"天气"}""")), calls)
    }

    @Test
    fun `schedule aliases preserve approval and required ids without exposing action`() = runBlocking {
        val calls = mutableListOf<JsonElement>()
        val fields = listOf("action", "calendar_id", "event_id", "begin", "end", "range", "query", "limit", "title", "description", "location", "start", "all_day")
        val source = tool("calendar", fields, listOf("action"),
            approval = { it.jsonObject["action"] != JsonPrimitive("query") && it.jsonObject["action"] != JsonPrimitive("list") },
            execute = { calls += it })
        val aliases = adaptLiteRtTools(listOf(source))
        assertEquals(5, aliases.size)
        val query = aliases.first { it.name == "query_events" }
        val create = aliases.first { it.name == "create_event" }
        val delete = aliases.first { it.name == "delete_event" }
        assertFalse(query.needsApproval(json("{}")))
        val args = json("""{"title":"Meeting","start":"2026-12-03T09:00:00"}""")
        assertTrue(create.needsApproval(args))
        assertEquals(listOf("title", "start"), (create.parameters() as InputSchema.Obj).required)
        create.execute(args)
        assertEquals(listOf(JsonObject(args + ("action" to JsonPrimitive("create")))), calls)
        assertTrue(delete.execute(json("{}")).isNotEmpty())
        assertTrue(delete.execute(json("""{"event_id":7,"action":"query"}""")).isNotEmpty())
        assertEquals(1, calls.size)
    }

    @Test
    fun `disabled groups and collisions never create executable aliases`() {
        val custom = tool("open_app", listOf("target"), listOf("target"))
        val original = tool("app_control", listOf("target"), listOf("target"))
        assertEquals(listOf(custom), adaptLiteRtTools(listOf(custom)))
        assertEquals(listOf(original, custom), adaptLiteRtTools(listOf(original, custom)))
        assertEquals(emptyList<Tool>(), adaptLiteRtTools(emptyList()))
    }

    @Test
    fun `primary tools are stable and aliases count against ordinary token budget`() {
        val app = tool("app_control", listOf("target"), listOf("target"))
        val control = tool("device_control", listOf("kind", "percent", "delta", "stream", "on", "mode"), listOf("kind"))
        val time = tool("get_time_info", emptyList(), emptyList())
        val aliases = adaptLiteRtTools(listOf(time, control, app))
        assertEquals(listOf("open_app", "flashlight_on", "flashlight_off", "get_time_info"), aliases.take(4).map { it.name })
        assertEquals(aliases.map { it.name }, adaptLiteRtTools(listOf(time, control, app)).map { it.name })
        val declaration = LiteRtToolDeclaration(aliases.first()).declarationJson
        assertTrue(LiteRtTokenEstimator.estimateToolTokens("open_app", declaration) > LiteRtTokenEstimator.TOOL_OVERHEAD_TOKENS)
    }
}
