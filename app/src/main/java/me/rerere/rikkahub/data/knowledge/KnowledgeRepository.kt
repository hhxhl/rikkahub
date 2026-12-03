package me.rerere.rikkahub.data.knowledge

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.locallm.LocalRuntime
import me.rerere.locallm.LocalRuntimePreferences
import me.rerere.locallm.litert.LiteRtEmbeddingRuntime
import me.rerere.rikkahub.data.datastore.SettingsStore
import java.io.File

class KnowledgeRepository(
    private val store: KnowledgeStore,
    private val settings: SettingsStore,
    private val prefs: LocalRuntimePreferences,
    private val runtime: LiteRtEmbeddingRuntime,
) {
    private data class ModelFile(val path: String, val identity: String)
    private suspend fun selected(): ModelFile? = withContext(Dispatchers.IO) {
        val config = settings.awaitLoaded()
        val id = config.embeddingModelId ?: return@withContext null
        val model = config.providers.filterIsInstance<ProviderSetting.LiteRtLocal>()
            .filter { it.enabled }.flatMap { it.models }.firstOrNull { it.id == id && it.type == ModelType.EMBEDDING }
            ?: return@withContext null
        val path = prefs.installedModels(LocalRuntime.LiteRT)[model.modelId] ?: return@withContext null
        val file = File(path).canonicalFile
        if (!file.isFile || !file.canRead()) return@withContext null
        // Version by file identity; replacing a model invalidates its old vectors.
        ModelFile(file.path, "raw-v1:${file.path}:${file.length()}:${file.lastModified()}")
    }

    suspend fun index(library: String, document: String, text: String, semantic: Boolean = true) {
        val chunks = withContext(Dispatchers.Default) { chunkText(text) }
        val model = if (semantic) checkNotNull(selected()) { "No local embedding model selected" } else null
        val vectors = model?.let { m ->
            chunks.chunked(8).flatMap { batch -> runtime.embedBatch(m.path, batch) }
        }
        check(model == null || selected() == model) { "Embedding model changed during indexing" }
        store.replace(library, document, text, model?.identity, chunks.mapIndexed { i, chunk ->
            IndexedChunk(chunk, vectors?.get(i))
        })
    }

    suspend fun search(library: String, query: String, mode: KnowledgeSearchMode = KnowledgeSearchMode.HYBRID, limit: Int = 3, minCosine: Double = 0.5): List<KnowledgeHit> {
        if (query.isBlank()) return emptyList()
        val model = if (mode == KnowledgeSearchMode.KEYWORD) null else selected()
        val vector = model?.let { runtime.embed(it.path, query) }
        check(model == null || selected() == model) { "Embedding model changed during search" }
        return store.search(library, query, model?.identity, vector, mode, limit, minCosine)
    }

    suspend fun reindex(library: String, document: String) {
        val text = checkNotNull(store.original(document)) { "Document not found" }
        index(library, document, text)
    }

    suspend fun delete(document: String) = store.delete(document)
}
