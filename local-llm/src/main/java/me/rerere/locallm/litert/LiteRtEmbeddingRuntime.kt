package me.rerere.locallm.litert

import android.os.Debug
import android.os.SystemClock
import android.util.Log
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.EmbeddingEngine
import com.google.ai.edge.litertlm.EmbeddingEngineConfig
import com.google.ai.edge.litertlm.EmbeddingOptions
import com.google.ai.edge.litertlm.InputData
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import me.rerere.locallm.DEFAULT_IDLE_TEARDOWN_SECONDS
import me.rerere.locallm.LocalRuntime
import me.rerere.locallm.LocalRuntimePreferences

/**
 * Independent, text-only embedding runtime. Never owns or modifies the generation
 * engine or its Conversation. The owner must call unload when disposing its scope.
 */
enum class EmbeddingBackend {
    CPU, GPU;

    companion object {
        /** Embedding supports only CPU/GPU; unconfigured files default to CPU. */
        fun fromStored(value: String?): EmbeddingBackend = if (value == "GPU") GPU else CPU
    }
}

class LiteRtEmbeddingRuntime(
    private val scope: CoroutineScope,
    private val prefs: LocalRuntimePreferences,
) {

    private data class Key(
        val path: String,
        val size: Long,
        val modified: Long,
        val cacheDir: String?,
        val backend: EmbeddingBackend,
    )

    private data class Loaded(val key: Key, val engine: EmbeddingEngine)

    private val mutex = Mutex()
    private var loaded: Loaded? = null
    private var idleJob: Job? = null
    private var idleEpoch = 0L
    private var idleTimeoutMs = DEFAULT_IDLE_TEARDOWN_SECONDS * 1000L
    private var lastUseAtMs = 0L

    init {
        scope.launch(Dispatchers.Default) {
            prefs.liteRtRuntimeSettingsFlow(LocalRuntime.LiteRT)
                .map { it.idleTeardownSeconds }
                .distinctUntilChanged()
                .collect { seconds ->
                    mutex.withLock {
                        idleTimeoutMs = seconds * 1000L
                        armIdleLocked()
                    }
                }
        }
    }

    private fun key(modelPath: String, cacheDir: String?, backend: EmbeddingBackend): Key {
        val file = File(modelPath).canonicalFile
        require(file.isFile && file.canRead()) { "Embedding model is not readable" }
        return Key(file.path, file.length(), file.lastModified(), cacheDir, backend)
    }

    suspend fun preload(
        modelPath: String,
        backend: EmbeddingBackend,
        cacheDir: String? = null,
        isCurrent: () -> Boolean = { true },
    ) = withContext(Dispatchers.Default) {
        mutex.withLock {
            // Check after waiting for another embedding request/idle release.
            if (!isCurrent()) {
                Log.i(TAG, "embeddingPreload=skipped reason=page-not-current")
                return@withLock
            }
            idleJob?.cancel()
            idleEpoch++
            try {
                acquireLocked(key(modelPath, cacheDir, backend))
                Log.i(TAG, "embeddingPreload=ready backend=$backend")
            } finally {
                lastUseAtMs = SystemClock.elapsedRealtime()
                armIdleLocked()
            }
        }
    }

    suspend fun embed(
        modelPath: String,
        text: String,
        cacheDir: String? = null,
        backend: EmbeddingBackend = EmbeddingBackend.CPU,
    ): FloatArray = embedBatch(modelPath, listOf(text), cacheDir, backend).single()

    suspend fun embedBatch(
        modelPath: String,
        texts: List<String>,
        cacheDir: String? = null,
        backend: EmbeddingBackend = EmbeddingBackend.CPU,
    ): List<FloatArray> {
        val inputs = texts.toList()
        if (inputs.isEmpty()) return emptyList()
        require(inputs.all { it.isNotBlank() }) { "Embedding input must not be blank" }
        return withContext(Dispatchers.Default) {
            mutex.withLock {
                idleJob?.cancel()
                idleEpoch++
                try {
                    val key = key(modelPath, cacheDir, backend)
                    val engine = acquireLocked(key)
                    val start = SystemClock.elapsedRealtime()
                    // Synchronous native call on a worker thread: keep the mutex until
                    // JNI returns, even if the requesting coroutine is cancelled.
                    val options = EmbeddingOptions(normalize = true)
                    val vectors = if (inputs.size == 1) {
                        listOf(engine.computeEmbedding(listOf(InputData.Text(inputs.single())), options).embedding)
                    } else {
                        engine.computeEmbeddingBatch(
                            inputs.map { listOf(InputData.Text(it)) },
                            options,
                        ).map { it.embedding }
                    }
                    validateEmbeddingVectors(vectors, inputs.size)
                    Log.i(TAG, "perf: embeddingMs=${SystemClock.elapsedRealtime() - start} backend=${key.backend} batch=${inputs.size} dimension=${vectors.first().size} processPssKb=${Debug.getPss()}")
                    vectors
                } finally {
                    lastUseAtMs = SystemClock.elapsedRealtime()
                    armIdleLocked()
                }
            }
        }
    }

    suspend fun invalidateUnless(modelPath: String?, backend: EmbeddingBackend?) = withContext(Dispatchers.Default) {
        mutex.withLock {
            val current = loaded ?: return@withLock
            val expected = if (modelPath != null && backend != null) key(modelPath, current.key.cacheDir, backend) else null
            if (current.key != expected) {
                idleJob?.cancel()
                idleJob = null
                idleEpoch++
                disposeLocked()
            }
        }
    }

    suspend fun unload() = unload {}

    /** Run a disk mutation before another embedding request can initialize an engine. */
    suspend fun unload(afterClose: suspend () -> Unit) = withContext(Dispatchers.Default + NonCancellable) {
        mutex.withLock {
            idleJob?.cancel()
            idleJob = null
            idleEpoch++
            disposeLocked()
            afterClose()
        }
    }

    private fun acquireLocked(key: Key): EmbeddingEngine {
        loaded?.let { if (it.key == key) return it.engine }
        val hardware = LiteRtModelMetadata.hardwareInfo(File(key.path))
        hardware?.requireTextBackend(key.backend.name)
        disposeLocked()
        val start = SystemClock.elapsedRealtime()
        val beforePss = Debug.getPss()
        val engine = EmbeddingEngine(
            EmbeddingEngineConfig(
                modelPath = key.path,
                backend = when (key.backend) {
                    EmbeddingBackend.CPU -> Backend.CPU()
                    EmbeddingBackend.GPU -> Backend.GPU()
                },
                cacheDir = key.cacheDir,
            ),
        )
        try {
            engine.initialize()
        } catch (failure: Throwable) {
            if (engine.isInitialized()) {
                try {
                    engine.close()
                } catch (closeFailure: Throwable) {
                    failure.addSuppressed(closeFailure)
                }
            }
            Log.e(TAG, "Embedding initialization failed backend=${key.backend}", failure)
            throw failure
        }
        loaded = Loaded(key, engine)
        Log.i(TAG, "perf: embeddingInitMs=${SystemClock.elapsedRealtime() - start} backend=${key.backend} processPssBeforeKb=$beforePss processPssAfterKb=${Debug.getPss()}")
        return engine
    }

    private fun disposeLocked() {
        val current = loaded ?: return
        current.engine.close()
        loaded = null
    }

    private fun armIdleLocked() {
        idleJob?.cancel()
        idleJob = null
        val epoch = ++idleEpoch
        val timeout = idleTimeoutMs
        if (timeout == 0L || loaded == null) return
        val waitMs = idleReleaseWaitMs(lastUseAtMs, SystemClock.elapsedRealtime(), timeout, false)
        idleJob = scope.launch(Dispatchers.Default) {
            delay(waitMs)
            mutex.withLock {
                if (epoch == idleEpoch) {
                    val before = Debug.getPss()
                    val start = SystemClock.elapsedRealtime()
                    try {
                        disposeLocked()
                        Log.i(TAG, "perf: embeddingIdleReleased idleMs=${start - lastUseAtMs} timeoutMs=$timeout releaseMs=${SystemClock.elapsedRealtime() - start} processPssBeforeKb=$before processPssAfterKb=${Debug.getPss()}")
                    } catch (failure: Exception) {
                        Log.e(TAG, "Embedding idle release failed", failure)
                    } finally {
                        idleJob = null
                    }
                }
            }
        }
    }

    private companion object {
        const val TAG = "LiteRtEmbeddingRuntime"
    }
}

internal fun validateEmbeddingVectors(vectors: List<FloatArray>, expectedCount: Int) {
    check(expectedCount > 0 && vectors.size == expectedCount) { "Unexpected embedding count" }
    val dimension = vectors.first().size
    check(dimension > 0 && vectors.all { vector ->
        vector.size == dimension && vector.all { it.isFinite() } && vector.any { it != 0f }
    }) { "Invalid embedding vectors" }
}
