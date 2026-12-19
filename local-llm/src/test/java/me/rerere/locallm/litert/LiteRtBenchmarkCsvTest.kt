package me.rerere.locallm.litert

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import me.rerere.locallm.LiteRtRuntimeSettings
import me.rerere.locallm.LiteRtDecodingSettings

class LiteRtBenchmarkCsvTest {
    @Test
    fun `benchmark inherits chat context and supported engine settings`() {
        val model = LiteRtModelDefaults.forModelFile("gemma-4-E2B-it.litertlm")
        val settings = LiteRtRuntimeSettings(
            maxNumTokensOverride = 8192, visionEnabled = false, audioEnabled = false,
            speculativeDecoding = true, gpuUseIrModel = true,
            decoding = LiteRtDecodingSettings(repetitionPenalty = 1.2f),
        )
        val config = LiteRtBenchmarkRunner.resolveConfiguration(model, settings, "GPU", 32768, 4096, true)
        assertEquals(8192, config.contextTokens)
        assertEquals(null, config.visionBackend)
        assertEquals(false, config.audioEnabled)
        assertEquals(true, config.speculativeDecoding)
        assertEquals(true, config.gpuUseIrModel)
        assertEquals(model.topK, config.topK)
        assertEquals(settings.decoding, config.decoding)
    }

    @Test
    fun `adaptive mode is retained only when the model supports speculation`() {
        val model = LiteRtModelDefaults.forModelFile("gemma-4-E2B-it.litertlm")
        val settings = LiteRtRuntimeSettings(speculativeDecoding = true, adaptiveSpeculativeDecoding = true)
        assertEquals("ADAPTIVE", LiteRtBenchmarkRunner.resolveConfiguration(model, settings, "GPU", 4096, 4096, true).speculativeMode)
        assertEquals("OFF", LiteRtBenchmarkRunner.resolveConfiguration(model, settings, "GPU", 4096, 4096, false).speculativeMode)
        assertEquals("OFF", LiteRtBenchmarkRunner.resolveConfiguration(model, settings.copy(speculativeDecoding = false), "GPU", 4096, 4096, true).speculativeMode)
    }

    @Test
    fun `benchmark clamps baked context and respects capability gates`() {
        val model = LiteRtModelDefaults.forModelFile("gemma-4-E2B-it.litertlm")
        val settings = LiteRtRuntimeSettings(maxNumTokensOverride = 8192, gpuUseIrModel = true, speculativeDecoding = true)
        val config = LiteRtBenchmarkRunner.resolveConfiguration(model, settings, "CPU", 4096, 4096, false)
        assertEquals(4096, config.contextTokens)
        assertEquals("GPU", config.visionBackend)
        assertEquals(true, config.audioEnabled)
        assertEquals(false, config.speculativeDecoding)
        assertEquals(false, config.gpuUseIrModel)
    }
    @Test
    fun `benchmark uses native media backend selection without enabling disabled modalities`() {
        val model = LiteRtModelDefaults.forModelFile("gemma-4-E2B-it.litertlm")
        val hardware = LiteRtModelHardware(
            vision = LiteRtBackendProfile(listOf("CPU")),
            audio = LiteRtBackendProfile(listOf("GPU")),
        )
        val config = LiteRtBenchmarkRunner.resolveConfiguration(
            model, LiteRtRuntimeSettings(), "GPU", 4096, 4096, false, hardware,
        )
        assertEquals("CPU", config.visionBackend)
        assertEquals("GPU", config.audioBackend)
        val disabled = LiteRtBenchmarkRunner.resolveConfiguration(
            model, LiteRtRuntimeSettings(visionEnabled = false, audioEnabled = false),
            "GPU", 4096, 4096, false, hardware,
        )
        assertEquals(null, disabled.visionBackend)
        assertEquals(null, disabled.audioBackend)
    }

    private fun info(init: Double, prefill: Double, decode: Double): LiteRtBenchmarkRunner.Metrics = LiteRtBenchmarkRunner.Metrics(
        initTimeInSecond = init,
        timeToFirstTokenInSecond = 0.5,
        lastPrefillTokenCount = 256,
        lastDecodeTokenCount = 256,
        lastPrefillTokensPerSecond = prefill,
        lastDecodeTokensPerSecond = decode,
    )

    @Test
    fun `summarizes original native benchmark values without estimates`() {
        val result = LiteRtBenchmarkRunner.Result(
            modelName = "Gemma 3 1B-IT", accelerator = "CPU",
            prefillTokens = 256, decodeTokens = 256,
            startedAtMs = 10, finishedAtMs = 20,
            runs = listOf(
                LiteRtBenchmarkRunner.Run(1, info(12.0, 120.0, 18.0)),
                LiteRtBenchmarkRunner.Run(2, info(4.0, 140.0, 20.0)),
                LiteRtBenchmarkRunner.Run(3, info(6.0, 160.0, 22.0)),
            ),
        )
        assertEquals(140.0, result.prefillTps, 0.001)
        assertEquals(20.0, result.decodeTps, 0.001)
        assertEquals(12000.0, result.firstInitMs, 0.001)
        assertEquals(5000.0, result.steadyInitMs!!, 0.001)
        assertEquals(18, result.toCsv("3.2.0").lines().first().split(',').size)
        assertEquals(null, result.initToFirstTokenSeconds)
        assertEquals("init to first token (sec)", result.toCsv("3.2.0").lines().first().split(',')[13])
        assertTrue(result.toCsv("3.2.0").contains("\"Gemma 3 1B-IT\""))
    }

    @Test
    fun `new native cold start metric ignores missing and invalid values`() {
        val result = LiteRtBenchmarkRunner.Result(
            modelName = "E2B", accelerator = "GPU", prefillTokens = 256, decodeTokens = 256,
            startedAtMs = 1, finishedAtMs = 2,
            runs = listOf(
                LiteRtBenchmarkRunner.Run(1, info(2.0, 50.0, 12.0).copy(initToFirstTokenTimeInSecond = 3.0)),
                LiteRtBenchmarkRunner.Run(2, info(2.0, 50.0, 12.0).copy(initToFirstTokenTimeInSecond = 5.0)),
                LiteRtBenchmarkRunner.Run(3, info(2.0, 50.0, 12.0)),
            ),
        )
        assertEquals(4.0, result.initToFirstTokenSeconds!!, 0.001)
    }

    @Test
    fun `escapes user supplied model filenames in csv`() {
        val result = LiteRtBenchmarkRunner.Result(
            modelName = "=SUM(1,2)\".litertlm", accelerator = "GPU",
            prefillTokens = 256, decodeTokens = 256,
            startedAtMs = 10, finishedAtMs = 20,
            runs = listOf(LiteRtBenchmarkRunner.Run(1, info(2.0, 50.0, 12.0))),
        )
        val csv = result.toCsv("3.2.0")
        assertTrue(csv.contains("\"'=SUM(1,2)\"\".litertlm\""))
        assertTrue(csv.lines()[1].contains("2000.0,,,fixed tokens,")) // no steady init or init-to-first metric
    }
}
