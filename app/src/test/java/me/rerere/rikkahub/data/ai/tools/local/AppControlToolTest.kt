package me.rerere.rikkahub.data.ai.tools.local

import org.junit.Assert.assertEquals
import org.junit.Test

class AppControlToolTest {
    @Test
    fun `suggestions exclude hidden and unrelated apps even if hidden names match exactly`() {
        val hidden = AppLookupCandidate("天气", "天气", "example.weather", false)
        val related = AppLookupCandidate("天气预报", "天气预报", "example.forecast", true)
        val other = AppLookupCandidate("相册", "相册", "example.photos", true)
        assertEquals(listOf(related), relatedAppCandidates("天气", listOf(other, related, hidden)))
        assertEquals(emptyList<AppLookupCandidate>(), relatedAppCandidates("天气", listOf(hidden)))
        assertEquals(emptyList<AppLookupCandidate>(), relatedAppCandidates("example.weather", listOf(hidden)))
        assertEquals(emptyList<AppLookupCandidate>(), relatedAppCandidates("音乐", listOf(other, hidden)))
    }

    @Test
    fun `suggestions match application labels and deduplicate packages`() {
        val first = AppLookupCandidate("Forecast", "Weather", "example.weather", true)
        val alias = first.copy(name = "Weather")
        val matches = relatedAppCandidates("weather", listOf(first, alias))
        assertEquals(1, matches.size)
        assertEquals("example.weather", matches.single().packageName)
    }
}
