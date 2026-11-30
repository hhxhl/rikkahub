package me.rerere.rikkahub.data.ai.tools.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime

class TaskToolTest {
    private val zone = ZoneId.of("Asia/Tokyo")

    @Test fun `all day task is encoded in UTC midnight`() {
        assertEquals(Instant.parse("2026-12-02T00:00:00Z").toEpochMilli(),
            taskDateMillis("2026-12-02", true, zone))
        assertEquals(Instant.parse("2026-12-01T15:00:00Z").toEpochMilli(),
            taskDateMillis("2026-12-02", false, zone))
    }

    @Test fun `dated query includes overlapping ranges but excludes undated tasks`() {
        val begin = ZonedDateTime.parse("2026-12-02T00:00:00+09:00[Asia/Tokyo]")
        val end = begin.plusDays(1)
        val previous = taskDateMillis("2026-12-01", true, zone)
        val today = taskDateMillis("2026-12-02", true, zone)
        val tomorrow = taskDateMillis("2026-12-03", true, zone)
        assertTrue(taskOverlaps(previous, today, null, true, begin, end))
        assertFalse(taskOverlaps(tomorrow, null, null, true, begin, end))
        assertFalse(taskOverlaps(null, null, null, false, begin, end))
    }
}
