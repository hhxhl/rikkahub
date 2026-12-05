package me.rerere.rikkahub.ui.pages.chat

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatPreloadTicketTest {
    @Test
    fun `paused page permanently invalidates its queued work`() {
        val old = ChatPreloadTicket(true)
        val queued = old::isCurrent
        assertTrue(queued())
        old.invalidate()
        val resumed = ChatPreloadTicket(true)
        assertFalse(queued())
        assertTrue(resumed.isCurrent())
    }

    @Test
    fun `background page cannot start speculative work`() {
        val ticket = ChatPreloadTicket(false)
        assertFalse(ticket.isCurrent())
        ticket.invalidate()
        assertFalse(ticket.isCurrent())
    }
}
