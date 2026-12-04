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

data class KnowledgeLibrary(val id: String, val name: String)
data class KnowledgeDocument(val id: String, val library: String, val name: String, val semantic: Boolean, val chunks: Int)

internal data class IndexedChunk(val text: String, val vector: FloatArray?)

class KnowledgeStore(context: Context, databaseName: String? = "local_knowledge.db") : SQLiteOpenHelper(context, databaseName, null, 2) {
    override fun onConfigure(db: SQLiteDatabase) {
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE libraries (id TEXT PRIMARY KEY, name TEXT NOT NULL)")
        db.execSQL("CREATE TABLE documents (id TEXT PRIMARY KEY, library TEXT NOT NULL, body TEXT NOT NULL, model TEXT, name TEXT NOT NULL DEFAULT '文档')")
        db.execSQL("CREATE INDEX documents_library ON documents(library)")
        db.execSQL("CREATE TABLE chunks (id INTEGER PRIMARY KEY, document TEXT NOT NULL REFERENCES documents(id) ON DELETE CASCADE, ordinal INTEGER NOT NULL, body TEXT NOT NULL, vector BLOB, UNIQUE(document,ordinal))")
        db.execSQL("CREATE VIRTUAL TABLE chunk_fts USING fts4(terms, tokenize=unicode61)")
        db.execSQL("CREATE TRIGGER chunk_delete AFTER DELETE ON chunks BEGIN DELETE FROM chunk_fts WHERE docid=old.id; END")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("CREATE TABLE libraries (id TEXT PRIMARY KEY, name TEXT NOT NULL)")
            db.execSQL("INSERT INTO libraries(id,name) SELECT DISTINCT library,library FROM documents")
            db.execSQL("ALTER TABLE documents ADD COLUMN name TEXT NOT NULL DEFAULT '文档'")
        }
    }

    internal suspend fun replace(library: String, document: String, body: String, model: String?, chunks: List<IndexedChunk>, name: String? = null) = withContext(Dispatchers.IO) {
        require(library.isNotBlank() && document.isNotBlank())
        require(chunks.all { (it.vector != null) == (model != null) })
        require(chunks.mapNotNull { it.vector?.size }.distinct().size <= 1)
        val db = writableDatabase
        db.beginTransaction()
        try {
            val previousName = db.rawQuery("SELECT name FROM documents WHERE id=?", arrayOf(document)).use {
                if (it.moveToFirst()) it.getString(0) else null
            }
            db.insertWithOnConflict("libraries", null, ContentValues().apply {
                put("id", library); put("name", library)
            }, SQLiteDatabase.CONFLICT_IGNORE)
            db.delete("documents", "id=?", arrayOf(document))
            db.insertOrThrow("documents", null, ContentValues().apply {
                put("id", document); put("library", library); put("body", body); put("model", model); put("name", name ?: previousName ?: "文档")
            })
            chunks.forEachIndexed { index, chunk ->
                coroutineContext.ensureActive()
                val id = db.insertOrThrow("chunks", null, ContentValues().apply {
                    put("document", document); put("ordinal", index); put("body", chunk.text)
                    chunk.vector?.let { put("vector", encodeVector(it)) }
                })
                db.execSQL("INSERT INTO chunk_fts(docid,terms) VALUES (?,?)", arrayOf<Any>(id, lexicalTerms(chunk.text).joinToString(" ")))
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    suspend fun libraries(): List<KnowledgeLibrary> = withContext(Dispatchers.IO) {
        readableDatabase.rawQuery("SELECT id,name FROM libraries ORDER BY name,id", null).use { c ->
            buildList { while (c.moveToNext()) add(KnowledgeLibrary(c.getString(0), c.getString(1))) }
        }
    }

    suspend fun saveLibrary(id: String, name: String): Unit = withContext(Dispatchers.IO) {
        require(id.isNotBlank() && name.isNotBlank())
        writableDatabase.insertWithOnConflict("libraries", null, ContentValues().apply {
            put("id", id); put("name", name.trim())
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    suspend fun deleteLibrary(id: String): Unit = withContext(Dispatchers.IO) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("documents", "library=?", arrayOf(id))
            db.delete("libraries", "id=?", arrayOf(id))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    suspend fun documents(library: String): List<KnowledgeDocument> = withContext(Dispatchers.IO) {
        readableDatabase.rawQuery("SELECT d.id,d.name,d.model,(SELECT count(*) FROM chunks c WHERE c.document=d.id) FROM documents d WHERE d.library=? ORDER BY d.name,d.id", arrayOf(library)).use { c ->
            buildList { while (c.moveToNext()) add(KnowledgeDocument(c.getString(0), library, c.getString(1), !c.isNull(2), c.getInt(3))) }
        }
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

    internal suspend fun search(library: String, query: String, model: String?, vector: FloatArray?, mode: KnowledgeSearchMode, limit: Int, minCosine: Double): List<KnowledgeHit> = search(setOf(library), query, model, vector, mode, limit, minCosine)

    internal suspend fun search(libraries: Set<String>, query: String, model: String?, vector: FloatArray?, mode: KnowledgeSearchMode, limit: Int, minCosine: Double): List<KnowledgeHit> = withContext(Dispatchers.IO) {
        if (libraries.isEmpty()) return@withContext emptyList()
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
        val args = libraries.sorted().toMutableList()
        val libraryPlaceholders = libraries.joinToString(",") { "?" }
        if (keyword) { conditions += "c.id IN (SELECT docid FROM chunk_fts WHERE chunk_fts MATCH ?)"; args += match }
        if (semantic) { conditions += "((d.model=? OR substr(d.model,1,length(?)+7)=? || ':title=') AND c.vector IS NOT NULL)"; args += checkNotNull(model); args += model; args += model }
        val sql = "SELECT c.document,c.ordinal,c.body,c.vector,d.model FROM chunks c JOIN documents d ON c.document=d.id WHERE d.library IN ($libraryPlaceholders) AND (" + conditions.joinToString(" OR ") + ")"
        var candidates = 0
        var rejected = 0
        var maxCosine = -1.0
        db.rawQuery(sql, args.toTypedArray()).use { cursor ->
            while (cursor.moveToNext()) {
                coroutineContext.ensureActive()
                val body = cursor.getString(2)
                val lexical = if (keyword) lexicalTerms(body).toSet().count { it in termSet }.toDouble() / terms.size else 0.0
                val similarity = if (semantic && (cursor.getString(4) == model || cursor.getString(4)?.startsWith("$model:title=") == true) && !cursor.isNull(3)) {
                    val stored = decodeVector(cursor.getBlob(3))
                    val queryVector = checkNotNull(vector)
                    if (stored.size == queryVector.size) cosine(stored, queryVector) else -1.0
                } else -1.0
                candidates++
                maxCosine = maxOf(maxCosine, similarity)
                val relevant = semantic && similarity >= minCosine
                if (lexical <= 0 && !relevant) { rejected++; continue }
                val score = when {
                    mode == KnowledgeSearchMode.KEYWORD || !semantic -> lexical
                    mode == KnowledgeSearchMode.SEMANTIC -> similarity
                    else -> 0.65 * (if (relevant) similarity else 0.0) + 0.35 * lexical
                }
                heap.add(KnowledgeHit(cursor.getString(0), cursor.getInt(1), body, score))
                if (heap.size > limit) heap.poll()
            }
        }
        android.util.Log.i("KnowledgeRepository", "retrieval: candidates=$candidates rejected=$rejected maxCosine=$maxCosine")
        heap.toList().sortedByDescending { it.score }
    }
}
