package me.rerere.rikkahub.data.ai

import me.rerere.ai.ui.UIMessage
import org.junit.Assert.*
import org.junit.Test

class KnowledgeContextTest {
    @Test fun snapshotRespectsBudgetAndDeduplicates() {
        val text = "家庭网络需要加密连接。"
        val snapshot = buildKnowledgeSnapshot(listOf(text, text, "甲".repeat(500)), 100)
        assertTrue(snapshot.contains(text))
        assertEquals(1, snapshot.split(text).size - 1)
        assertTrue(knowledgeTokens(snapshot) <= 100)
        assertEquals("", buildKnowledgeSnapshot(listOf(text), 1))
    }

    @Test fun renderingDoesNotModifySavedMessage() {
        val saved = UIMessage.user("问题").copy(knowledgeContext = "\n参考资料")
        val rendered = saved.withKnowledgeContext()
        assertEquals("问题", saved.toText())
        assertEquals("问题\n参考资料", rendered.toText())
        assertEquals(rendered, rendered.withKnowledgeContext())
        assertNull(rendered.knowledgeContext)
    }

    @Test fun noHitDoesNotChangeRequest() {
        val saved = UIMessage.user("问题").copy(knowledgeContext = "")
        assertEquals(saved, saved.withKnowledgeContext())
    }
}
