package me.rerere.locallm.litert

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart

/**
 * Model-facing functions for small LiteRT models. Every alias delegates to the
 * original enabled tool, including its argument validation, approval and executor.
 * Never infer user intent here or invoke a tool directly from the native SDK.
 */
private data class AtomicSpec(
    val name: String,
    val description: String,
    val fixed: Map<String, JsonElement> = emptyMap(),
    val fields: List<String> = emptyList(),
    val required: List<String> = emptyList(),
    val hints: Map<String, String> = emptyMap(),
)

private fun action(
    name: String, value: String, description: String,
    fields: List<String> = emptyList(), required: List<String> = emptyList(),
) = AtomicSpec(name, description, mapOf("action" to JsonPrimitive(value)), fields, required)

private fun device(
    name: String, kind: String, description: String,
    fields: List<String> = emptyList(), required: List<String> = emptyList(),
    on: Boolean? = null, hints: Map<String, String> = emptyMap(),
) = AtomicSpec(
    name, description, buildMap {
        put("kind", JsonPrimitive(kind))
        if (on != null) put("on", JsonPrimitive(on))
    }, fields, required, hints,
)

private val eventFields = listOf("title", "description", "location", "start", "end", "all_day")
private val taskFields = listOf("title", "description", "start", "due", "all_day", "priority", "reminder")

private val specs = mapOf(
    "app_control" to listOf(
        AtomicSpec("open_app", "打开App：打开日历、打开天气、打开相机、打开设置。target填用户原文应用名/包名，不翻译。失败时选明确候选或询问，不重复失败。",
            fields = listOf("target"), required = listOf("target"), hints = mapOf("target" to "Exact app label/package; preserve user wording")),
    ),
    "device_info" to listOf(
        device("get_battery", "battery", "查询手机电量、电池状态。"),
        device("get_audio", "audio", "查询音频输出设备。"),
        device("get_wifi", "wifi", "查询Wi-Fi连接状态。"),
        device("get_mobile", "mobile", "查询移动网络状态。"),
        device("get_bluetooth", "bluetooth", "查询蓝牙连接状态。"),
        device("get_location", "location", "查询手机当前位置；检查时间和来源。"),
    ),
    "device_control" to listOf(
        device("flashlight_on", "torch", "打开手电筒。", on = true),
        device("flashlight_off", "torch", "关闭手电筒。", on = false),
        device("set_volume", "volume", "设置音量百分比。", listOf("percent", "stream"), listOf("percent"),
            hints = mapOf("percent" to "0..100")),
        device("get_volume", "volume", "查询音量。", listOf("stream")),
        device("adjust_volume", "volume", "增加或减小音量。", listOf("delta", "stream"), listOf("delta"),
            hints = mapOf("delta" to "Relative -100..100 percentage points")),
        device("set_brightness", "brightness", "设置屏幕亮度；关闭自动亮度。", listOf("percent"), listOf("percent"),
            hints = mapOf("percent" to "0..100")),
        device("get_brightness", "brightness", "查询屏幕亮度。"),
        device("adjust_brightness", "brightness", "增加或减小屏幕亮度；关闭自动亮度。", listOf("delta"), listOf("delta"),
            hints = mapOf("delta" to "Relative -100..100 percentage points")),
        device("set_ringer", "ringer", "设置响铃、静音或振动模式。", listOf("mode"), listOf("mode"),
            hints = mapOf("mode" to "normal/vibrate/silent")),
        device("get_ringer", "ringer", "查询响铃模式。"),
        device("dnd_on", "dnd", "开启勿扰；Android 15+仅本应用规则，返回请求状态。", on = true),
        device("dnd_off", "dnd", "关闭勿扰；Android 15+仅本应用规则，返回请求状态。", on = false),
        device("get_dnd", "dnd", "查询实际勿扰状态。"),
    ),
    "calendar" to listOf(
        action("query_events", "query", "查询日程；range=today/week/month或begin/end，ISO-8601。",
            listOf("calendar_id", "begin", "end", "range", "query", "limit")),
        action("create_event", "create", "新建日程；title和start必填，ISO-8601。默认日历；success=true才成功。",
            listOf("calendar_id") + eventFields, listOf("title", "start")),
        action("list_calendars", "list", "列出可用日历。"),
        action("update_event", "update", "修改日程；使用查询得到的event_id，仅填写变更字段，ISO-8601。success=true才成功。",
            listOf("event_id") + eventFields, listOf("event_id")),
        action("delete_event", "delete", "删除指定日程；event_id来自查询，success=true才成功。",
            listOf("event_id"), listOf("event_id")),
    ),
    "task" to listOf(
        action("query_tasks", "query", "查询待办任务；可按状态、日期或标题过滤，ISO-8601。",
            listOf("list_id", "task_id", "status", "query", "range", "begin", "end", "limit")),
        action("create_task", "create", "新建待办；title必填，日期ISO-8601，默认任务列表。success=true才成功。",
            listOf("list_id") + taskFields, listOf("title")),
        action("list_task_lists", "list", "列出任务列表。", listOf("limit")),
        action("complete_task", "complete", "完成指定待办；task_id来自查询，success=true才成功。", listOf("task_id"), listOf("task_id")),
        action("update_task", "update", "修改指定待办；task_id来自查询，仅填变更字段，ISO-8601。success=true才成功。",
            listOf("task_id") + taskFields, listOf("task_id")),
        action("delete_task", "delete", "删除指定待办；task_id来自查询，success=true才成功。", listOf("task_id"), listOf("task_id")),
        action("reopen_task", "reopen", "恢复指定待办为未完成；task_id来自查询，success=true才成功。", listOf("task_id"), listOf("task_id")),
    ),
    "media_control" to listOf(
        action("play_music", "play", "播放音乐；可指定歌曲、歌手或音乐应用；返回请求状态。", listOf("query", "app")),
        action("pause_music", "pause", "暂停音乐；返回请求状态。"),
        action("next_track", "next", "播放下一首音乐；返回请求状态。"),
        action("previous_track", "previous", "播放上一首音乐；返回请求状态。"),
    ),
    "alarm_control" to listOf(
        action("set_alarm", "set_alarm", "设置闹钟；HH:mm，日期仅限下次响铃或指定重复星期；返回请求状态。",
            listOf("time", "date", "days", "label"), listOf("time")),
        action("set_timer", "set_timer", "设置倒计时；seconds=1..86400，返回请求状态。", listOf("seconds", "label"), listOf("seconds")),
        action("show_alarms", "show_alarms", "查看闹钟界面。"),
        action("dismiss_alarm", "dismiss_alarm", "关闭闹钟；time或label二选一，省略由时钟选择；返回请求状态。", listOf("time", "label")),
        action("snooze_alarm", "snooze_alarm", "推迟正在响铃的闹钟；返回请求状态。", listOf("minutes")),
        action("show_timers", "show_timers", "查看倒计时界面，可由用户取消运行中的倒计时。"),
        action("dismiss_timer", "dismiss_timer", "关闭已结束的倒计时；返回请求状态。"),
    ),
    "communication" to listOf(
        action("lookup_contact", "lookup", "按姓名查询联系人。", listOf("target"), listOf("target")),
        action("dial_phone", "dial", "打开指定联系人/号码拨号界面，由用户拨出；多匹配时询问。", listOf("target"), listOf("target")),
        action("draft_sms", "sms", "编辑指定联系人/号码的短信草稿，由用户发送；多匹配时询问。",
            listOf("target", "text"), listOf("target")),
    ),
)

