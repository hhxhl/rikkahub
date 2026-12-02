package me.rerere.locallm.litert

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Model-facing prose only. One reviewed profile per known built-in tool.
 * Never alter names, action/kind enums, types, required lists or other constraints.
 * Unlisted fields, unknown tools and safety-heavy phone automation retain their
 * original descriptions. Parameter paths are explicit, never inferred from text.
 */
private data class CompactProfile(
    val description: String,
    val fields: Map<String, String?> = emptyMap(),
)

private val calendarFields = mapOf(
    "calendar_id" to "Query filter or create destination",
    "event_id" to "Existing ID from query",
    "begin" to "Query start inclusive",
    "end" to "Query end exclusive or event end",
    "query" to "Title keyword",
    "limit" to "Default 20, max 100",
    "title" to null,
    "description" to null,
    "location" to null,
    "start" to null,
    "all_day" to null,
)
private val taskFields = mapOf(
    "list_id" to "Query filter or create destination",
    "task_id" to "Existing ID from query",
    "query" to "Title keyword",
    "begin" to "Inclusive",
    "end" to "Exclusive",
    "limit" to "Default 20, max 100",
    "title" to null,
    "description" to null,
    "start" to "Empty clears",
    "due" to "Empty clears",
    "all_day" to "Date-only start/due",
    "priority" to "0-9; 0 unspecified",
    "reminder" to "Absolute time; empty clears",
)

private val profiles = mapOf(
    "search_web" to CompactProfile(
        "Search web for current facts/news. Check dates and primary sources; verify conflicts. Cite real results as [citation,domain](id). Never invent IDs or URLs.",
        mapOf("query" to "Keywords in source language; preserve names/errors."),
    ),
    "scrape_web" to CompactProfile("Read a specific URL to verify facts or obtain page content."),
    "get_time_info" to CompactProfile("Get current local date, time and timezone."),
    "eval_javascript" to CompactProfile(
        "Calculate or run ES2020 JavaScript. Last expression is result; logs captured. No DOM/Node.js.",
        mapOf("code" to null),
    ),
    "ask_user" to CompactProfile(
        "Ask for missing information, clarification or confirmation. Answers keyed by question ID.",
        mapOf(
            "questions" to null,
            "questions[].id" to "Unique ID",
            "questions[].question" to null,
            "questions[].options" to null,
            "questions[].selection_type" to "text default; single/multi allow custom text",
        ),
    ),
    "calendar" to CompactProfile(
        "Manage calendar events: list/query/create/update/delete. Create needs title,start. End defaults 1h or 1 day if all_day. Default writable calendar; ask if ambiguous. Update/delete use queried event_id; update supplied fields only; no recurring edits. ISO-8601 or epoch ms, local timezone. Writes need approval; success=true only.",
        calendarFields,
    ),
    "task" to CompactProfile(
        "Manage to-do tasks: list/query/create/update/delete/complete/reopen. Create needs title. Default writable list; ask if ambiguous. Writes use queried task_id except create; update supplied fields only. Query without range includes undated. ISO-8601 local time; recurrence follows Etar. Writes need approval; success=true only.",
        taskFields,
    ),
    "device_info" to CompactProfile(
        "Query battery, audio outputs, Wi-Fi, mobile network, Bluetooth, location. Check location age/source.",
        mapOf("kind" to null),
    ),
    "device_control" to CompactProfile(
        "Switch flashlight (kind=torch); read/change volume, brightness, ringer or DND. Brightness change disables auto. Android 15+ DND app rule only.",
        mapOf(
            "kind" to null,
            "percent" to "0-100; omit percent/delta to query",
            "delta" to "-100..100 points; no percent",
            "stream" to "Volume only; default media",
            "on" to "torch: true=on,false=off, required; dnd optional, omit to query",
            "mode" to "Ringer only; omit to query",
        ),
    ),
    "media_control" to CompactProfile(
        "Play/pause music, next/previous track. Results are requests, not confirmed playback.",
        mapOf("action" to null, "query" to "Song/artist; play only",
            "app" to "App label/package; play only; default configured app"),
    ),
    "alarm_control" to CompactProfile(
        "Set/dismiss/show alarm, snooze ringing alarm, set/show timer. dismiss_timer expired only; show_timers to cancel running timers. Requests, not confirmed results.",
        mapOf(
            "action" to null,
            "time" to "HH:mm; set_alarm required; dismiss_alarm time OR label or omit",
            "date" to "YYYY-MM-DD; next occurrence only; set_alarm, no days",
            "days" to "Repeat 1=Mon..7=Sun; set_alarm only",
            "label" to "Set alarm/timer or dismiss alarm by label",
            "seconds" to "set_timer required; 1..86400",
            "minutes" to "snooze_alarm optional; 1..1440",
        ),
    ),
    "app_control" to CompactProfile(
        "Launch a visible app. success=true means request complete: stop. On failure use intended candidate or ask; never repeat failed target.",
        mapOf("target" to "Copy app name verbatim (e.g. 日历); or known exact package. No translation/guess."),
    ),
    "communication" to CompactProfile(
        "Find contact, open dialer or SMS draft. User calls/sends. Ask on multiple matches; never guess.",
        mapOf("action" to null, "target" to "Contact name/number; lookup by name", "text" to "SMS only"),
    ),
    "clipboard_tool" to CompactProfile(
        "Read/write clipboard text. Write only on explicit user request.",
        mapOf("action" to null, "text" to "Required for write"),
    ),
    "text_to_speech" to CompactProfile(
        "Speak natural text aloud in background; no Markdown.",
        mapOf("text" to null),
    ),
    "get_screen_time" to CompactProfile(
        "Query foreground app usage time. ISO-8601 or epoch ms; device timezone. Usage access required; opens permission settings if missing.",
        mapOf("begin" to "Inclusive; overrides range", "end" to "Exclusive; default now",
            "range" to "Default today", "top" to "Max apps; default 10"),
    ),
    "chart_display" to CompactProfile(
        "Render line/bar/scatter chart. Line/bar: values aligned with x_axis.data; categorical X, title/data only. Scatter: numeric points{x,y}, no values/data. Bar starts at 0; no min/max. Max 12 series, 2000 points each.",
        buildMap {
            put("style", null)
            put("title", null)
            for (axis in listOf("x_axis", "y_axis")) {
                put("$axis.title", "Include unit")
                put("$axis.data", "Line/bar X labels only")
                put("$axis.min", null)
                put("$axis.max", null)
                put("$axis.scale", "Default linear; log Y or scatter X; positive values")
                put("$axis.format", "f-style number or strftime date")
            }
            put("series", null)
            put("series[].name", null)
            put("series[].color", "Hex #RGB/#RRGGBB")
            put("series[].values", null)
            put("series[].points", null)
        },
    ),
    // phone_use intentionally retains full safety/workflow and runtime grid hints.
)

