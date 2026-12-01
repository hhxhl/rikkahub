package me.rerere.rikkahub.data.ai.tools.local

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime

internal const val TASK_READ_PERMISSION = "ws.xsoh.etar.permission.READ_TASKS"
internal const val TASK_WRITE_PERMISSION = "ws.xsoh.etar.permission.WRITE_TASKS"
private const val TASK_AUTHORITY = "ws.xsoh.etar.tasks"
private val tasksUri by lazy { Uri.parse("content://$TASK_AUTHORITY/tasks") }
private val listsUri by lazy { Uri.parse("content://$TASK_AUTHORITY/tasklists") }

internal fun isTaskProviderAvailable(context: Context): Boolean =
    context.packageManager.resolveContentProvider(TASK_AUTHORITY, 0)?.packageName == "ws.xsoh.etar"

private val listColumns = arrayOf("_id", "list_name", "account_name", "account_type", "writable")
private val taskColumns = arrayOf(
    "_id", "list_id", "title", "description", "dtstart", "due", "is_allday",
    "tz", "status", "priority", "rrule", "url", "alarm_at", "writable"
)

private fun field(type: String, description: String) = buildJsonObject {
    put("type", type)
    put("description", description)
}

private fun choices(vararg options: String) = buildJsonObject {
    put("type", "string")
    put("enum", buildJsonArray { options.forEach { add(it) } })
}

private fun JsonObject.string(key: String): String? =
    (get(key) as? JsonPrimitive)?.contentOrNull

private fun JsonObject.positiveId(key: String): Long =
    string(key)?.toLongOrNull()?.takeIf { it > 0 }
        ?: throw IllegalArgumentException("$key must be a positive ID from task_query.")

private fun JsonObject.boolean(key: String): Boolean =
    string(key)?.toBooleanStrictOrNull() ?: throw IllegalArgumentException("$key must be a boolean.")

private fun JsonObject.text(key: String): String =
    (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        ?: throw IllegalArgumentException("$key must be a string.")

private fun output(payload: JsonObject) = listOf(UIMessagePart.Text(payload.toString()))

private fun errorResult(code: String, message: String) = output(buildJsonObject {
    put("error", code)
    put("message", message)
})

private fun accessError(context: Context, write: Boolean): List<UIMessagePart>? {
    if (!isTaskProviderAvailable(context)) return errorResult("NO_PROVIDER", "Install the compatible Etar task provider.")
    val permissions = if (write) listOf(TASK_READ_PERMISSION, TASK_WRITE_PERMISSION) else listOf(TASK_READ_PERMISSION)
    if (permissions.any { ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED }) {
        return errorResult("NO_PERMISSION", "Grant task access in the assistant's local tools Calendar settings.")
    }
    return null
}

private suspend fun runTaskTool(context: Context, write: Boolean, args: kotlinx.serialization.json.JsonElement,
                                operation: (JsonObject) -> List<UIMessagePart>): List<UIMessagePart> =
    withContext(Dispatchers.IO) {
        try {
            accessError(context, write) ?: operation(args as? JsonObject
                ?: throw IllegalArgumentException("Expected an object."))
        } catch (e: SecurityException) {
            errorResult("NO_PERMISSION", "Task provider denied access: ${e.message ?: "check task permissions"}")
        } catch (e: java.time.DateTimeException) {
            errorResult("INVALID_TIME", e.message ?: "Invalid date/time.")
        } catch (e: IllegalArgumentException) {
            errorResult("INVALID_ARGUMENT", e.message ?: "Invalid task parameters.")
        } catch (e: IllegalStateException) {
            errorResult("TASK_OPERATION_FAILED", e.message ?: "Task operation failed.")
        } catch (e: android.database.SQLException) {
            errorResult("TASK_OPERATION_FAILED", e.message ?: "Task provider operation failed.")
        }
    }

internal fun buildTaskQueryTool(context: Context): Tool = Tool(
    name = "task_query",
    description = "List Etar task lists (action=list) or query tasks (action=query, default). " +
        "Includes local and synced tasks. Use list_id, task_id, status, keyword or range filters. " +
        "Without a range, includes undated tasks. Query IDs before writing.",
    parameters = {
        InputSchema.Obj(properties = buildJsonObject {
            put("action", choices("list", "query"))
            put("list_id", field("integer", "Optional task list ID."))
            put("task_id", field("integer", "Optional exact task ID."))
            put("status", choices("all", "pending", "completed"))
            put("query", field("string", "Title keyword."))
            put("range", choices("today", "week", "month", "undated"))
            put("begin", field("string", "Custom inclusive start, ISO date/time."))
            put("end", field("string", "Custom exclusive end, ISO date/time."))
            put("limit", field("integer", "Default 20, maximum 100."))
        })
    },
    execute = { args -> runTaskTool(context, false, args) { queryTasks(context, it) } }
)

internal fun buildTaskManageTool(context: Context): Tool = Tool(
    name = "task_manage",
    description = "Create, update, delete, complete or reopen an Etar task. " +
        "Create requires title. Optional list_id selects a writable list; otherwise use Etar's default or sole writable list. If multiple lists and no default, ask the user to choose before retrying with list_id. Other actions require task_id from task_query. " +
        "Update only supplied fields. Completing recurring tasks follows Etar recurrence rules. " +
        "Times use ISO-8601 in device timezone unless offset supplied. Empty start/due/reminder clears that field.",
    needsApproval = { true },
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("action", choices("create", "update", "delete", "complete", "reopen"))
                put("task_id", field("integer", "Existing task ID."))
                put("list_id", field("integer", "Optional writable list ID for create; omit for Etar default or sole writable list."))
                put("title", field("string", "Task title."))
                put("description", field("string", "Task notes."))
                put("start", field("string", "Start date/time; empty clears."))
                put("due", field("string", "Due date/time; empty clears."))
                put("all_day", field("boolean", "Date-only start/due."))
                put("priority", field("integer", "0 to 9, 0 unspecified."))
                put("reminder", field("string", "Absolute reminder date/time; empty disables."))
            },
            required = listOf("action")
        )
    },
    execute = { args -> runTaskTool(context, true, args) { manageTask(context, it) } }
)

