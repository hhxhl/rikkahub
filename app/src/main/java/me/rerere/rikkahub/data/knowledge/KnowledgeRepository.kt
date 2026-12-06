package me.rerere.rikkahub.data.knowledge

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import me.rerere.rikkahub.AppScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.collect
import me.rerere.locallm.litert.EmbeddingBackend
import me.rerere.rikkahub.data.datastore.Settings
import kotlinx.coroutines.withContext
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.locallm.LocalRuntime
import me.rerere.locallm.LocalRuntimePreferences
import me.rerere.locallm.litert.LiteRtEmbeddingRuntime
import me.rerere.rikkahub.data.datastore.SettingsStore
import java.io.File
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.CancellationException
import android.util.Log
import me.rerere.rikkahub.data.model.KnowledgeTask
import me.rerere.rikkahub.data.model.pruneKnowledgeReferences
import me.rerere.rikkahub.data.repository.ConversationRepository

class KnowledgeRepository(
    private val store: KnowledgeStore,
    private val settings: SettingsStore,
    private val prefs: LocalRuntimePreferences,
    private val runtime: LiteRtEmbeddingRuntime,
    private val conversations: ConversationRepository,
) {
    private val mutations = Mutex()
    private val _cleanupRevision = MutableStateFlow(0L)
    val cleanupRevision = _cleanupRevision.asStateFlow()
    private data class ModelFile(val path: String, val identity: String, val gemma: Boolean, val backend: EmbeddingBackend)
    private fun selectedModel(config: Settings, enabledOnly: Boolean = true) =
        config.providers.filterIsInstance<ProviderSetting.LiteRtLocal>()
            .filter { !enabledOnly || it.enabled }.flatMap { it.models }
            .firstOrNull { it.id == config.embeddingModelId && it.type == ModelType.EMBEDDING }

    private suspend fun migrateBackend(config: Settings) {
        prefs.migrateLegacyEmbeddingBackend(
            selectedModel(config, enabledOnly = false)?.modelId, config.embeddingBackend.name,
        )
    }

    private suspend fun selected(): ModelFile? = withContext(Dispatchers.IO) {
        val config = settings.awaitLoaded()
        migrateBackend(config)
        resolve(config, prefs.installedModels(LocalRuntime.LiteRT),
            prefs.modelAcceleratorsFlow(LocalRuntime.LiteRT).first())
    }

    private fun resolve(config: Settings, installed: Map<String, String>, accelerators: Map<String, String>): ModelFile? {
        val model = selectedModel(config) ?: return null
        val path = installed[model.modelId] ?: return null
        val file = File(path).canonicalFile
        if (!file.isFile || !file.canRead()) return null
        // Version by file identity; replacing a model invalidates its old vectors.
        val gemma = model.modelId.contains("embeddinggemma", ignoreCase = true) || file.name.contains("embeddinggemma", ignoreCase = true)
        val version = if (gemma) "gemma-search-v3" else "raw-v3"
        return ModelFile(file.path, "$version:${file.path}:${file.length()}:${file.lastModified()}", gemma, EmbeddingBackend.fromStored(accelerators[model.modelId]))
    }

    suspend fun validLibraryIds(): Set<String> = store.libraries().mapTo(HashSet()) { it.id }

    /** A failed database read is not evidence that any library was deleted. */
    suspend fun validLibraryIdsOrNull(): Set<String>? = try {
        validLibraryIds()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w("KnowledgeRepository", "Unable to validate knowledge references; preserving configuration", e)
        null
    }

    private suspend fun existingLibraryIds(ids: Set<String>): Set<String> =
        if (ids.isEmpty()) emptySet() else validLibraryIds().intersect(ids)

    // The library database is authoritative. Never prune from an unavailable/failed read.
    // Serialize with library creation/deletion so a newly created library is not mistaken for an orphan.
    private suspend fun pruneAssociationsLocked(reason: String) {
        val valid = validLibraryIds()
        try {
            var removed = 0
            if (settings.awaitLoaded().assistants.any { assistant -> assistant.knowledgeBaseIds.any { it !in valid } }) {
                settings.update { current ->
                    val updated = current.assistants.map { assistant ->
                        val pruned = assistant.pruneKnowledgeReferences(valid)
                        removed += assistant.knowledgeBaseIds.size - pruned.knowledgeBaseIds.size
                        pruned
                    }
                    if (updated == current.assistants) current else current.copy(assistants = updated)
                }
            }
            val conversationCount = conversations.pruneKnowledgeReferences(valid)
            Log.i("KnowledgeRepository", "stage=cleanup reason=$reason validLibraryIds=$valid removedAssistantRefs=$removed updatedConversations=$conversationCount")
        } finally {
            // Active sessions own their in-memory configuration; notify even if persistence failed.
            _cleanupRevision.value += 1
        }
    }

    fun preloadForChat(scope: AppScope, libraryIds: Set<String>, isCurrent: () -> Boolean = { true }, conversationId: String? = null) {
        scope.launch(Dispatchers.IO) {
            try {
                if (!isCurrent()) {
                    Log.i("KnowledgeRepository", "stage=preload conversationId=$conversationId embeddingPreload=skipped reason=page-not-current")
                    return@launch
                }
                val validLibraries = existingLibraryIds(libraryIds)
                Log.i("KnowledgeRepository", "stage=preload-validation conversationId=$conversationId knowledgeBaseIds=$libraryIds validLibraryIds=$validLibraries")
                if (validLibraries.isEmpty()) {
                    Log.i("KnowledgeRepository", "stage=preload conversationId=$conversationId embeddingPreload=skipped reason=no-valid-library")
                    return@launch
                }
                val model = selected()
                if (model == null) {
                    Log.i("KnowledgeRepository", "stage=preload conversationId=$conversationId embeddingPreload=skipped reason=no-resolved-model")
                    return@launch
                }
                if (!isCurrent()) {
                    Log.i("KnowledgeRepository", "stage=preload conversationId=$conversationId embeddingPreload=skipped reason=page-not-current")
                    return@launch
                }
                Log.i("KnowledgeRepository", "stage=preload conversationId=$conversationId embeddingPreload=requested backend=${model.backend}")
                runtime.preload(model.path, model.backend, isCurrent = isCurrent)
                if (selected() != model) invalidateSelection()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("KnowledgeRepository", "Embedding preload failed", e)
            }
        }
    }

    private suspend fun invalidateSelection() {
        val model = selected()
        runtime.invalidateUnless(model?.path, model?.backend)
    }

    suspend fun observeSelection() = withContext(Dispatchers.IO) {
        migrateBackend(settings.awaitLoaded())
        try {
            mutations.withLock { pruneAssociationsLocked("startup") }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("KnowledgeRepository", "Knowledge association startup cleanup failed", e)
        }
        combine(
            settings.settingsFlow.filter { !it.init },
            prefs.installedModelsFlow(LocalRuntime.LiteRT),
            prefs.modelAcceleratorsFlow(LocalRuntime.LiteRT),
        ) { config, installed, accelerators ->
            resolve(config, installed, accelerators)
        }.distinctUntilChanged().collect { model ->
            try {
                invalidateSelection()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("KnowledgeRepository", "Embedding selection invalidation failed backend=${model?.backend}", e)
            }
        }
    }

    suspend fun index(library: String, document: String, text: String, semantic: Boolean = true, name: String? = null, onProgress: (Int, Int) -> Unit = { _, _ -> }) = mutations.withLock {
        indexLocked(library, document, text, semantic, name, onProgress)
    }

    private suspend fun indexLocked(library: String, document: String, text: String, semantic: Boolean, name: String? = null, onProgress: (Int, Int) -> Unit = { _, _ -> }) {
        val documentName = name ?: store.documents(library).firstOrNull { it.id == document }?.name.orEmpty()
        val parsed = knowledgeText(text, documentName)
        val chunks = withContext(Dispatchers.Default) { chunkText(parsed.body) }
        val indexIdentitySuffix = java.security.MessageDigest.getInstance("SHA-256")
            .digest(parsed.title.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) }
        val model = if (semantic) checkNotNull(selected()) { "No local embedding model selected" } else null
        val vectors = model?.let { m ->
            val cached = store.cachedVectors(document, m.identity + ":title=" + indexIdentitySuffix).toMutableMap()
            val missing = chunks.distinct().filterNot { it in cached }
            var done = 0
            onProgress(done, missing.size)
            for (batch in missing.chunked(8)) {
                val generated = runtime.embedBatch(m.path, batch.map { if (m.gemma) "title: ${parsed.title} | text: $it" else it }, backend = m.backend)
                batch.zip(generated).forEach { (text, vector) -> cached[text] = vector }
                done += batch.size
                onProgress(done, missing.size)
            }
            chunks.map { checkNotNull(cached[it]) }
        }
        check(model == null || selected() == model) { "Embedding model changed during indexing" }
        store.replace(library, document, text, model?.let { it.identity + ":title=" + indexIdentitySuffix }, chunks.mapIndexed { i, chunk ->
            IndexedChunk(chunk, vectors?.get(i))
        }, name)
    }

    suspend fun search(library: String, query: String, mode: KnowledgeSearchMode = KnowledgeSearchMode.HYBRID, limit: Int = 3, minCosine: Double = 0.65, task: KnowledgeTask = KnowledgeTask.SEARCH): List<KnowledgeHit> {
        return search(setOf(library), query, mode, limit, minCosine, task)
    }

    suspend fun search(libraries: Set<String>, query: String, mode: KnowledgeSearchMode, limit: Int, minCosine: Double, task: KnowledgeTask = KnowledgeTask.SEARCH, conversationId: String? = null): List<KnowledgeHit> {
        if (query.isBlank() || libraries.isEmpty()) {
            Log.i("KnowledgeRepository", "stage=search conversationId=$conversationId decision=skip reason=${if (libraries.isEmpty()) "no-library" else "blank-query"} knowledgeBaseIds=$libraries")
            return emptyList()
        }
        val started = android.os.SystemClock.elapsedRealtime()
        val validLibraries = existingLibraryIds(libraries)
        Log.i("KnowledgeRepository", "stage=search-validation conversationId=$conversationId knowledgeBaseIds=$libraries validLibraryIds=$validLibraries mode=$mode")
        if (validLibraries.isEmpty()) {
            Log.i("KnowledgeRepository", "stage=search conversationId=$conversationId decision=skip reason=no-valid-library")
            return emptyList()
        }
        val model = if (mode == KnowledgeSearchMode.KEYWORD) null else selected()
        Log.i("KnowledgeRepository", "stage=search conversationId=$conversationId decision=search embedding=${if (model != null) "requested" else "skipped"} reason=${when { mode == KnowledgeSearchMode.KEYWORD -> "keyword-only"; model == null -> "no-resolved-model"; else -> "eligible" }} backend=${model?.backend}")
        val vector = try {
            model?.let { runtime.embed(it.path, if (it.gemma) task.formatQuery(query) else query, backend = it.backend) }?.also {
                check(selected() == model) { "Embedding model changed during search" }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (mode != KnowledgeSearchMode.HYBRID) throw e
            Log.w("KnowledgeRepository", "Semantic retrieval unavailable; using keywords", e)
            null
        }
        val sqlStart = android.os.SystemClock.elapsedRealtime()
        return store.search(validLibraries, query, model?.identity, vector, mode, limit, minCosine).also {
            val end = android.os.SystemClock.elapsedRealtime()
            Log.i("KnowledgeRepository", "perf: mode=$mode task=${task.name} hits=${it.size} vectorMs=${sqlStart-started} sqliteMs=${end-sqlStart} totalMs=${end-started} threshold=$minCosine")
        }
    }

    suspend fun reindex(library: String, document: String) = mutations.withLock {
        val text = checkNotNull(store.original(document)) { "Document not found" }
        indexLocked(library, document, text, true)
    }

    suspend fun libraries() = store.libraries()
    suspend fun documents(library: String) = store.documents(library)
    suspend fun original(document: String) = store.original(document)
    suspend fun saveLibrary(id: String, name: String) = mutations.withLock { store.saveLibrary(id, name) }
    suspend fun deleteLibrary(id: String) = mutations.withLock {
        // Complete reference cleanup even if the management page is closed after deletion.
        withContext(Dispatchers.IO + NonCancellable) {
            store.deleteLibrary(id)
            pruneAssociationsLocked("library-deleted")
        }
    }

    suspend fun delete(document: String) = mutations.withLock { store.delete(document) }
}
