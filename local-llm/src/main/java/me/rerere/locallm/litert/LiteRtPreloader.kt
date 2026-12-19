package me.rerere.locallm.litert

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.rerere.locallm.LocalRuntime
import me.rerere.locallm.LocalRuntimePreferences
import java.io.File

/** Lightweight model-selection adapter. Engine-only preload; no chat history or tools here. */
class LiteRtPreloader(
    private val prefs: LocalRuntimePreferences,
    private val runtime: LiteRtRuntime,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private class Request(val modelFile: String, val isVisible: () -> Boolean)

    private val requests = Channel<Request>(Channel.CONFLATED)
    @Volatile private var latestRequest: Request? = null

    init {
        scope.launch {
            for (requested in requests) {
                // Debounce quick model picker navigation without cancelling a native init.
                delay(400)
                val isCurrent = { latestRequest === requested && requested.isVisible() }
                if (!isCurrent()) {
                    Log.i("LiteRtPreloader", "Engine preload skipped: page or model no longer current")
                    continue
                }
                try {
                    // If an earlier request is between ensureLoaded and streamTurns,
                    // retry rather than evicting its Engine. Active inference itself is
                    // serialized by the runtime mutex.
                    for (attempt in 0 until 30) {
                        if (!isCurrent()) break
                        if (preload(requested.modelFile, isCurrent) != LiteRtRuntime.PreloadResult.DEFERRED) break
                        delay(1000)
                    }
                    // The user may have switched to another provider while loading.
                    // Leaving the page invalidates speculative work, but does not
                    // evict an already initialized model before its normal idle deadline.
                    if (latestRequest?.modelFile != requested.modelFile) {
                        val oldPath = prefs.installedModels(LocalRuntime.LiteRT)[requested.modelFile]
                        if (oldPath != null) runtime.discardPreloadedEngine(oldPath)
                    }
                } catch (t: Throwable) {
                    Log.w("LiteRtPreloader", "Engine preload skipped for ${requested.modelFile}", t)
                }
            }
        }
    }

    /** Fire-and-forget; normal Provider.ensureLoaded remains the fallback on any failure. */
    fun onModelSelected(modelFile: String?, isCurrent: () -> Boolean = { true }) {
        val previous = latestRequest
        val request = modelFile?.let { Request(it, isCurrent) }
        latestRequest = request
        if (request == null || !isCurrent()) return
        // The same model may need preloading again after idle teardown or Benchmark.
        if (previous?.modelFile == modelFile && runtime.backendStatus.value?.modelName == modelFile) return
        requests.trySend(request)
    }

    private suspend fun preload(modelFile: String, isCurrent: () -> Boolean): LiteRtRuntime.PreloadResult {
        if (!isCurrent()) return LiteRtRuntime.PreloadResult.FAILED
        val path = prefs.installedModels(LocalRuntime.LiteRT)[modelFile]
            ?: return LiteRtRuntime.PreloadResult.FAILED
        if (!File(path).isFile) return LiteRtRuntime.PreloadResult.FAILED
        val hardware = LiteRtModelMetadata.hardwareInfo(File(path))
        val accelerator = prefs.modelAccelerator(LocalRuntime.LiteRT, modelFile, hardware?.defaultTextBackend() ?: "GPU")
        hardware?.requireTextBackend(accelerator)
        val config = LiteRtModelMetadata.runtimeConfig(File(path), modelFile)
        val limits = LiteRtModelFile.resolveContextLimits(File(path), modelFile, config)
        val settings = prefs.liteRtRuntimeSettings(LocalRuntime.LiteRT)
        val tokens = LiteRtProvider.configuredContextTokens(
            config, limits.ceiling, settings.maxNumTokensOverride, limits.defaultTokens,
        )
        if (tokens <= 352) return LiteRtRuntime.PreloadResult.FAILED
        val imageSupport = settings.visionEnabled && config.supportsImage && config.visionAccelerator != null
        return runtime.preloadEngine(
            modelPath = path,
            preferredAccel = accelerator,
            maxNumTokens = tokens,
            supportImage = imageSupport,
            supportAudio = settings.audioEnabled && config.supportsAudio,
            speculativeDecoding = settings.speculativeDecoding,
            adaptiveSpeculativeDecoding = settings.adaptiveSpeculativeDecoding,
            gpuUseIrModel = settings.gpuUseIrModel,
            visionAccelerator = config.visionAccelerator ?: "gpu",
            isCurrent = isCurrent,
        )
    }
}