private fun Cursor.longOrNull(index: Int): Long? = if (isNull(index)) null else getLong(index)

internal fun taskDateMillis(raw: String, allDay: Boolean, zone: ZoneId): Long {
    val parsed = parseCalendarTime(raw, zone)
    return if (allDay) parsed.toLocalDate().atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
    else parsed.toInstant().toEpochMilli()
}

private fun formatTaskDate(value: Long, allDay: Boolean, zone: ZoneId): String =
    if (allDay) Instant.ofEpochMilli(value).atZone(ZoneOffset.UTC).toLocalDate().toString()
    else Instant.ofEpochMilli(value).atZone(zone).toOffsetDateTime().withNano(0).toString()

private data class TaskBounds(val start: ZonedDateTime, val end: ZonedDateTime)

private fun taskBounds(params: JsonObject, now: ZonedDateTime): TaskBounds? {
    val range = params.string("range")
    val begin = params.string("begin")
    val end = params.string("end")
    if (begin != null || end != null) {
        require(begin != null && end != null && range == null) { "Provide both begin and end, without range." }
        val startTime = parseCalendarTime(begin, now.zone)
        val endTime = parseCalendarTime(end, now.zone)
        require(startTime.isBefore(endTime)) { "begin must be earlier than end." }
        return TaskBounds(startTime, endTime)
    }
    val today = now.toLocalDate().atStartOfDay(now.zone)
    return when (range) {
        null, "undated" -> null
        "today" -> TaskBounds(today, today.plusDays(1))
        "week" -> today.minusDays((today.dayOfWeek.value - 1).toLong()).let { TaskBounds(it, it.plusDays(7)) }
        "month" -> today.withDayOfMonth(1).let { TaskBounds(it, it.plusMonths(1)) }
        else -> throw IllegalArgumentException("Invalid task range.")
    }
}

internal fun taskOverlaps(start: Long?, due: Long?, reminder: Long?, allDay: Boolean,
                          begin: ZonedDateTime, end: ZonedDateTime): Boolean {
    val dateOnly = allDay && (start != null || due != null)
    val from = if (dateOnly) begin.toLocalDate().atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        else begin.toInstant().toEpochMilli()
    val until = if (dateOnly) {
        val date = if (end.toLocalTime() == java.time.LocalTime.MIDNIGHT) end.toLocalDate() else end.toLocalDate().plusDays(1)
        date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
    } else end.toInstant().toEpochMilli()
    val first = start ?: due ?: reminder ?: return false
    val last = due ?: start ?: reminder ?: return false
    return first < until && last >= from
}

