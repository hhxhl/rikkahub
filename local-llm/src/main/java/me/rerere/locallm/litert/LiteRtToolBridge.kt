package me.rerere.locallm.litert

import android.util.Log
import com.google.ai.edge.litertlm.OpenApiTool
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool as RikkaTool

private const val TAG = "LiteRtToolDeclaration"

/**
 * Declares one Rikka tool to the LiteRT-LM runtime under its real name and real JSON
 * schema.
 *
 * The SDK builds its tool description from [getToolDescriptionJsonString]: it parses the
 * string, reads `name` as the registry key, and hands the whole object to the model's chat
 * template. The shape it expects is the standard function declaration
 * `{name, description, parameters:{type:"object", properties:{...}, required:[...]}}`,
 * the same shape `ReflectionTool` generates for `@Tool`-annotated methods, and the same
 * shape `ToolManager.getToolsDescription()` wraps as `{"type":"function","function":{...}}`.
 *
 * # Why declaration-only
 *
 * The conversation is created with `automaticToolCalling = false`, so the runtime never
 * executes tools itself: it surfaces the model's calls on `Message.toolCalls` and
 * [LiteRtProvider] republishes them as ordinary `UIMessagePart.Tool` parts. That puts local
 * models on exactly the same execution path as every cloud provider, so the HARDLINE floor,
 * the per-call approval prompt, the auto-approve allowlist, and the per-turn wall-clock
 * budget all apply.
 *
 * The previous implementation was a single `@Tool fun runTool(name, argsJson)` that looked
 * the tool up and called `execute()` inline. That ran with none of those protections, so a
 * local model could invoke a destructive tool with no prompt and no HARDLINE check, and its
 * calls never appeared in the transcript as tool steps.
 */
/**
 * LiteRT-only descriptions: short enough for small local models and without example answers.
 * The shared RikkaHub tool (including its cloud-provider description) is never modified.
 */
internal fun localToolDescription(name: String, cloudDescription: String): String = when (name) {
    "search_web" ->
        "Search the web for current facts and news. Use returned titles/URLs; never invent results."
    "scrape_web" ->
        "Read a web page from its URL."
    "get_time_info" ->
        "Get the current device date, local time and timezone. Use for questions about now."
    "eval_javascript" ->
        "Run ES2020 JavaScript for calculations. Last expression is result; console logs captured. No DOM/Node.js."
    "ask_user" ->
        "Ask only for missing/ambiguous info or needed confirmation; not device actions. Returns answers by ID."
    "chart_display" ->
        "Display line/bar/scatter chart. Line/bar: values aligned with x_axis.data; no points. Scatter: numeric {x,y} points, no values/data. Line/bar X categorical, no range/log. Bar starts at 0; no min/max. Max 12 series, 2000 points each."
    "calendar" ->
        "日程/事件管理，不打开日历App(use app_control). create(title,start); list calendars; query(begin/end/range); update/delete(event_id). ISO-8601; default calendar_id if omitted; write OK only on success=true."
    "task" ->
        "任务/提醒事项管理. create(title); list lists; query; update/delete/complete/reopen(task_id). ISO-8601; default list_id if omitted; write OK only on success=true."
    "device_info" ->
        "只读设备信息: 电池=battery, 音频=audio, Wi-Fi=wifi, 移动网络=mobile, 蓝牙=bluetooth, 位置=location(check age)."
    "device_control" ->
        "控制手机: 手电筒=kind:torch,on:true/false; 音量=volume, 亮度=brightness, 静音/振动=ringer, 勿扰=dnd. Setting brightness disables auto. Android 15+ DND app rule only."
    "media_control" ->
        "音乐播放=play, 暂停=pause, 下一首=next, 上一首=previous. Query/app only for play. Requests, not confirmed playback."
    "alarm_control" ->
        "闹钟/倒计时: set_alarm(time); dismiss_alarm(time OR label, or clock selects); snooze ringing alarm; set_timer(seconds). dismiss_timer: expired only; show_timers to cancel running timers. Report requests, not confirmed results."
    "app_control" ->
        "启动应用=open_app(target=应用名/包名，如日历). 相机=camera, 录像=video, 设置=settings, 地图=map, 导航=navigate(may fall back to map search). 手电筒用device_control."
    "communication" ->
        "联系人=lookup, 电话=dial, 短信=sms. Open dialer/SMS draft; user calls/sends. Multiple matches: ask, never guess."
    else -> cloudDescription
}

