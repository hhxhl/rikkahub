package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScheduleToolTest {
    private fun args(raw: String) = Json.parseToJsonElement(raw).jsonObject

    @Test fun readsNeverRequireApprovalAndWritesDo() {
        for (action in listOf("list", "query")) {
            assertFalse(scheduleNeedsApproval(args("""{"action":"$action"}""")))
        }
        for (action in listOf("create", "update", "delete", "complete", "reopen", "unknown")) {
            assertTrue(scheduleNeedsApproval(args("""{"action":"$action"}""")))
        }
        assertTrue(scheduleNeedsApproval(args("{}")))
    }

    @Test fun missingOrMixedActionIsRejected() {
        assertFalse(validCalendarArguments(args("{}")))
        assertFalse(validTaskArguments(args("{}")))
        assertFalse(validCalendarArguments(args("""{"action":"query","title":"meeting"}""")))
        assertFalse(validTaskArguments(args("""{"action":"query","title":"meeting"}""")))
        assertTrue(validCalendarArguments(args("""{"action":"create","title":"meeting","start":"2026-12-01T15:00"}""")))
        assertTrue(validTaskArguments(args("""{"action":"create","title":"meeting","due":"2026-12-01T15:00"}""")))
        assertTrue(validCalendarArguments(args("""{"action":"query","range":"today"}""")))
        assertTrue(validTaskArguments(args("""{"action":"complete","task_id":1}""")))
        assertFalse(validCalendarArguments(args("""{"action":"complete","event_id":1}""")))
    }
}
