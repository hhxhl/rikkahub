package me.rerere.rikkahub.data.knowledge

import org.junit.Assert.*
import org.junit.Test

class KnowledgeMathTest {
    @Test fun chunksPreserveUnicodeAndOverlap() {
        assertEquals(listOf("甲😀乙", "乙丙丁"), chunkText("甲😀乙丙丁", 3, 1))
    }
    @Test fun chineseTerms() {
        assertTrue("网络" in lexicalTerms("家庭网络 WireGuard"))
        assertTrue("wireguard" in lexicalTerms("家庭网络 WireGuard"))
    }
    @Test fun vectorRoundTrip() {
        val a = floatArrayOf(1f, -2f, 3f)
        assertArrayEquals(a, decodeVector(encodeVector(a)), 0f)
        assertEquals(1.0, cosine(a, a), 1e-8)
        assertEquals(0.0, cosine(floatArrayOf(1f, 0f), floatArrayOf(0f, 1f)), 1e-8)
    }
    @Test(expected = IllegalArgumentException::class) fun rejectsNonFinite() {
        encodeVector(floatArrayOf(Float.NaN))
    }
}