private fun queryTasks(context: Context, params: JsonObject): List<UIMessagePart> {
    val action = params.string("action") ?: "query"
    val limit = if (params.containsKey("limit")) {
        params.string("limit")?.toIntOrNull()?.coerceIn(1, 100)
            ?: throw IllegalArgumentException("limit must be an integer.")
    } else 20
    val resolver = context.contentResolver
    if (action == "list") {
        val preferred = readEtarDefaultTarget(context, "tasklist")
        val cursor = resolver.query(listsUri, listColumns, null, null, null)
            ?: return errorResult("NO_PROVIDER", "Etar task lists are unavailable.")
        var count = 0
        var more = false
        val lists = buildJsonArray {
            cursor.use {
                while (it.moveToNext()) {
                    if (count >= limit) { more = true; break }
                    count++
                    add(buildJsonObject {
                        put("list_id", it.getLong(0))
                        put("name", it.getString(1) ?: "")
                        put("account", it.getString(2) ?: "")
                        put("account_type", it.getString(3) ?: "")
                        put("writable", it.getInt(4) == 1)
                        put("is_default", it.getLong(0) == preferred)
                    })
                }
            }
        }
        return output(buildJsonObject { put("count", lists.size); put("has_more", more); put("lists", lists) })
    }
    require(action == "query") { "Use list or query." }
    val listId = if (params.containsKey("list_id")) params.positiveId("list_id") else null
    val taskId = if (params.containsKey("task_id")) params.positiveId("task_id") else null
    val uri = (taskId?.let { ContentUris.withAppendedId(tasksUri, it) } ?: tasksUri)
        .buildUpon().apply { listId?.let { appendQueryParameter("list_id", it.toString()) } }.build()
    val zone = ZoneId.systemDefault()
    val bounds = taskBounds(params, ZonedDateTime.now(zone))
    val undated = params.string("range") == "undated"
    val status = params.string("status") ?: "all"
    require(status in setOf("all", "pending", "completed")) { "Invalid status." }
    val keyword = params.string("query")
    val cursor = resolver.query(uri, taskColumns, null, null, null)
        ?: return errorResult("NO_PROVIDER", "Etar tasks are unavailable.")
    var more = false
    var count = 0
    val tasks = buildJsonArray {
        cursor.use {
            while (it.moveToNext()) {
                val title = it.getString(2) ?: ""
                if (keyword != null && !title.contains(keyword, ignoreCase = true)) continue
                val done = it.getInt(8) == 2
                if ((status == "pending" && done) || (status == "completed" && !done)) continue
                val start = it.longOrNull(4)
                val due = it.longOrNull(5)
                val reminder = it.longOrNull(12)
                val allDay = it.getInt(6) == 1
                if (undated && (start != null || due != null || reminder != null)) continue
                if (bounds != null && !taskOverlaps(start, due, reminder, allDay, bounds.start, bounds.end)) continue
                if (count >= limit) { more = true; break }
                count++
                add(buildJsonObject {
                    put("task_id", it.getLong(0))
                    put("list_id", it.getLong(1))
                    put("title", title)
                    put("description", it.getString(3) ?: "")
                    start?.let { value -> put("start", formatTaskDate(value, allDay, zone)) }
                    due?.let { value -> put("due", formatTaskDate(value, allDay, zone)) }
                    put("all_day", allDay)
                    put("status", if (done) "completed" else if (it.getInt(8) == 1) "in_progress" else "pending")
                    put("priority", it.getInt(9))
                    it.getString(10)?.let { rule -> put("rrule", rule) }
                    reminder?.let { value -> put("reminder", formatTaskDate(value, false, zone)) }
                    put("writable", it.getInt(13) == 1)
                })
            }
        }
    }
    return output(buildJsonObject {
        put("count", tasks.size); put("has_more", more); put("tasks", tasks)
    })
}