/**
 * Compact known local-tool parameters and the common web search keyword description.
 * Preserve all schema constraints,
 * unknown/new fields and the original tool schema used by other providers.
 */
internal fun localToolProperties(name: String, properties: JsonObject): JsonObject {
    // The common search keyword description is unusually long. Do not change
    // custom search provider descriptions or other search fields.
    if (name == "search_web") {
        val query = properties["query"] as? JsonObject ?: return properties
        val description = query["description"] as? JsonPrimitive ?: return properties
        if (!description.content.startsWith("Concise search keywords, not a full sentence.")) return properties
        return JsonObject(properties + ("query" to JsonObject(query +
            ("description" to JsonPrimitive("Concise keywords in source language; keep names/errors verbatim.")))))
    }
    val nestedHints = when (name) {
        "ask_user" -> mapOf(
            "questions" to null,
            "questions[].id" to null,
            "questions[].question" to null,
            "questions[].options" to null,
            "questions[].selection_type" to "text(default), single or multi; custom text allowed",
        )
        "chart_display" -> chartParameterHints
        "device_info" -> mapOf("kind" to null)
        "device_control" -> mapOf(
            "kind" to null,
            "percent" to "Absolute 0-100; omit both to query",
            "delta" to "Relative -100..100 points; no percent",
            "stream" to "Volume only; default media",
            "on" to "torch: true=开,false=关; required. DND omit to query",
            "mode" to "Ringer only; omit to query",
        )
        "media_control" -> mapOf(
            "action" to null,
            "query" to "Song/artist; play only",
            "app" to "App label/package; play only; default configured app",
        )
        "app_control" -> mapOf(
            "action" to null,
            "target" to "open_app: exact app name/package; map/navigate: destination; settings: general,wifi,bluetooth,mobile,airplane,location,sound,display,battery,dnd,apps; camera/video: omit",
        )
        "communication" -> mapOf(
            "action" to null,
            "target" to "Contact name or number; lookup=name",
            "text" to "SMS only",
        )
        "alarm_control" -> mapOf(
            "action" to null,
            "time" to "Local HH:mm; set/dismiss alarm",
            "date" to "YYYY-MM-DD; next occurrence only; set_alarm, no days",
            "days" to "Repeat: 1 Mon..7 Sun; set_alarm only",
            "label" to "Set alarm/timer or dismiss alarm by label",
            "seconds" to "set_timer; 1..86400",
            "minutes" to "snooze_alarm; optional 1..1440",
        )
        else -> null
    }
    if (nestedHints != null) return compactNestedProperties(properties, "", nestedHints)
    val known = when (name) {
        "eval_javascript" -> setOf("code")
        "calendar" -> setOf("action", "calendar_id", "event_id", "begin", "end", "range", "query", "limit", "title", "description", "location", "start", "all_day")
        "task" -> setOf("action", "list_id", "task_id", "status", "query", "range", "begin", "end", "limit", "title", "description", "start", "due", "all_day", "priority", "reminder")
        else -> return properties
    }
    return buildJsonObject {
        for ((key, value) in properties) {
            if (key !in known || value !is JsonObject) {
                put(key, value)
                continue
            }
            put(key, buildJsonObject {
                for ((attribute, definition) in value) {
                    if (attribute != "description") put(attribute, definition)
                }
                // Keep a few non-obvious semantics that do not follow from the field name.
                val hint = when (key) {
                    "query" -> "Title keyword"
                    "reminder" -> "Absolute time"
                    "priority" -> "0-9"
                    "due" -> "Empty clears"
                    else -> null
                }
                hint?.let { put("description", it) }
            })
        }
    }
}

