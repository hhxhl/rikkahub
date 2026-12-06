package me.rerere.locallm.litert

import me.rerere.locallm.DEFAULT_IDLE_TEARDOWN_SECONDS
import me.rerere.locallm.MAX_IDLE_TEARDOWN_SECONDS
import me.rerere.locallm.resolveIdleTeardownSeconds
import org.junit.Test
import org.junit.Assert.assertEquals

class LiteRtEmbeddingRuntimeTest {
    @Test
    fun idleTimeoutMigratesMinutesAndPreservesDisabledState() {
        assertEquals(60, resolveIdleTeardownSeconds(null, 1))
        assertEquals(0, resolveIdleTeardownSeconds(null, 0))
        assertEquals(30, resolveIdleTeardownSeconds(30, 1))
        assertEquals(0, resolveIdleTeardownSeconds(0, 1))
        assertEquals(DEFAULT_IDLE_TEARDOWN_SECONDS, resolveIdleTeardownSeconds(null, null))
        assertEquals(MAX_IDLE_TEARDOWN_SECONDS, resolveIdleTeardownSeconds(null, 10080))
    }

    @Test
    fun changingIdleTimeoutUsesElapsedIdleTime() {
        assertEquals(15_000L, idleReleaseWaitMs(0L, 15_000L, 30_000L, false))
        assertEquals(0L, idleReleaseWaitMs(0L, 45_000L, 30_000L, false))
        assertEquals(45_000L, idleReleaseWaitMs(0L, 15_000L, 60_000L, false))
    }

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
