package me.rerere.rikkahub.data.knowledge

import org.junit.Assert.assertEquals
import org.junit.Test

class KnowledgeTitleTest {
    @Test fun separatesHeadingFromBody() {
        val parsed = knowledgeText("家庭网络\n\n远程访问需要安全连接。", "file.txt")
        assertEquals("家庭网络", parsed.title)
        assertEquals(listOf("远程访问需要安全连接。"), chunkText(parsed.body))
    }
    @Test fun preservesOrdinaryParagraph() {
        val text = "这是正文。\n\n第二段。"
        assertEquals(text, knowledgeText(text, "file.txt").body)
    }
}
