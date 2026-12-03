package me.rerere.rikkahub.data.knowledge

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext
import java.util.PriorityQueue

enum class KnowledgeSearchMode { KEYWORD, SEMANTIC, HYBRID }

data class KnowledgeHit(val documentId: String, val ordinal: Int, val text: String, val score: Double)

internal data class IndexedChunk(val text: String, val vector: FloatArray?)

class KnowledgeStore(context: Context, databaseName: String? = "local_knowledge.db") : SQLiteOpenHelper(context, databaseName, null, 1) {
    override fun onConfigure(db: SQLiteDatabase) {
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE documents (id TEXT PRIMARY KEY, library TEXT NOT NULL, body TEXT NOT NULL, model TEXT)")
        db.execSQL("CREATE INDEX documents_library ON documents(library)")
        db.execSQL("CREATE TABLE chunks (id INTEGER PRIMARY KEY, document TEXT NOT NULL REFERENCES documents(id) ON DELETE CASCADE, ordinal INTEGER NOT NULL, body TEXT NOT NULL, vector BLOB, UNIQUE(document,ordinal))")
        db.execSQL("CREATE VIRTUAL TABLE chunk_fts USING fts4(terms, tokenize=unicode61)")
        db.execSQL("CREATE TRIGGER chunk_delete AFTER DELETE ON chunks BEGIN DELETE FROM chunk_fts WHERE docid=old.id; END")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        error("Missing knowledge database migration")
    }

    internal suspend fun replace(library: String, document: String, body: String, model: String?, chunks: List<IndexedChunk>) = withContext(Dispatchers.IO) {
        require(library.isNotBlank() && document.isNotBlank())
        require(chunks.all { (it.vector != null) == (model != null) })
        require(chunks.mapNotNull { it.vector?.size }.distinct().size <= 1)
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("documents", "id=?", arrayOf(document))
            db.insertOrThrow("documents", null, ContentValues().apply {
                put("id", document); put("library", library); put("body", body); put("model", model)
            })
            chunks.forEachIndexed { index, chunk ->
                coroutineContext.ensureActive()
                val id = db.insertOrThrow("chunks", null, ContentValues().apply {
                    put("document", document); put("ordinal", index); put("body", chunk.text)
                    chunk.vector?.let { put("vector", encodeVector(it)) }
                })
                db.execSQL("INSERT INTO chunk_fts(docid,terms) VALUES (?,?)", arrayOf(id, lexicalTerms(chunk.text).joinToString(" ")))
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    internal suspend fun cachedVectors(document: String, model: String): Map<String, FloatArray> = withContext(Dispatchers.IO) {
        val result = mutableMapOf<String, FloatArray>()
        readableDatabase.rawQuery(
            "SELECT c.body,c.vector FROM chunks c JOIN documents d ON c.document=d.id WHERE d.id=? AND d.model=? AND c.vector IS NOT NULL",
            arrayOf(document, model),
        ).use { cursor ->
            while (cursor.moveToNext()) {
                coroutineContext.ensureActive()
                result[cursor.getString(0)] = decodeVector(cursor.getBlob(1))
            }
        }
        result
    }

    suspend fun delete(document: String): Unit = withContext(Dispatchers.IO) {
        writableDatabase.delete("documents", "id=?", arrayOf(document))
    }

    suspend fun original(document: String): String? = withContext(Dispatchers.IO) {
        readableDatabase.rawQuery("SELECT body FROM documents WHERE id=?", arrayOf(document)).use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    }

    internal suspend fun search(library: String, query: String, model: String?, vector: FloatArray?, mode: KnowledgeSearchMode, limit: Int, minCosine: Double): List<KnowledgeHit> = withContext(Dispatchers.IO) {
        require(limit in 1..100 && minCosine in 0.0..1.0)
        val terms = lexicalTerms(query).distinct().take(64)
        val termSet = terms.toSet()
        val db = readableDatabase
        val heap = PriorityQueue<KnowledgeHit>(compareBy { it.score })
        val keyword = mode != KnowledgeSearchMode.SEMANTIC && terms.isNotEmpty()
        val semantic = mode != KnowledgeSearchMode.KEYWORD && model != null && vector != null
        if (!keyword && !semantic) return@withContext emptyList()
        // Use FTS to select lexical candidates; semantic candidates are streamed, not loaded into RAM.
        val match = terms.joinToString(" OR ") { "\"" + it.replace("\"", "\"\"") + "\"" }
        val conditions = mutableListOf<String>()
        val args = mutableListOf(library)
        if (keyword) { conditions += "c.id IN (SELECT docid FROM chunk_fts WHERE chunk_fts MATCH ?)"; args += match }
        if (semantic) { conditions += "(d.model=? AND c.vector IS NOT NULL)"; args += checkNotNull(model) }
        val sql = "SELECT c.document,c.ordinal,c.body,c.vector,d.model FROM chunks c JOIN documents d ON c.document=d.id WHERE d.library=? AND (" + conditions.joinToString(" OR ") + ")"
        db.rawQuery(sql, args.toTypedArray()).use { cursor ->
            while (cursor.moveToNext()) {
                coroutineContext.ensureActive()
                val body = cursor.getString(2)
                val lexical = if (keyword) lexicalTerms(body).toSet().count { it in termSet }.toDouble() / terms.size else 0.0
                val similarity = if (semantic && cursor.getString(4) == model && !cursor.isNull(3)) {
                    val stored = decodeVector(cursor.getBlob(3))
                    val queryVector = checkNotNull(vector)
                    if (stored.size == queryVector.size) cosine(stored, queryVector) else -1.0
                } else -1.0
                val relevant = semantic && similarity >= minCosine
                if (lexical <= 0 && !relevant) continue
                val score = when {
                    mode == KnowledgeSearchMode.KEYWORD || !semantic -> lexical
                    mode == KnowledgeSearchMode.SEMANTIC -> similarity
                    else -> 0.65 * (if (relevant) similarity else 0.0) + 0.35 * lexical
                }
                heap.add(KnowledgeHit(cursor.getString(0), cursor.getInt(1), body, score))
                if (heap.size > limit) heap.poll()
            }
        }
        heap.toList().sortedByDescending { it.score }
    }
}
