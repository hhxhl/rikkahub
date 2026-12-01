package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal fun scheduleAction(args: JsonElement): String? =
    ((args as? JsonObject)?.get("action") as? JsonPrimitive)?.takeIf { it.isString }?.content

internal fun scheduleNeedsApproval(args: JsonElement): Boolean =
    scheduleAction(args) !in setOf("list", "query")

private val calendarEditFields = setOf("title", "description", "location", "start", "end", "all_day")
private val taskEditFields = setOf("title", "description", "start", "due", "all_day", "priority", "reminder")

internal fun validCalendarArguments(params: JsonObject): Boolean {
    val allowed = when (scheduleAction(params)) {
        "list" -> setOf("action")
        "query" -> setOf("action", "calendar_id", "begin", "end", "range", "query", "limit")
        "create" -> calendarEditFields + setOf("action", "calendar_id")
        "update" -> calendarEditFields + setOf("action", "event_id")
        "delete" -> setOf("action", "event_id")
        else -> return false
    }
    return params.keys.all { it in allowed }
}

internal fun validTaskArguments(params: JsonObject): Boolean {
    val allowed = when (scheduleAction(params)) {
        "list" -> setOf("action", "limit")
        "query" -> setOf("action", "list_id", "task_id", "status", "query", "range", "begin", "end", "limit")
        "create" -> taskEditFields + setOf("action", "list_id")
        "update" -> taskEditFields + setOf("action", "task_id")
        "delete", "complete", "reopen" -> setOf("action", "task_id")
        else -> return false
    }
    return params.keys.all { it in allowed }
}