/** Reuse the original snapshot if prose compaction provides no measurable saving.
 * The same estimator is used for both versions, not a different discount.
 */
internal fun compactLiteRtDeclaration(name: String, original: JsonObject): JsonObject {
    val profile = profiles[name] ?: return original
    val rawParameters = original["parameters"] as? JsonObject ?: return original
    val rawProperties = rawParameters["properties"] as? JsonObject ?: return original
    val rawDescription = original["description"] as? JsonPrimitive ?: return original
    val description = if (profile.description.utf8Bytes() < rawDescription.content.utf8Bytes()) {
        JsonPrimitive(profile.description)
    } else rawDescription
    val properties = compactProperties(name, rawProperties, "", profile.fields)
    val compact = JsonObject(original + mapOf(
        "description" to description,
        "parameters" to JsonObject(rawParameters + ("properties" to properties)),
    ))
    val raw = original.toString()
    val proposed = compact.toString()
    return if (proposed.utf8Bytes() < raw.utf8Bytes() &&
        LiteRtTokenEstimator.estimateToolTokens(name, proposed) <= LiteRtTokenEstimator.estimateToolTokens(name, raw)
    ) compact else original
}

private fun String.utf8Bytes(): Int = toByteArray(Charsets.UTF_8).size

private fun compactProperties(
    name: String, properties: JsonObject, prefix: String, fields: Map<String, String?>,
): JsonObject = JsonObject(properties.mapValues { (key, value) ->
    val path = if (prefix.isEmpty()) key else "$prefix.$key"
    if (value is JsonObject) compactSchema(name, value, path, fields) else value
})

private fun compactSchema(
    name: String, schema: JsonObject, path: String, fields: Map<String, String?>,
): JsonObject = JsonObject(buildMap {
    for ((key, value) in schema) {
        when {
            key == "description" && path in fields && value is JsonPrimitive && value.isString -> {
                // Search services can supply custom query instructions. Only compact the
                // known shared search keyword description.
                if (name == "search_web" && !value.content.startsWith("Concise search keywords, not a full sentence.")) {
                    put(key, value)
                } else {
                    val hint = fields[path]
                    if (hint != null) put(key, if (hint.utf8Bytes() < value.content.utf8Bytes()) JsonPrimitive(hint) else value)
                }
            }
            key == "properties" && value is JsonObject -> put(key, compactProperties(name, value, path, fields))
            key == "items" && value is JsonObject -> put(key, compactSchema(name, value, "$path[]", fields))
            else -> put(key, value)
        }
    }
})
