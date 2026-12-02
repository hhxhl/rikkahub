package me.rerere.rikkahub.data.ai.tools.local

import java.time.LocalDateTime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class AlarmControlToolTest {
    private val now = LocalDateTime.parse("2026-12-02T08:00:00")
    private fun parse(input: String) = parseAlarmRequest(Json.parseToJsonElement(input).jsonObject, now)

    @Test fun repeatDaysUseIsoWeekdays() {
        val request = parse("""{"action":"set_alarm","time":"06:30","days":[1,2,3,4,5,1]}""")
        assertEquals(listOf(1,2,3,4,5), request.days)
        assertEquals(listOf(2,3,4,5,6), request.days.map(::androidAlarmDay))
        assertEquals(1, androidAlarmDay(7))
    }

    @Test fun oneTimeDateMustMatchNextOccurrence() {
        assertEquals(7, parse("""{"action":"set_alarm","time":"07:00","date":"2026-12-03"}""").time?.hour)
        assertEquals(9, parse("""{"action":"set_alarm","time":"09:00","date":"2026-12-02"}""").time?.hour)
        assertTrue(runCatching { parse("""{"action":"set_alarm","time":"09:00","date":"2026-12-03"}""") }.isFailure)
        assertTrue(runCatching { parse("""{"action":"set_alarm","time":"07:00","date":"2026-12-04"}""") }.isFailure)
    }

    @Test fun rejectsInvalidOrAmbiguousArguments() {
        for (input in listOf(
            """{"action":"set_alarm","time":"24:00"}""",
            """{"action":"set_alarm","time":"07:00","days":[0]}""",
            """{"action":"set_timer","seconds":0}""",
            """{"action":"set_timer","seconds":86401}""",
            """{"action":"dismiss_alarm","time":"07:00","label":"work"}""",
            """{"action":"dismiss_timer","seconds":30}""",
        )) assertTrue(input, runCatching { parse(input) }.isFailure)
        assertEquals(600, parse("""{"action":"set_timer","seconds":600}""").seconds)
    }
}
