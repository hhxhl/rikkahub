package me.rerere.locallm.litert

import org.junit.Test

class LiteRtEmbeddingRuntimeTest {
    @Test
    fun acceptsConsistentFiniteVectors() {
        validateEmbeddingVectors(listOf(floatArrayOf(1f, 0f), floatArrayOf(0f, 1f)), 2)
    }

    @Test(expected = IllegalStateException::class)
    fun rejectsWrongCount() {
        validateEmbeddingVectors(listOf(floatArrayOf(1f)), 2)
    }

    @Test(expected = IllegalStateException::class)
    fun rejectsDifferentDimensions() {
        validateEmbeddingVectors(listOf(floatArrayOf(1f), floatArrayOf(1f, 2f)), 2)
    }

    @Test(expected = IllegalStateException::class)
    fun rejectsNonFiniteValues() {
        validateEmbeddingVectors(listOf(floatArrayOf(Float.NaN)), 1)
    }

    @Test(expected = IllegalStateException::class)
    fun rejectsZeroVector() {
        validateEmbeddingVectors(listOf(floatArrayOf(0f)), 1)
    }
}
