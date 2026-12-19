package me.rerere.locallm.litert

import android.content.Context
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.BenchmarkInfo
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.ExperimentalFlags
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.benchmark
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import me.rerere.locallm.LocalRuntime
import me.rerere.locallm.LocalRuntimePreferences
import me.rerere.locallm.LiteRtRuntimeSettings
import me.rerere.locallm.LiteRtDecodingSettings
import me.rerere.locallm.nativeSpeculativeConfig

/** Standalone LiteRT-LM benchmark; never uses the chat Engine/Conversation. */
class LiteRtBenchmarkRunner(
    private val context: Context,
    private val runtime: LiteRtRuntime,
    private val preferences: LocalRuntimePreferences,
) {
    companion object {
        val SUPPORTED_ACCELERATORS: List<String> = listOf("CPU", "GPU", "NPU")

        internal fun resolveConfiguration(
            config: LiteRtModelConfig,
            settings: LiteRtRuntimeSettings,
            accelerator: String,
            ceiling: Int?,
            defaultTokens: Int?,
            fileSupportsSpeculativeDecoding: Boolean,
            hardware: LiteRtModelHardware? = null,
        ): Configuration = Configuration(
            contextTokens = LiteRtProvider.configuredContextTokens(
                config, ceiling, settings.maxNumTokensOverride, defaultTokens,
            ),
            visionBackend = config.visionAccelerator?.takeIf {
                settings.visionEnabled && config.supportsImage
            }?.let {
                val preferred = when (it) {
                    "cpu" -> "CPU"
                    "npu", "tpu" -> "NPU"
                    else -> "GPU"
                }
                hardware?.visionBackend(preferred) ?: preferred
            },
            audioEnabled = settings.audioEnabled && config.supportsAudio,
            audioBackend = if (settings.audioEnabled && config.supportsAudio) hardware?.audioBackend() ?: "CPU" else null,
            speculativeDecoding = settings.speculativeDecoding && fileSupportsSpeculativeDecoding,
            adaptiveSpeculativeDecoding = settings.speculativeDecoding && fileSupportsSpeculativeDecoding && settings.adaptiveSpeculativeDecoding,
            gpuUseIrModel = LiteRtRuntime.effectiveGpuIrModel(settings.gpuUseIrModel, accelerator),
            topK = config.topK,
            topP = config.topP,
            temperature = config.temperature,
            decoding = settings.decoding,
        )
    }

    /** Effective engine/model settings, snapshotted once per benchmark batch. */
    data class Configuration(
        val contextTokens: Int,
        val visionBackend: String?,
        val audioEnabled: Boolean,
        val speculativeDecoding: Boolean,
        val gpuUseIrModel: Boolean,
        val topK: Int,
        val topP: Double,
        val temperature: Double,
        val decoding: LiteRtDecodingSettings,
        val adaptiveSpeculativeDecoding: Boolean = false,
        val audioBackend: String? = if (audioEnabled) "CPU" else null,
    ) {
        val speculativeMode: String get() = when {
            !speculativeDecoding -> "OFF"
            adaptiveSpeculativeDecoding -> "ADAPTIVE"
            else -> "ON"
        }
    }

    /** Public benchmark snapshot without exposing LiteRT-LM SDK types to the app module. */
    data class Metrics(
        val initTimeInSecond: Double,
        val timeToFirstTokenInSecond: Double,
        val lastPrefillTokenCount: Int,
        val lastDecodeTokenCount: Int,
        val lastPrefillTokensPerSecond: Double,
        val lastDecodeTokensPerSecond: Double,
        val actualContextTokens: Int = 0,
        val initToFirstTokenTimeInSecond: Double? = null,
    )

    data class Run(val index: Int, val metrics: Metrics)

    data class Result(
        val modelName: String,
        val accelerator: String,
        val prefillTokens: Int,
        val decodeTokens: Int,
        val startedAtMs: Long,
        val finishedAtMs: Long,
        val runs: List<Run>,
        val configuration: Configuration? = null,
        val realPrompt: Boolean = false,
    ) {
        val prefillTps: Double get() = runs.map { it.metrics.lastPrefillTokensPerSecond }.average()
        val decodeTps: Double get() = runs.map { it.metrics.lastDecodeTokensPerSecond }.average()
        val ttftSeconds: Double get() = runs.map { it.metrics.timeToFirstTokenInSecond }.average()
        val initToFirstTokenSeconds: Double? get() = runs.mapNotNull { it.metrics.initToFirstTokenTimeInSecond }
            .filter { it.isFinite() && it > 0.0 }.takeIf { it.isNotEmpty() }?.average()
        val firstInitMs: Double get() = runs.first().metrics.initTimeInSecond * 1000.0
        val steadyInitMs: Double? get() = runs.drop(1).takeIf { it.isNotEmpty() }
            ?.map { it.metrics.initTimeInSecond * 1000.0 }?.average()

        /** Preserve the original Box 3.5.7 columns; append newer native metrics. */
        fun toCsv(appVersion: String): String {
            val header = listOf(
                "start time (ms)", "end time (ms)", "model name", "accelerator",
                "prefill tokens count", "decode tokens count", "runs count", "app version",
                "prefill speed (tokens/sec)", "decode speed (tokens/sec)",
                "time to first token (sec)", "first init time (ms)", "steady init time (ms)",
                "init to first token (sec)", "benchmark type", "speculative mode",
                "actual prefill tokens (avg)", "actual decode tokens (avg)",
            ).joinToString(",")
            val row = listOf(
                startedAtMs.toString(), finishedAtMs.toString(), csvCell(modelName),
                csvCell(accelerator), prefillTokens.toString(), decodeTokens.toString(),
                runs.size.toString(), csvCell(appVersion),
                prefillTps.toString(), decodeTps.toString(), ttftSeconds.toString(),
                firstInitMs.toString(), steadyInitMs?.toString().orEmpty(),
                initToFirstTokenSeconds?.toString().orEmpty(),
                if (realPrompt) "real prompt" else "fixed tokens", configuration?.speculativeMode.orEmpty(),
                runs.map { it.metrics.lastPrefillTokenCount }.average().toString(),
                runs.map { it.metrics.lastDecodeTokenCount }.average().toString(),
            ).joinToString(",")
            return "$header\n$row\n"
        }
    }

    @OptIn(ExperimentalApi::class)
    suspend fun run(
        modelId: String,
        accelerator: String,
        prefillTokens: Int = 256,
        decodeTokens: Int = 256,
        runCount: Int = 3,
        realPrompt: Boolean = false,
        onProgress: suspend (Int) -> Unit = {},
    ): Result = withContext(Dispatchers.IO) {
        require(prefillTokens in 1..8192) { "Prefill tokens must be between 1 and 8192" }
        require(decodeTokens in 1..4096) { "Decode tokens must be between 1 and 4096" }
        require(runCount in 1..10) { "Run count must be between 1 and 10" }
        require(accelerator in SUPPORTED_ACCELERATORS) { "Unsupported accelerator" }

        val modelPath = preferences.installedModels(LocalRuntime.LiteRT)[modelId]
            ?: error("Model is not installed: $modelId")
        val modelFile = File(modelPath)
        require(modelFile.isFile) { "Model file does not exist: $modelId" }
        // Reuse the chat allocator, including the baked-file ceiling and dynamic
        // context override. The 0.20.0 benchmark API accepts maxNumTokens explicitly.
        val hardware = LiteRtModelMetadata.hardwareInfo(modelFile)
        hardware?.requireTextBackend(accelerator)
        val config = LiteRtModelMetadata.runtimeConfig(modelFile, modelId)
        val limits = LiteRtModelFile.resolveContextLimits(modelFile, modelId, config)
        val settings = preferences.liteRtRuntimeSettings(LocalRuntime.LiteRT)
        val fileSupportsSpec = settings.speculativeDecoding &&
            LiteRtModelMetadata.supportsSpeculativeDecoding(modelFile)
        val configuration = resolveConfiguration(
            config, settings, accelerator, limits.ceiling, limits.defaultTokens, fileSupportsSpec, hardware,
        )
        // Native fixed-token benchmark prohibits ON/ADAPTIVE. Use an actual bounded
        // conversation for MTP, also selectable with OFF to compare an identical prompt.
        val useRealPrompt = realPrompt || configuration.speculativeDecoding
        val contextTokens = configuration.contextTokens
        require(prefillTokens.toLong() + decodeTokens + 32L <= contextTokens) {
            "Prefill + decode + 32 must fit the configured $contextTokens-token context"
        }

        runtime.withExclusiveBenchmark(modelPath, accelerator) {
            android.util.Log.i("LiteRtRuntime", "benchmark: accelerator=$accelerator configuration=$configuration")
            // All runs use the same isolated cache folder, allowing cold / steady
            // initialization measurements without modifying the chat cache.
            val cache = File(context.cacheDir, "litert-benchmark-${System.nanoTime()}")
            check(cache.mkdirs()) { "Cannot create benchmark cache directory" }
            try {
                fun backendFor(name: String): Backend = when (name) {
                    "CPU" -> Backend.CPU()
                    "GPU" -> Backend.GPU()
                    "NPU" -> Backend.NPU(nativeLibraryDir = context.applicationInfo.nativeLibraryDir)
                    else -> error("Unsupported accelerator: $name")
                }
                val backend = backendFor(accelerator)
                val visionBackend = configuration.visionBackend?.let(::backendFor)
                val audioBackend = configuration.audioBackend?.let(::backendFor)
                val sampler = if (accelerator == "NPU") null else SamplerConfig(
                    topK = configuration.topK,
                    topP = configuration.topP,
                    temperature = configuration.temperature,
                )
                val startedAtMs = System.currentTimeMillis()
                val results = mutableListOf<Run>()
                for (index in 0 until runCount) {
                    currentCoroutineContext().ensureActive()
                    // This call creates and releases native benchmark resources itself.
                    val previousIrModel = ExperimentalFlags.gpuUseIrModel
                    val previousConstraint = ExperimentalFlags.enableConversationConstrainedDecoding
                    val previousBenchmark = ExperimentalFlags.enableBenchmark
                    ExperimentalFlags.gpuUseIrModel = configuration.gpuUseIrModel
                    // Both benchmark paths run without tools.
                    ExperimentalFlags.enableConversationConstrainedDecoding = false
                    val info = try {
                        if (useRealPrompt) {
                            ExperimentalFlags.enableBenchmark = true
                            benchmarkRealPrompt(modelPath, backend, visionBackend, audioBackend, cache, configuration, sampler, prefillTokens, decodeTokens)
                        } else benchmark(
                            modelPath = modelPath,
                            backend = backend,
                            visionBackend = visionBackend,
                            audioBackend = audioBackend,
                            prefillTokens = prefillTokens,
                            decodeTokens = decodeTokens,
                            cacheDir = cache.absolutePath,
                            maxNumTokens = contextTokens,
                            samplerConfig = sampler,
                            repetitionPenaltyConfig = configuration.decoding.nativePenalty(),
                            speculativeDecodingConfig = nativeSpeculativeConfig(false, false),
                        )
                    } finally {
                        ExperimentalFlags.gpuUseIrModel = previousIrModel
                        ExperimentalFlags.enableBenchmark = previousBenchmark
                        ExperimentalFlags.enableConversationConstrainedDecoding = previousConstraint
                    }
                    android.util.Log.i("LiteRtRuntime", "benchmark: run=${index + 1} requestedContext=$contextTokens actualContext=${info.maxNumTokens} initToFirstTokenSeconds=${info.initToFirstTokenTimeInSecond}")
                    // Keep the SDK's BenchmarkInfo internal to :local-llm. Public API
                    // must not expose it because the dependency uses `implementation`.
                    results.add(Run(index + 1, Metrics(
                        initTimeInSecond = info.initTimeInSecond,
                        timeToFirstTokenInSecond = info.timeToFirstTokenInSecond,
                        lastPrefillTokenCount = info.lastPrefillTokenCount,
                        lastDecodeTokenCount = info.lastDecodeTokenCount,
                        lastPrefillTokensPerSecond = info.lastPrefillTokensPerSecond,
                        lastDecodeTokensPerSecond = info.lastDecodeTokensPerSecond,
                        actualContextTokens = info.maxNumTokens,
                        initToFirstTokenTimeInSecond = info.initToFirstTokenTimeInSecond.takeIf { it.isFinite() && it > 0.0 },
                    )))
                    onProgress(index + 1)
                }
                Result(
                    modelName = modelId,
                    accelerator = accelerator,
                    prefillTokens = prefillTokens,
                    decodeTokens = decodeTokens,
                    startedAtMs = startedAtMs,
                    finishedAtMs = System.currentTimeMillis(),
                    runs = results,
                    configuration = configuration,
                    realPrompt = useRealPrompt,
                )
            } finally {
                // Do not remove the model's normal compiled cache or local files.
                cache.deleteRecursively()
            }
        }
    }

    @OptIn(ExperimentalApi::class)
    private fun benchmarkRealPrompt(
        modelPath: String,
        backend: Backend,
        visionBackend: Backend?,
        audioBackend: Backend?,
        cache: File,
        configuration: Configuration,
        sampler: SamplerConfig?,
        prefillTokens: Int,
        decodeTokens: Int,
    ): BenchmarkInfo {
        // No synthetic token padding in this mode. This is a repeatable text workload,
        // so the requested prefill size is approximate; report native measured counts.
        val passage = "A mobile application should balance responsiveness, memory use, battery life, and privacy. Local inference may load model weights once and reuse a conversation between requests. Performance varies with hardware, context length, and workload. "
        val prompt = passage.repeat((prefillTokens / 50).coerceAtLeast(0)) +
            "\nExplain the trade-offs of local language models in practical Android applications. Give a detailed, structured answer."
        return Engine(EngineConfig(
            modelPath = modelPath,
            backend = backend,
            visionBackend = visionBackend,
            audioBackend = audioBackend,
            cacheDir = cache.absolutePath,
            maxNumTokens = configuration.contextTokens,
            speculativeDecodingConfig = nativeSpeculativeConfig(configuration.speculativeDecoding, configuration.adaptiveSpeculativeDecoding),
        )).use { engine ->
            engine.initialize()
            engine.createConversation(ConversationConfig(samplerConfig = sampler, automaticToolCalling = false)).use { conversation ->
                conversation.sendMessage(
                    prompt,
                    repetitionPenaltyConfig = configuration.decoding.nativePenalty(),
                    noRepeatNgramConfig = configuration.decoding.nativeNgram(),
                    maxOutputToken = decodeTokens,
                )
                conversation.getBenchmarkInfo()
            }
        }
    }
}

/** Only model/version cells need CSV escaping; numeric columns are generated internally. */
private fun csvCell(s: String): String {
    // Prevent spreadsheet formula interpretation of filenames imported by the user.
    val neutral = if (s.startsWith('=') || s.startsWith('+') ||
        s.startsWith('-') || s.startsWith('@')) "'$s" else s
    return "\"${neutral.replace("\"", "\"\"")}\""
}
