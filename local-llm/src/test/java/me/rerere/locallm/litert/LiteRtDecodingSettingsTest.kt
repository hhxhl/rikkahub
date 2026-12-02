package me.rerere.locallm.litert

import me.rerere.locallm.LiteRtDecodingSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LiteRtDecodingSettingsTest {
    @Test
    fun `defaults enable only mild repetition penalty`() {
        val settings = LiteRtDecodingSettings()
        val penalty = requireNotNull(settings.nativePenalty())
        assertEquals(1.1f, penalty.repetitionPenalty)
        assertEquals(0f, penalty.presencePenalty)
        assertEquals(0f, penalty.frequencyPenalty)
        assertEquals(0, penalty.windowSize)
        assertNull(settings.nativeNgram())
    }

    @Test
    fun `disabled controls use SDK null configs`() {
        val settings = LiteRtDecodingSettings(repetitionPenalty = 1f, penaltyWindowSize = 128, ngramWindowSize = 256)
        assertNull(settings.nativePenalty())
        assertNull(settings.nativeNgram())
    }

    @Test
    fun `native controls preserve independent windows and signed penalties`() {
        val settings = LiteRtDecodingSettings(1.2f, -0.3f, 0.4f, 128, 8, 256)
        val penalty = requireNotNull(settings.nativePenalty())
        val ngram = requireNotNull(settings.nativeNgram())
        assertEquals(1.2f, penalty.repetitionPenalty)
        assertEquals(-0.3f, penalty.presencePenalty)
        assertEquals(0.4f, penalty.frequencyPenalty)
        assertEquals(128, penalty.windowSize)
        assertEquals(8, ngram.noRepeatNgramSize)
        assertEquals(256, ngram.windowSize)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `invalid repetition penalty rejected`() {
        LiteRtDecodingSettings(repetitionPenalty = 0.9f)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `nonfinite penalty rejected`() {
        LiteRtDecodingSettings(frequencyPenalty = Float.NaN)
    }
}
