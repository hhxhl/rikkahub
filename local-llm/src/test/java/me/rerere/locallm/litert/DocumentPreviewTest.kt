package me.rerere.locallm.litert

import me.rerere.ai.ui.DocumentMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DocumentPreviewTest {
    @Test
    fun `unavailable document tool changes only generated preview notice`() {
        val notice = "[Preview only. Use read_document with this id to read or search the rest.]"
        val message = UIMessage.user(notice).copy(parts = listOf(
            UIMessagePart.Text(notice),
            UIMessagePart.Text("Preview\n$notice", DocumentMetadata(documentPreview = true).toMetadata()),
        ))
        val messages = listOf(message)
        assertEquals(messages, messages.withAvailableDocumentPreview(setOf("read_document")))
        val parts = messages.withAvailableDocumentPreview(emptySet()).single().parts
        assertEquals(notice, (parts[0] as UIMessagePart.Text).text)
        assertTrue((parts[1] as UIMessagePart.Text).text.contains("Remaining text is not available"))
        assertEquals("Preview\n$notice", (message.parts[1] as UIMessagePart.Text).text)
    }
}
