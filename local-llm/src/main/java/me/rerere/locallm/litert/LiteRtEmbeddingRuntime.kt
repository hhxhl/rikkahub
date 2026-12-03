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
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Independent, text-only embedding runtime. Never owns or modifies the generation
 * engine or its Conversation. The owner must call unload when disposing its scope.
 */
class LiteRtEmbeddingRuntime(
    private val scope: CoroutineScope,
    private val idleTimeoutMs: Long = 60_000L,
) {
    init {
        require(idleTimeoutMs >= 0)
    }

    private data class Key(
        val path: String,
        val size: Long,
        val modified: Long,
        val cacheDir: String?,
    )

    private data class Loaded(val key: Key, val engine: EmbeddingEngine)

    private val mutex = Mutex()
    private var loaded: Loaded? = null
    private var idleJob: Job? = null
    private var idleEpoch = 0L

    suspend fun embed(
        modelPath: String,
        text: String,
        cacheDir: String? = null,
    ): FloatArray = embedBatch(modelPath, listOf(text), cacheDir).single()

    suspend fun embedBatch(
        modelPath: String,
        texts: List<String>,
        cacheDir: String? = null,
    ): List<FloatArray> {
        val inputs = texts.toList()
        if (inputs.isEmpty()) return emptyList()
        require(inputs.all { it.isNotBlank() }) { "Embedding input must not be blank" }
        return withContext(Dispatchers.Default) {
            mutex.withLock {
                idleJob?.cancel()
                idleEpoch++
                try {
                    val file = File(modelPath).canonicalFile
                    require(file.isFile && file.canRead()) { "Embedding model is not readable" }
                    val key = Key(file.path, file.length(), file.lastModified(), cacheDir)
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
                    Log.i(TAG, "perf: embeddingMs=${SystemClock.elapsedRealtime() - start} batch=${inputs.size} dimension=${vectors.first().size} processPssKb=${Debug.getPss()}")
                    vectors
                } finally {
                    armIdleLocked()
                }
            }
        }
    }

    suspend fun unload() = withContext(Dispatchers.Default + NonCancellable) {
        mutex.withLock {
            idleJob?.cancel()
            idleJob = null
            idleEpoch++
            disposeLocked()
        }
    }

    private fun acquireLocked(key: Key): EmbeddingEngine {
        loaded?.let { if (it.key == key) return it.engine }
        disposeLocked()
        val start = SystemClock.elapsedRealtime()
        val beforePss = Debug.getPss()
        val engine = EmbeddingEngine(
            EmbeddingEngineConfig(
                modelPath = key.path,
                backend = Backend.CPU(),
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
            throw failure
        }
        loaded = Loaded(key, engine)
        Log.i(TAG, "perf: embeddingInitMs=${SystemClock.elapsedRealtime() - start} backend=CPU processPssBeforeKb=$beforePss processPssAfterKb=${Debug.getPss()}")
        return engine
    }

    private fun disposeLocked() {
        val current = loaded ?: return
        current.engine.close()
        loaded = null
    }

    private fun armIdleLocked() {
        if (idleTimeoutMs == 0L || loaded == null) return
        val epoch = ++idleEpoch
        idleJob = scope.launch(Dispatchers.Default) {
            delay(idleTimeoutMs)
            mutex.withLock {
                if (epoch == idleEpoch) {
                    val before = Debug.getPss()
                    val start = SystemClock.elapsedRealtime()
                    disposeLocked()
                    idleJob = null
                    Log.i(TAG, "perf: embeddingIdleReleased releaseMs=${SystemClock.elapsedRealtime() - start} processPssBeforeKb=$before processPssAfterKb=${Debug.getPss()}")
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