internal val atomicLiteRtToolNames: Set<String> = specs.values.flatten().map { it.name }.toSet()

private fun AtomicSpec.arguments(input: JsonElement): JsonObject {
    val params = input as? JsonObject ?: error("Expected an argument object")
    require(params.keys.all { it in fields }) { "Unsupported argument for $name" }
    require(required.all { it in params }) { "Missing required argument for $name" }
    return JsonObject(params + fixed)
}

private fun AtomicSpec.wrap(source: Tool, schema: InputSchema.Obj): Tool? {
    if ((fields + fixed.keys).any { it !in schema.properties }) return null
    if (schema.required.orEmpty().any { it !in fixed && it !in required }) return null
    val compact = localToolProperties(source.name, schema.properties)
    val properties = JsonObject(fields.associateWith { field ->
        val original = compact.getValue(field)
        val hint = hints[field]
        if (hint != null && original is JsonObject) JsonObject(original + ("description" to JsonPrimitive(hint))) else original
    })
    return Tool(
        name = name,
        description = description,
        parameters = { InputSchema.Obj(properties, required) },
        // AgentLoop checks this wrapper before execution. Convert exactly the same
        // arguments for both calls; a malformed alias cannot execute a source tool.
        needsApproval = { input ->
            val translated = runCatching { arguments(input) }.getOrNull()
            translated != null && source.needsApproval(translated)
        },
        execute = { input ->
            val translated = runCatching { arguments(input) }
            if (translated.isSuccess) source.execute(translated.getOrThrow())
            else listOf(UIMessagePart.Text(buildJsonObject {
                put("error", translated.exceptionOrNull()?.message ?: "Invalid tool arguments")
                put("code", "INVALID_ARGUMENT")
            }.toString()))
        },
    )
}

/**
 * Stable ordering for budgeting and native KV reuse. The common launch/torch
 * actions go first; then retain unsplit tools and interleave atomic groups so a
 * large calendar/task group does not consume the entire budget first.
 * The existing Provider still measures and limits the actual declarations.
 */
fun adaptLiteRtTools(tools: List<Tool>): List<Tool> {
    val originalNames = tools.map { it.name }.toSet()
    val assigned = mutableSetOf<String>()
    val unchanged = mutableListOf<Tool>()
    val groups = mutableListOf<List<Tool>>()
    for (source in tools) {
        val group = specs[source.name]
        val schema = if (group != null) source.parameters() as? InputSchema.Obj else null
        val aliases = if (schema != null && group != null) group.mapNotNull { it.wrap(source, schema) } else emptyList()
        if (group == null || aliases.size != group.size ||
            aliases.any { it.name in originalNames || it.name in assigned }) {
            unchanged += source
        } else {
            assigned += aliases.map { it.name }
            groups += aliases
        }
    }
    val first = listOf("open_app", "flashlight_on", "flashlight_off")
    val prioritized = first.mapNotNull { name -> groups.asSequence().flatten().firstOrNull { it.name == name } }
    val remaining = groups.map { group -> group.filterNot { it.name in first } }
    return buildList {
        addAll(prioritized)
        addAll(unchanged)
        for (index in 0 until (remaining.maxOfOrNull { it.size } ?: 0)) {
            for (group in remaining) group.getOrNull(index)?.let { add(it) }
        }
    }
}
