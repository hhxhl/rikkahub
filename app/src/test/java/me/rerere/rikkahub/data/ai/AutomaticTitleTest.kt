package me.rerere.rikkahub.data.ai

import me.rerere.ai.ui.UIMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AutomaticTitleTest {
    @Test
    fun usesFirstRealUserText() {
        assertEquals("你好 世界", automaticConversationTitle(listOf(
            UIMessage.user("checkpoint").copy(isContextCheckpoint = true),
            UIMessage.user("synthetic").copy(isSynthetic = true),
            UIMessage.assistant("assistant"),
            UIMessage.user("  你好\n世界  "),
            UIMessage.user("later"),
        )))
    }

    @Test
    fun truncatesWithoutSplittingUnicodeCodePoints() {
        assertEquals("中".repeat(29) + "😀...", automaticConversationTitle(
            listOf(UIMessage.user("中".repeat(29) + "😀后"))
        ))
        assertEquals("中".repeat(30), automaticConversationTitle(
            listOf(UIMessage.user("中".repeat(30)))
        ))
    }

    @Test
    fun noRealUserTextReturnsNull() {
        assertNull(automaticConversationTitle(listOf(UIMessage.assistant("answer"), UIMessage.user("   "))))
    }
}
