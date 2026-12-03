package me.rerere.rikkahub.data.knowledge

import android.test.AndroidTestCase
import kotlinx.coroutines.runBlocking

@Suppress("DEPRECATION")
class KnowledgeStoreTest : AndroidTestCase() {
    fun testIndexSearchReplaceDelete() = runBlocking {
        KnowledgeStore(context, null).use { store ->
            store.replace("a", "doc", "家庭网络", "m1", listOf(IndexedChunk("家庭网络", floatArrayOf(1f, 0f))))
            store.replace("b", "other", "家庭网络", "m1", listOf(IndexedChunk("家庭网络", floatArrayOf(1f, 0f))))
            assertEquals("doc", store.search("a", "网络", null, null, KnowledgeSearchMode.KEYWORD, 3, 0.5).single().documentId)
            assertEquals("doc", store.search("a", "remote", "m1", floatArrayOf(1f, 0f), KnowledgeSearchMode.SEMANTIC, 3, 0.5).single().documentId)
            assertTrue(store.search("a", "remote", "m2", floatArrayOf(1f, 0f), KnowledgeSearchMode.SEMANTIC, 3, 0.5).isEmpty())
            assertEquals(1, store.cachedVectors("doc", "m1").size)
            store.replace("a", "doc", "日历", null, listOf(IndexedChunk("日历", null)))
            assertTrue(store.search("a", "网络", null, null, KnowledgeSearchMode.KEYWORD, 3, 0.5).isEmpty())
            assertEquals("日历", store.original("doc"))
            store.delete("doc")
            assertTrue(store.search("a", "日历", null, null, KnowledgeSearchMode.KEYWORD, 3, 0.5).isEmpty())
        }
    }
}
