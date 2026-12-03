package me.rerere.rikkahub.data.knowledge

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.sqrt

internal fun chunkText(text: String, size: Int = 480, overlap: Int = 64): List<String> {
    require(size > 0 && overlap in 0 until size)
    val points = text.codePoints().toArray()
    val result = mutableListOf<String>()
    var start = 0
    while (start < points.size) {
        val end = minOf(start + size, points.size)
        String(points, start, end - start).trim().takeIf { it.isNotEmpty() }?.let(result::add)
        if (end == points.size) break
        start = end - overlap
    }
    return result
}

internal fun lexicalTerms(text: String): List<String> {
    val result = mutableListOf<String>()
    val pattern = Regex("[\\p{IsHan}]+|[\\p{L}\\p{N}_&&[^\\p{IsHan}]]+")
    for (match in pattern.findAll(text.lowercase(Locale.ROOT))) {
        val word = match.value
        val points = word.codePoints().toArray()
        if (points.all { Character.UnicodeScript.of(it) == Character.UnicodeScript.HAN }) {
            for (i in points.indices) {
                result.add(String(points, i, 1))
                if (i + 1 < points.size) result.add(String(points, i, 2))
            }
        } else result.add(word)
    }
    return result
}

internal fun encodeVector(vector: FloatArray): ByteArray {
    require(vector.isNotEmpty() && vector.all { it.isFinite() } && vector.any { it != 0f })
    return ByteBuffer.allocate(vector.size * 4).order(ByteOrder.LITTLE_ENDIAN).apply {
        vector.forEach { putFloat(it) }
    }.array()
}

internal fun decodeVector(bytes: ByteArray): FloatArray {
    require(bytes.isNotEmpty() && bytes.size % 4 == 0)
    val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    return FloatArray(bytes.size / 4) { buffer.float }.also {
        require(it.all { value -> value.isFinite() } && it.any { value -> value != 0f })
    }
}

internal fun cosine(a: FloatArray, b: FloatArray): Double {
    require(a.size == b.size && a.isNotEmpty())
    var dot = 0.0
    var aa = 0.0
    var bb = 0.0
    for (i in a.indices) {
        val x = a[i].toDouble()
        val y = b[i].toDouble()
        dot += x * y
        aa += x * x
        bb += y * y
    }
    return if (aa > 0 && bb > 0) (dot / sqrt(aa * bb)).coerceIn(-1.0, 1.0) else 0.0
}
