package me.rerere.rikkahub.data.ai.tools.local

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CalendarContract
import androidx.core.content.ContextCompat
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime

internal fun buildCalendarTool(context: Context): Tool = Tool(
    name = "calendar",
    description = """
        Manage device calendar events. Always specify action: list calendars, query events, create, update or delete.
        For a request to create an event, use action=create directly with title and start; do not query instead of creating.
        End defaults to one hour after start (one day for all-day events).
        Omit calendar_id to use the Etar default or only writable visible calendar. If there are multiple and no default, ask the user to choose.
        Update/delete require event_id from query; update only supplied fields. Recurring events and exceptions cannot be modified or deleted.
        Query uses begin/end or range (today/week/month), optionally calendar_id and title keyword.
        Times are ISO-8601 date/date-time or epoch milliseconds; local times use the device timezone '${ZoneId.systemDefault()}'.
        Reads need calendar read permission; writes require read/write permission and approval.
        A read result never creates an event. Report a write as successful only if its result has success=true.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("action", calendarActionSchema("list", "query", "create", "update", "delete"))
                put("calendar_id", calendarField("integer", "Query filter or optional writable destination for create."))
                put("event_id", calendarField("integer", "Existing event ID for update/delete."))
                put("begin", calendarField("string", "Query start inclusive, ISO-8601."))
                put("end", calendarField("string", "Query end exclusive or event end time, ISO-8601."))
                put("range", calendarActionSchema("today", "week", "month"))
                put("query", calendarField("string", "Title keyword for query."))
                put("limit", calendarField("integer", "Maximum query results; default 20, maximum 100."))
                put("title", calendarField("string", "Event title, required for create."))
                put("description", calendarField("string", "Event notes."))
                put("location", calendarField("string", "Event location."))
                put("start", calendarField("string", "Event start time, required for create, ISO-8601."))
                put("all_day", calendarField("boolean", "All-day event."))
            },
            required = listOf("action"),
        )
    },
    needsApproval = ::scheduleNeedsApproval,
    execute = { args ->
        val params = args as? JsonObject
            ?: return@Tool calendarError("INVALID_ARGUMENT", "Expected an object.")
        if (!validCalendarArguments(params)) {
            return@Tool calendarError("INVALID_ARGUMENT", "Specify a valid action and only its applicable fields.")
        }
        when (scheduleAction(params)) {
            "list", "query" -> queryCalendar(context, params)
            "create", "update", "delete" -> manageCalendar(context, params)
            else -> calendarError("INVALID_ACTION", "Specify list, query, create, update or delete.")
        }
    },
)

private fun queryCalendar(context: Context, params: JsonObject): List<UIMessagePart> {
    if (!hasCalendarReadPermission(context)) {
        val payload = buildJsonObject {
            put("error", "NO_PERMISSION")
            put(
                "message",
                "Calendar read permission is not granted. Please ask the user to enable " +
                    "the calendar permission in the assistant's local tools settings."
            )
        }
        return listOf(UIMessagePart.Text(payload.toString()))
    }

    when (scheduleAction(params)) {
        "list" -> return listDeviceCalendars(context)
        "query" -> Unit
        else -> return calendarError("INVALID_ACTION", "Use list or query.")
    }
    val calendarId = params.calendarString("calendar_id")?.toLongOrNull()
    if (params.containsKey("calendar_id") && (calendarId == null || calendarId <= 0)) {
        return calendarError("INVALID_CALENDAR", "calendar_id must be a positive integer.")
    }
    val limit = params["limit"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()?.coerceIn(1, 100) ?: 20
    val query = params["query"]?.jsonPrimitive?.contentOrNull

    val now = ZonedDateTime.now()
    val zone = now.zone
    val beginRaw = params["begin"]?.jsonPrimitive?.contentOrNull
    val endRaw = params["end"]?.jsonPrimitive?.contentOrNull
    val rangePreset = params["range"]?.jsonPrimitive?.contentOrNull ?: "today"

    val startTime: ZonedDateTime
    val endTime: ZonedDateTime
    try {
        startTime = if (beginRaw != null) {
            parseCalendarTime(beginRaw, zone)
        } else when (rangePreset) {
            "week" -> now.toLocalDate().atStartOfDay(zone).minusDays(now.dayOfWeek.value.toLong() - 1)
            "month" -> now.toLocalDate().withDayOfMonth(1).atStartOfDay(zone)
            else -> now.toLocalDate().atStartOfDay(zone)
        }
        endTime = if (endRaw != null) {
            parseCalendarTime(endRaw, zone)
        } else if (beginRaw != null) {
            startTime.toLocalDate().plusDays(1).atStartOfDay(zone)
        } else when (rangePreset) {
            "week" -> startTime.plusDays(7)
            "month" -> startTime.plusMonths(1)
            else -> now.toLocalDate().plusDays(1).atStartOfDay(zone)
        }
    } catch (e: Exception) {
        val payload = buildJsonObject {
            put("error", "INVALID_TIME")
            put("message", e.message ?: "Invalid time format for begin/end.")
        }
        return listOf(UIMessagePart.Text(payload.toString()))
    }

    if (!startTime.isBefore(endTime)) {
        val payload = buildJsonObject {
            put("error", "INVALID_RANGE")
            put("message", "begin must be earlier than end.")
        }
        return listOf(UIMessagePart.Text(payload.toString()))
    }

    val startMs = startTime.toInstant().toEpochMilli()
    val endMs = endTime.toInstant().toEpochMilli()

    val projection = arrayOf(
        CalendarContract.Instances.EVENT_ID,
        CalendarContract.Instances.TITLE,
        CalendarContract.Instances.DESCRIPTION,
        CalendarContract.Instances.EVENT_LOCATION,
        CalendarContract.Instances.BEGIN,
        CalendarContract.Instances.END,
        CalendarContract.Instances.ALL_DAY,
        CalendarContract.Instances.CALENDAR_DISPLAY_NAME,
        CalendarContract.Instances.CALENDAR_ID,
    )

    val clauses = mutableListOf<String>()
    val arguments = mutableListOf<String>()
    if (query != null) {
        clauses += "${CalendarContract.Instances.TITLE} LIKE ?"
        arguments += "%$query%"
    }
    if (calendarId != null) {
        clauses += "${CalendarContract.Instances.CALENDAR_ID} = ?"
        arguments += calendarId.toString()
    }
    val selection = clauses.takeIf { it.isNotEmpty() }?.joinToString(" AND ")
    val selectionArgs = arguments.takeIf { it.isNotEmpty() }?.toTypedArray()

    val uri = CalendarContract.Instances.CONTENT_URI.buildUpon()
        .appendPath(startMs.toString())
        .appendPath(endMs.toString())
        .build()

    val events = buildJsonArray {
        context.contentResolver.query(
            uri,
            projection,
            selection,
            selectionArgs,
            "${CalendarContract.Instances.BEGIN} ASC"
        )?.use { cursor ->
            var count = 0
            while (cursor.moveToNext() && count < limit) {
                add(buildJsonObject {
                    put("event_id", cursor.getLong(0))
                    put("title", cursor.getString(1) ?: "")
                    put("description", cursor.getString(2) ?: "")
                    put("location", cursor.getString(3) ?: "")
                    val dtStart = cursor.getLong(4)
                    val dtEnd = cursor.getLong(5)
                    val allDay = cursor.getInt(6) == 1
                    if (allDay) {
                        put("start", Instant.ofEpochMilli(dtStart).atZone(ZoneOffset.UTC).toLocalDate().toString())
                        put(
                            "end",
                            if (dtEnd > 0) {
                                Instant.ofEpochMilli(dtEnd).atZone(ZoneOffset.UTC).toLocalDate().toString()
                            } else {
                                ""
                            }
                        )
                    } else {
                        put("start", Instant.ofEpochMilli(dtStart).atZone(zone).withNano(0).toString())
                        put(
                            "end",
                            if (dtEnd > 0) {
                                Instant.ofEpochMilli(dtEnd).atZone(zone).withNano(0).toString()
                            } else {
                                ""
                            }
                        )
                    }
                    put("all_day", allDay)
                    put("calendar", cursor.getString(7) ?: "")
                    put("calendar_id", cursor.getLong(8))
                })
                count++
            }
        }
    }

    val payload = buildJsonObject {
        put("action", "query")
        put("read_only", true)
        put("range_start", startTime.withNano(0).toString())
        put("range_end", endTime.withNano(0).toString())
        put("count", events.size)
        put("events", events)
    }
    return listOf(UIMessagePart.Text(payload.toString()))
}

private fun manageCalendar(context: Context, params: JsonObject): List<UIMessagePart> {
    if (!hasCalendarWritePermission(context)) {
        val payload = buildJsonObject {
            put("error", "NO_PERMISSION")
            put(
                "message",
                "Calendar write permission is not granted. Please ask the user to enable " +
                    "the calendar permission in the assistant's local tools settings."
            )
        }
        return listOf(UIMessagePart.Text(payload.toString()))
    }

    when (params.calendarString("action")) {
        "update", "delete" -> return modifyExistingEvent(context, params)
        "create" -> Unit
        else -> return calendarError("INVALID_ACTION", "Use create, update or delete.")
    }
    if (params.containsKey("event_id")) return calendarError("INVALID_ARGUMENT", "event_id is not used for create.")
    val title = params["title"]?.jsonPrimitive?.contentOrNull
    val startRaw = params["start"]?.jsonPrimitive?.contentOrNull
    val endRaw = params["end"]?.jsonPrimitive?.contentOrNull
    val allDay = params["all_day"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false

    if (title.isNullOrBlank() || startRaw.isNullOrBlank()) {
        val payload = buildJsonObject {
            put("error", "MISSING_REQUIRED")
            put("message", "Both 'title' and 'start' are required.")
        }
        return listOf(UIMessagePart.Text(payload.toString()))
    }

    val zone = ZoneId.systemDefault()
    val startTime: ZonedDateTime
    val endTime: ZonedDateTime
    try {
        startTime = parseCalendarTime(startRaw, zone)
        endTime = if (endRaw != null) {
            parseCalendarTime(endRaw, zone)
        } else if (allDay) {
            startTime.toLocalDate().plusDays(1).atStartOfDay(zone)
        } else {
            startTime.plusHours(1)
        }
    } catch (e: Exception) {
        val payload = buildJsonObject {
            put("error", "INVALID_TIME")
            put("message", e.message ?: "Invalid time format.")
        }
        return listOf(UIMessagePart.Text(payload.toString()))
    }

    if (!startTime.isBefore(endTime)) {
        val payload = buildJsonObject {
            put("error", "INVALID_RANGE")
            put("message", "end must be later than start.")
        }
        return listOf(UIMessagePart.Text(payload.toString()))
    }

    val description = params["description"]?.jsonPrimitive?.contentOrNull ?: ""
    val location = params["location"]?.jsonPrimitive?.contentOrNull ?: ""

    val eventStartMillis: Long
    val eventEndMillis: Long
    val eventTimeZone: String
    if (allDay) {
        val startDate = startTime.toLocalDate()
        val endDate = endTime.toLocalDate()
        if (!startDate.isBefore(endDate)) {
            val payload = buildJsonObject {
                put("error", "INVALID_RANGE")
                put("message", "all-day event end date must be later than start date.")
            }
            return listOf(UIMessagePart.Text(payload.toString()))
        }
        eventStartMillis = startDate.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        eventEndMillis = endDate.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        eventTimeZone = "UTC"
    } else {
        eventStartMillis = startTime.toInstant().toEpochMilli()
        eventEndMillis = endTime.toInstant().toEpochMilli()
        eventTimeZone = zone.id
    }

    val requestedCalendar = params.calendarString("calendar_id")?.toLongOrNull()
    if (params.containsKey("calendar_id") && (requestedCalendar == null || requestedCalendar <= 0 || !isWritableCalendar(context, requestedCalendar))) {
        return calendarError("INVALID_CALENDAR", "Choose a writable calendar ID from calendar (action=list).")
    }
    val calendarId = requestedCalendar ?: run {
        val candidates = writableVisibleCalendarIds(context)
        val preferred = readEtarDefaultTarget(context, "calendar")
        resolveDefaultTarget(candidates, preferred) ?: return if (candidates.isEmpty()) {
            calendarError("NO_CALENDAR", "No writable visible calendar. Add or enable one in calendar settings.")
        } else {
            calendarError("CHOOSE_CALENDAR", "No default calendar is set. List calendars using calendar (action=list), ask the user to choose, then retry with calendar_id.")
        }
    }

    val values = ContentValues().apply {
        put(CalendarContract.Events.CALENDAR_ID, calendarId)
        put(CalendarContract.Events.TITLE, title)
        put(CalendarContract.Events.DESCRIPTION, description)
        put(CalendarContract.Events.EVENT_LOCATION, location)
        put(CalendarContract.Events.DTSTART, eventStartMillis)
        put(CalendarContract.Events.DTEND, eventEndMillis)
        put(CalendarContract.Events.EVENT_TIMEZONE, eventTimeZone)
        if (allDay) {
            put(CalendarContract.Events.ALL_DAY, 1)
        }
    }

    val uri = context.contentResolver.insert(CalendarContract.Events.CONTENT_URI, values)
    if (uri == null) {
        val payload = buildJsonObject {
            put("error", "INSERT_FAILED")
            put("message", "Failed to insert calendar event.")
        }
        return listOf(UIMessagePart.Text(payload.toString()))
    }

    val eventId = ContentUris.parseId(uri)
    val payload = buildJsonObject {
        put("success", true)
        put("action", "create")
        put("event_id", eventId)
        put("calendar_id", calendarId)
        put("title", title)
        put("start", startTime.withNano(0).toString())
        put("end", endTime.withNano(0).toString())
        put("all_day", allDay)
        put("location", location)
    }
    return listOf(UIMessagePart.Text(payload.toString()))
}

private fun hasCalendarReadPermission(context: Context): Boolean =
    ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED

private fun hasCalendarWritePermission(context: Context): Boolean =
    ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED &&
        ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_CALENDAR) == PackageManager.PERMISSION_GRANTED

private fun writableVisibleCalendarIds(context: Context): List<Long> {
    val selection = "${CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL} >= ? AND ${CalendarContract.Calendars.VISIBLE} = 1"
    return buildList {
        context.contentResolver.query(
            CalendarContract.Calendars.CONTENT_URI,
            arrayOf(CalendarContract.Calendars._ID),
            selection,
            arrayOf(CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR.toString()),
            null
        )?.use { cursor -> while (cursor.moveToNext()) add(cursor.getLong(0)) }
    }
}

internal fun parseCalendarTime(raw: String, zone: ZoneId): ZonedDateTime {
    val text = raw.trim()
    text.toLongOrNull()?.let { return Instant.ofEpochMilli(it).atZone(zone) }
    runCatching { return OffsetDateTime.parse(text).atZoneSameInstant(zone) }
    runCatching { return Instant.parse(text).atZone(zone) }
    runCatching { return LocalDateTime.parse(text).atZone(zone) }
    runCatching { return LocalDate.parse(text).atStartOfDay(zone) }
    error("Invalid time format: '$raw'. Use ISO-8601 date/date-time or epoch milliseconds.")
}


private fun calendarField(type: String, description: String) = buildJsonObject {
    put("type", type)
    put("description", description)
}

private fun calendarActionSchema(vararg actions: String) = buildJsonObject {
    put("type", "string")
    put("enum", buildJsonArray { actions.forEach { add(it) } })
}

private fun JsonObject.calendarString(key: String): String? =
    (get(key) as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull

private fun calendarError(code: String, message: String): List<UIMessagePart> =
    listOf(UIMessagePart.Text(buildJsonObject {
        put("error", code)
        put("message", message)
    }.toString()))

private fun listDeviceCalendars(context: Context): List<UIMessagePart> {
    val c = CalendarContract.Calendars.CONTENT_URI
    val projection = arrayOf(
        CalendarContract.Calendars._ID,
        CalendarContract.Calendars.CALENDAR_DISPLAY_NAME,
        CalendarContract.Calendars.ACCOUNT_NAME,
        CalendarContract.Calendars.ACCOUNT_TYPE,
        CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL,
        CalendarContract.Calendars.VISIBLE,
        CalendarContract.Calendars.SYNC_EVENTS,
        CalendarContract.Calendars.IS_PRIMARY,
    )
    val preferred = readEtarDefaultTarget(context, "calendar")
    val calendars = buildJsonArray {
        context.contentResolver.query(c, projection, null, null, null)?.use { cursor ->
            while (cursor.moveToNext()) {
                add(buildJsonObject {
                    put("calendar_id", cursor.getLong(0))
                    put("name", cursor.getString(1) ?: "")
                    put("account", cursor.getString(2) ?: "")
                    put("account_type", cursor.getString(3) ?: "")
                    put("writable", cursor.getInt(4) >= CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR)
                    put("visible", cursor.getInt(5) == 1)
                    put("sync_events", cursor.getInt(6) == 1)
                    put("primary", cursor.getInt(7) == 1)
                    put("is_default", cursor.getLong(0) == preferred)
                })
            }
        }
    }
    return listOf(UIMessagePart.Text(buildJsonObject {
        put("action", "list")
        put("read_only", true)
        put("calendars", calendars)
        put("count", calendars.size)
    }.toString()))
}

private fun isWritableCalendar(context: Context, calendarId: Long): Boolean =
    context.contentResolver.query(
        ContentUris.withAppendedId(CalendarContract.Calendars.CONTENT_URI, calendarId),
        arrayOf(CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL),
        null, null, null
    )?.use { it.moveToFirst() && it.getInt(0) >= CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR } ?: false

private data class ExistingCalendarEvent(
    val calendarId: Long,
    val title: String,
    val start: Long,
    val end: Long?,
    val allDay: Boolean,
    val recurring: Boolean,
)

private fun modifyExistingEvent(context: Context, params: JsonObject): List<UIMessagePart> {
    val action = params.calendarString("action")
    val eventId = params.calendarString("event_id")?.toLongOrNull()
        ?.takeIf { it > 0 } ?: return calendarError("INVALID_EVENT", "A positive event_id from calendar (action=query) is required.")
    if (params.containsKey("calendar_id")) {
        return calendarError("INVALID_ARGUMENT", "Changing an event's calendar is not supported.")
    }
    val uri = ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, eventId)
    val projection = arrayOf(
        CalendarContract.Events.CALENDAR_ID,
        CalendarContract.Events.TITLE,
        CalendarContract.Events.DTSTART,
        CalendarContract.Events.DTEND,
        CalendarContract.Events.ALL_DAY,
        CalendarContract.Events.RRULE,
        CalendarContract.Events.RDATE,
        CalendarContract.Events.ORIGINAL_ID,
        CalendarContract.Events.ORIGINAL_SYNC_ID,
        CalendarContract.Events.DELETED,
        CalendarContract.Events.EXRULE,
        CalendarContract.Events.EXDATE,
    )
    return try {
        val event = context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst() || cursor.getInt(9) != 0) null else ExistingCalendarEvent(
                calendarId = cursor.getLong(0),
                title = cursor.getString(1) ?: "",
                start = cursor.getLong(2),
                end = if (cursor.isNull(3)) null else cursor.getLong(3),
                allDay = cursor.getInt(4) == 1,
                recurring = !cursor.getString(5).isNullOrBlank() ||
                    !cursor.getString(6).isNullOrBlank() || !cursor.isNull(7) ||
                    !cursor.getString(8).isNullOrBlank() ||
                    !cursor.getString(10).isNullOrBlank() || !cursor.getString(11).isNullOrBlank(),
            )
        } ?: return calendarError("EVENT_NOT_FOUND", "No event matches this ID.")
        if (!isWritableCalendar(context, event.calendarId)) {
            return calendarError("READ_ONLY", "The event's calendar is not writable.")
        }
        if (event.recurring) {
            return calendarError("RECURRING_EVENT", "Use your calendar app to edit or delete recurring events and exceptions.")
        }
        val editable = listOf("title", "description", "location", "start", "end", "all_day")
        if (action == "delete" && editable.any { params.containsKey(it) }) {
            return calendarError("INVALID_ARGUMENT", "Delete accepts only action and event_id.")
        }
        val count = if (action == "delete") {
            context.contentResolver.delete(uri, null, null)
        } else {
            val values = ContentValues()
            for ((key, column) in listOf(
                "title" to CalendarContract.Events.TITLE,
                "description" to CalendarContract.Events.DESCRIPTION,
                "location" to CalendarContract.Events.EVENT_LOCATION,
            )) {
                if (!params.containsKey(key)) continue
                val value = params.calendarString(key) ?: return calendarError("INVALID_ARGUMENT", "$key must be a string.")
                if (key == "title" && value.isBlank()) return calendarError("INVALID_ARGUMENT", "Title cannot be blank.")
                values.put(column, value)
            }
            val allDay = if (params.containsKey("all_day")) {
                params.calendarString("all_day")?.toBooleanStrictOrNull()
                    ?: return calendarError("INVALID_ARGUMENT", "all_day must be a boolean.")
            } else event.allDay
            val startRaw = params.calendarString("start")
            val endRaw = params.calendarString("end")
            if ((params.containsKey("start") && startRaw == null) || (params.containsKey("end") && endRaw == null)) {
                return calendarError("INVALID_TIME", "start/end must be valid date/time strings.")
            }
            if (allDay != event.allDay && (startRaw == null || endRaw == null)) {
                return calendarError("INVALID_TIME", "Changing all_day requires both start and end.")
            }
            if (startRaw != null || endRaw != null || allDay != event.allDay) {
                val zone = ZoneId.systemDefault()
                fun millis(raw: String): Long {
                    val parsed = parseCalendarTime(raw, zone)
                    return if (allDay) parsed.toLocalDate().atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
                    else parsed.toInstant().toEpochMilli()
                }
                val start = startRaw?.let(::millis) ?: event.start
                val end = endRaw?.let(::millis) ?: event.end
                    ?: return calendarError("INVALID_TIME", "An end time is required for this event.")
                if (end <= start) return calendarError("INVALID_RANGE", "end must be later than start.")
                values.put(CalendarContract.Events.DTSTART, start)
                values.put(CalendarContract.Events.DTEND, end)
                values.put(CalendarContract.Events.ALL_DAY, if (allDay) 1 else 0)
                if (allDay != event.allDay) values.put(CalendarContract.Events.EVENT_TIMEZONE, if (allDay) "UTC" else zone.id)
            }
            if (values.size() == 0) return calendarError("INVALID_ARGUMENT", "Supply at least one field to update.")
            context.contentResolver.update(uri, values, null, null)
        }
        if (count != 1) return calendarError("WRITE_FAILED", "Expected one affected event; got $count.")
        listOf(UIMessagePart.Text(buildJsonObject {
            put("success", true)
            put("action", action ?: "")
            put("event_id", eventId)
            put("calendar_id", event.calendarId)
            put("title", params.calendarString("title") ?: event.title)
        }.toString()))
    } catch (e: SecurityException) {
        calendarError("NO_PERMISSION", e.message ?: "Calendar access denied.")
    } catch (e: IllegalArgumentException) {
        calendarError("INVALID_ARGUMENT", e.message ?: "Invalid event data.")
    } catch (e: java.time.DateTimeException) {
        calendarError("INVALID_TIME", e.message ?: "Invalid date/time.")
    } catch (e: IllegalStateException) {
        calendarError("WRITE_FAILED", e.message ?: "Calendar operation failed.")
    }
}
