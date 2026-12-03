package me.rerere.locallm.litert

import org.junit.Test
import org.junit.Assert.assertEquals

class LiteRtEmbeddingRuntimeTest {
    @Test
    fun embeddingBackendDefaultsToCpuAndAcceptsOnlyCpuOrGpu() {
        assertEquals(EmbeddingBackend.CPU, EmbeddingBackend.fromStored(null))
        assertEquals(EmbeddingBackend.CPU, EmbeddingBackend.fromStored("CPU"))
        assertEquals(EmbeddingBackend.GPU, EmbeddingBackend.fromStored("GPU"))
        assertEquals(EmbeddingBackend.CPU, EmbeddingBackend.fromStored("NPU"))
    }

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
