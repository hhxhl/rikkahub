package me.rerere.rikkahub.data.ai.tools.local

import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.AlarmClock
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart

private val alarmActions = listOf(
    "set_alarm", "dismiss_alarm", "snooze_alarm", "show_alarms",
    "set_timer", "dismiss_timer", "show_timers",
)

internal fun buildAlarmControlTool(context: Context): Tool = Tool(
    name = "alarm_control",
    description = "Use system clock. Set alarm(time, date if specified, days for repeat); dismiss alarm(label or time; omit to let clock select); snooze ringing alarm(minutes); show alarms; set timer(seconds); dismiss expired timers; show timers to cancel running ones. Report request, not confirmed result.",
    parameters = {
        InputSchema.Obj(properties = buildJsonObject {
            put("action", buildJsonObject {
                put("type", "string")
                put("enum", buildJsonArray { alarmActions.forEach { add(it) } })
            })
            put("time", buildJsonObject {
                put("type", "string")
                put("description", "HH:mm local 24-hour; set/dismiss alarm")
            })
            put("date", buildJsonObject {
                put("type", "string")
                put("description", "YYYY-MM-DD for explicit one-time alarm date (today/tomorrow); must be next occurrence")
            })
            put("days", buildJsonObject {
                put("type", "array")
                put("items", buildJsonObject {
                    put("type", "integer")
                    put("minimum", 1)
                    put("maximum", 7)
                })
                put("description", "Repeat weekdays: 1 Mon to 7 Sun; set_alarm only")
            })
            put("label", buildJsonObject {
                put("type", "string")
                put("description", "Set alarm/timer label or dismiss alarm by label")
            })
            put("seconds", buildJsonObject {
                put("type", "integer")
                put("description", "Timer length 1-86400")
            })
            put("minutes", buildJsonObject {
                put("type", "integer")
                put("description", "Snooze duration; optional")
            })
        }, required = listOf("action"))
    },
    execute = { args ->
        val result = try {
            val request = parseAlarmRequest(args.jsonObject)
            val intent = when (request.action) {
                "set_alarm" -> Intent(AlarmClock.ACTION_SET_ALARM).apply {
                    val time = checkNotNull(request.time)
                    putExtra(AlarmClock.EXTRA_HOUR, time.hour)
                    putExtra(AlarmClock.EXTRA_MINUTES, time.minute)
                    request.label?.let { putExtra(AlarmClock.EXTRA_MESSAGE, it) }
                    if (request.days.isNotEmpty()) {
                        putIntegerArrayListExtra(AlarmClock.EXTRA_DAYS, ArrayList(request.days.map(::androidAlarmDay)))
                    }
                    putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                }
                "dismiss_alarm" -> Intent(AlarmClock.ACTION_DISMISS_ALARM).apply {
                    if (request.label != null) {
                        putExtra(AlarmClock.EXTRA_ALARM_SEARCH_MODE, AlarmClock.ALARM_SEARCH_MODE_LABEL)
                        putExtra(AlarmClock.EXTRA_MESSAGE, request.label)
                    } else if (request.time != null) {
                        putExtra(AlarmClock.EXTRA_ALARM_SEARCH_MODE, AlarmClock.ALARM_SEARCH_MODE_TIME)
                        putExtra(AlarmClock.EXTRA_HOUR, request.time.hour)
                        putExtra(AlarmClock.EXTRA_MINUTES, request.time.minute)
                        putExtra(AlarmClock.EXTRA_IS_PM, request.time.hour >= 12)
                    }
                }
                "snooze_alarm" -> Intent(AlarmClock.ACTION_SNOOZE_ALARM).apply {
                    request.minutes?.let { putExtra(AlarmClock.EXTRA_ALARM_SNOOZE_DURATION, it) }
                }
                "show_alarms" -> Intent(AlarmClock.ACTION_SHOW_ALARMS)
                "set_timer" -> Intent(AlarmClock.ACTION_SET_TIMER).apply {
                    putExtra(AlarmClock.EXTRA_LENGTH, checkNotNull(request.seconds))
                    request.label?.let { putExtra(AlarmClock.EXTRA_MESSAGE, it) }
                    putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                }
                "dismiss_timer" -> {
                    check(Build.VERSION.SDK_INT >= 28) { "Dismissing expired timers requires Android 9+" }
                    Intent(AlarmClock.ACTION_DISMISS_TIMER)
                }
                "show_timers" -> {
                    check(Build.VERSION.SDK_INT >= 28) { "Showing timers requires Android 9+" }
                    Intent(AlarmClock.ACTION_SHOW_TIMERS)
                }
                else -> error("Unknown alarm action")
            }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            check(intent.resolveActivity(context.packageManager) != null) {
                "No installed clock app supports this action"
            }
            context.startActivity(intent)
            buildJsonObject {
                put("status", "requested")
                put("action", request.action)
                if (request.action == "dismiss_timer") {
                    put("scope", "expired_timers_only")
                }
            }
        } catch (e: Exception) {
            buildJsonObject { put("error", e.message ?: e.javaClass.simpleName) }
        }
        listOf(UIMessagePart.Text(result.toString()))
    }
)