private fun manageTask(context: Context, params: JsonObject): List<UIMessagePart> {
    val action = params.string("action")
    require(action in setOf("create", "update", "delete", "complete", "reopen")) {
        "Use create, update, delete, complete or reopen."
    }
    val resolver = context.contentResolver
    val create = action == "create"
    val allowed = when (action) {
        "create" -> setOf("action", "list_id", "title", "description", "start", "due", "all_day", "priority", "reminder")
        "update" -> setOf("action", "task_id", "title", "description", "start", "due", "all_day", "priority", "reminder")
        else -> setOf("action", "task_id")
    }
    require(params.keys.all { it in allowed }) { "Unexpected fields for this action." }
    val id = if (create) null else params.positiveId("task_id")
    val uri = id?.let { ContentUris.withAppendedId(tasksUri, it) } ?: tasksUri
    val values = ContentValues()
    if (create) {
        val target = if (params.containsKey("list_id")) params.positiveId("list_id") else {
            val cursor = resolver.query(listsUri, arrayOf("_id", "writable"), null, null, null)
                ?: return errorResult("NO_PROVIDER", "Etar task lists are unavailable.")
            val candidates = buildList {
                cursor.use { while (it.moveToNext()) if (it.getInt(1) == 1) add(it.getLong(0)) }
            }
            resolveDefaultTarget(candidates, readEtarDefaultTarget(context, "tasklist"))
                ?: return if (candidates.isEmpty()) {
                    errorResult("NO_LIST", "No writable task list. Add one in Etar settings.")
                } else {
                    errorResult("CHOOSE_LIST", "No default task list is set. List task lists using task_query (action=list), ask the user to choose, then retry with list_id.")
                }
        }
        values.put("list_id", target)
        require(params.containsKey("title")) { "title is required." }
    }
    if (create || action == "update") {
        val zone = ZoneId.systemDefault()
        val existingAllDay = if (!create) {
            val cursor = resolver.query(uri, arrayOf("is_allday", "writable"), null, null, null)
                ?: return errorResult("NO_PROVIDER", "Etar task provider is unavailable.")
            cursor.use {
                if (!it.moveToFirst()) return errorResult("NOT_FOUND", "Task not found; query again.")
                if (it.getInt(1) != 1) return errorResult("READ_ONLY", "Task is not writable.")
                it.getInt(0) == 1
            }
        } else false
        val allDay = if (params.containsKey("all_day")) params.boolean("all_day") else existingAllDay
        if (params.containsKey("all_day")) values.put("is_allday", if (allDay) 1 else 0)
        for (key in listOf("title", "description")) {
            if (!params.containsKey(key)) continue
            val text = params.text(key)
            if (key == "title") require(text.isNotBlank()) { "title cannot be blank." }
            values.put(key, text)
        }
        if (params.containsKey("priority")) {
            val priority = params.string("priority")?.toIntOrNull()
            require(priority != null && priority in 0..9) { "priority must be 0..9." }
            values.put("priority", priority)
        }
        for ((key, column) in listOf("start" to "dtstart", "due" to "due", "reminder" to "alarm_at")) {
            if (!params.containsKey(key)) continue
            val raw = if (params[key] == JsonNull) "" else params.text(key)
            if (raw.isBlank()) values.putNull(column)
            else values.put(column, taskDateMillis(raw, allDay && key != "reminder", zone))
        }
        if (create) values.put("tz", zone.id)
        require(values.size() > 0) { "Supply at least one field to update." }
    }
    if (action == "complete" || action == "reopen") values.put("status", if (action == "complete") 2 else 0)
    val resultId = if (create) {
        resolver.insert(uri, values)?.let { ContentUris.parseId(it) }
            ?: return errorResult("WRITE_FAILED", "Task was not created.")
    } else {
        val count = if (action == "delete") resolver.delete(uri, null, null)
            else resolver.update(uri, values, null, null)
        if (count != 1) return errorResult("WRITE_FAILED", "Expected one affected task; got $count.")
        requireNotNull(id)
    }
    return output(buildJsonObject {
        put("success", true); put("action", action ?: ""); put("task_id", resultId)
        if (create) put("list_id", values.getAsLong("list_id"))
        if (action == "complete") put("note", "Recurring tasks may advance to their next occurrence. Query to confirm current status.")
    })
}
