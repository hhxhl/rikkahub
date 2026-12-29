package me.rerere.rikkahub.utils

import org.junit.Assert.assertEquals
import org.junit.Test

class AIIconMatcherTest {
    @Test
    fun `anysearch service matches anysearch icon`() {
        assertEquals("anysearch-color.svg", computeAIIconByName("AnySearch"))
    }
}
