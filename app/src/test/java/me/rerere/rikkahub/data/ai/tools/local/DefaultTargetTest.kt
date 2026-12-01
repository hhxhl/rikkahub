package me.rerere.rikkahub.data.ai.tools.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DefaultTargetTest {
    @Test fun explicitDefaultWins() {
        assertEquals(2L, resolveDefaultTarget(listOf(1L, 2L), 2L))
    }
    @Test fun soleCandidateWins() {
        assertEquals(1L, resolveDefaultTarget(listOf(1L), null))
        assertEquals(1L, resolveDefaultTarget(listOf(1L), 2L))
    }
    @Test fun multipleWithoutValidDefaultRequireChoice() {
        assertNull(resolveDefaultTarget(listOf(1L, 2L), null))
        assertNull(resolveDefaultTarget(listOf(1L, 2L), 3L))
        assertNull(resolveDefaultTarget(emptyList(), null))
    }
}
