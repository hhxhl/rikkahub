package me.rerere.rikkahub.data.knowledge

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class KnowledgeIndexRequest(val library: String, val document: String, val name: String, val body: String, val semantic: Boolean)
data class KnowledgeIndexStatus(val library: String, val document: String, val name: String, val running: Boolean, val done: Int = 0, val total: Int = 0, val error: String? = null)

class KnowledgeIndexTasks(private val scope: CoroutineScope, private val repository: KnowledgeRepository) {
    private val mutableStatus = MutableStateFlow<KnowledgeIndexStatus?>(null)
    val status = mutableStatus.asStateFlow()
    private var failed: KnowledgeIndexRequest? = null

    @Synchronized
    fun submit(request: KnowledgeIndexRequest): Boolean {
        if (mutableStatus.value?.running == true) return false
        failed = null
        mutableStatus.value = KnowledgeIndexStatus(request.library, request.document, request.name, true)
        scope.launch {
            try {
                repository.index(request.library, request.document, request.body, request.semantic, request.name) { done, total ->
                    mutableStatus.value = mutableStatus.value?.copy(done = done, total = total)
                }
                synchronized(this@KnowledgeIndexTasks) {
                    mutableStatus.value = mutableStatus.value?.copy(running = false)
                }
            } catch (e: CancellationException) {
                synchronized(this@KnowledgeIndexTasks) {
                    failed = request
                    mutableStatus.value = mutableStatus.value?.copy(running = false, error = "索引已取消")
                }
                throw e
            } catch (e: Exception) {
                synchronized(this@KnowledgeIndexTasks) {
                    failed = request
                    mutableStatus.value = mutableStatus.value?.copy(running = false, error = e.message ?: "索引失败")
                }
            }
        }
        return true
    }

    @Synchronized
    fun retry(): Boolean = failed?.let { submit(it) } ?: false

    @Synchronized
    fun dismiss() {
        if (mutableStatus.value?.running != true) {
            failed = null
            mutableStatus.value = null
        }
    }
}