internal data class AlarmRequest(
    val action: String,
    val time: LocalTime?,
    val days: List<Int>,
    val label: String?,
    val seconds: Int?,
    val minutes: Int?,
)

internal fun parseAlarmRequest(
    args: JsonObject,
    now: LocalDateTime = LocalDateTime.now(),
): AlarmRequest {
    fun string(key: String): String? = args[key]?.let {
        require(it is JsonPrimitive && it.isString) { "$key must be a string" }
        it.content.trim().also { value -> require(value.isNotEmpty()) { "$key must not be empty" } }
    }
    fun integer(key: String): Int? = args[key]?.let {
        require(it is JsonPrimitive && !it.isString && it.intOrNull != null) { "$key must be an integer" }
        it.int
    }
    val action = string("action")
    require(action != null && action in alarmActions) { "Unknown alarm action" }
    val allowed = when (action) {
        "set_alarm" -> setOf("time", "date", "days", "label")
        "dismiss_alarm" -> setOf("time", "label")
        "snooze_alarm" -> setOf("minutes")
        "set_timer" -> setOf("seconds", "label")
        else -> emptySet()
    }
    require(args.keys.all { it == "action" || it in allowed }) { "Unsupported parameter for $action" }
    val time = string("time")?.let {
        require(Regex("(?:[01][0-9]|2[0-3]):[0-5][0-9]").matches(it)) { "time must be HH:mm (24-hour)" }
        LocalTime.parse(it)
    }
    val days = args["days"]?.let { value ->
        require(value is JsonArray) { "days must be an array of integers 1-7" }
        value.map {
            require(it is JsonPrimitive && !it.isString && it.intOrNull?.let { day -> day in 1..7 } == true) { "days must contain integers 1-7" }
            it.int
        }.distinct().sorted()
    }.orEmpty()
    val label = string("label")
    val seconds = integer("seconds")
    val minutes = integer("minutes")
    if (action == "set_alarm") {
        require(time != null) { "time is required" }
        string("date")?.let {
            require(days.isEmpty()) { "date is for a one-time alarm only" }
            val requestedDate = LocalDate.parse(it)
            require(requestedDate == nextAlarmDate(now, time)) {
                "System clock only supports the next occurrence of a one-time alarm; use a calendar reminder for a later date"
            }
        }
    }
    if (action == "dismiss_alarm") {
        require(time == null || label == null) { "Use either time or label to dismiss an alarm" }
    }
    if (action == "set_timer") require(seconds != null && seconds in 1..86400) { "seconds must be 1-86400" }
    if (minutes != null) require(minutes in 1..1440) { "minutes must be 1-1440" }
    return AlarmRequest(action, time, days, label, seconds, minutes)
}

internal fun nextAlarmDate(now: LocalDateTime, time: LocalTime): LocalDate =
    if (time > now.toLocalTime()) now.toLocalDate() else now.toLocalDate().plusDays(1)

// ISO Monday=1 ... Sunday=7; java.util.Calendar Sunday=1 ... Saturday=7.
internal fun androidAlarmDay(isoDay: Int): Int = isoDay % 7 + 1