private val chartParameterHints: Map<String, String?> = buildMap {
    put("style", null)
    put("title", null)
    for (axis in listOf("x_axis", "y_axis")) {
        put("$axis.title", "Include unit")
        put("$axis.data", "Category labels; X only, line/bar")
        put("$axis.min", null)
        put("$axis.max", null)
        put("$axis.scale", "Default linear; log requires positive values")
        put("$axis.format", "f-style number or strftime date")
    }
    put("series", "1-12 series")
    put("series[].name", null)
    put("series[].color", "Hex #RGB/#RRGGBB")
    put("series[].values", "Line/bar numbers")
    put("series[].points", "Scatter {x,y} numbers")
}

/** Change only descriptions at known schema paths, including array items.
 * Preserve unknown fields, types, enums, required lists and other constraints.
 */
private fun compactNestedProperties(
    properties: JsonObject,
    prefix: String,
    hints: Map<String, String?>,
): JsonObject = JsonObject(properties.mapValues { (key, value) ->
    val path = if (prefix.isEmpty()) key else "$prefix.$key"
    if (value is JsonObject) compactNestedSchema(value, path, hints) else value
})

private fun compactNestedSchema(
    schema: JsonObject,
    path: String,
    hints: Map<String, String?>,
): JsonObject = buildJsonObject {
    for ((key, value) in schema) {
        when {
            key == "description" && path in hints -> hints[path]?.let { put(key, it) }
            key == "properties" && value is JsonObject -> put(key, compactNestedProperties(value, path, hints))
            key == "items" && value is JsonObject -> put(key, compactNestedSchema(value, "$path[]", hints))
            else -> put(key, value)
        }
    }
}

internal class LiteRtToolDeclaration(private val tool: RikkaTool) : OpenApiTool {

    /**
     * The rendered declaration. Built once: [LiteRtProvider] measures its length to fit the
     * tool set inside the model's context budget, and the SDK then asks for the same string.
     */
    val declarationJson: String by lazy {
        buildJsonObject {
            put("name", tool.name)
            put("description", localToolDescription(tool.name, tool.description))
            put("parameters", parametersSchema())
        }.toString()
    }

    override fun getToolDescriptionJsonString(): String = declarationJson

    /**
     * Never called: the conversation disables automatic tool calling, so the runtime hands
     * calls back to the host instead of dispatching them here. If it ever is called, the
     * conversation was misconfigured: executing the tool at this point would silently skip
     * approval and HARDLINE, so refuse loudly and return a structured error the model can
     * read rather than doing the unsafe thing.
     */
    override fun execute(params: String): String {
        Log.e(
            TAG,
            "execute() called for '${tool.name}': automaticToolCalling should be false so " +
                "the host can apply approval and the HARDLINE floor. Refusing to run it here.",
        )
        return buildJsonObject {
            put("error", "tool_execution_not_permitted_here")
            put(
                "detail",
                "This tool must be executed by the host application so that approval and " +
                    "safety checks apply. Report this as a bug.",
            )
        }.toString()
    }

    /**
     * Translate the tool's [InputSchema] into a JSON-Schema object. A tool that declares no
     * parameters still gets a well-formed empty object schema, because a missing
     * `parameters` key makes some chat templates render a malformed declaration.
     */
    private fun parametersSchema(): JsonObject = when (val schema = tool.parameters()) {
        is InputSchema.Obj -> buildJsonObject {
            put("type", "object")
            put("properties", localToolProperties(tool.name, schema.properties))
            schema.required?.takeIf { it.isNotEmpty() }?.let { required ->
                put("required", JsonArray(required.map { JsonPrimitive(it) }))
            }
        }

        null -> buildJsonObject {
            put("type", "object")
            put("properties", JsonObject(emptyMap()))
        }
    }
}
