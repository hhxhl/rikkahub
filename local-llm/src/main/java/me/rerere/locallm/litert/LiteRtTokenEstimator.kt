package me.rerere.locallm.litert

/**
 * Temporary token measurement adapter for LiteRT-LM's Kotlin API.
 *
 * Policy lives in Provider/Runtime: reserve, declaration selection, history
 * compression and warm/cold reuse. This file owns only approximate measurement
 * and template/encoding allowances. Actual live KV counts still come from
 * Conversation.getTokenCount(). Replace these estimates with native preflight
 * counting when the Kotlin SDK exposes it; no policy change is implied.
 */
internal object LiteRtTokenEstimator {
    const val TEMPLATE_OVERHEAD_TOKENS = 96
    const val TOOL_OVERHEAD_TOKENS = 24
    private const val TOOL_RESULT_OVERHEAD_BYTES = 48

    private val COMPACT_TOOL_NAMES = setOf(
        "search_web", "scrape_web", "get_time_info", "eval_javascript",
        "ask_user", "chart_display", "calendar", "task",
        "device_info", "device_control", "media_control", "alarm_control",
        "app_control", "communication",
    )

    fun estimateTextTokens(utf8Bytes: Long): Int {
        require(utf8Bytes >= 0)
        return (utf8Bytes / 2 + utf8Bytes % 2).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    fun estimateTextTokens(text: String): Int =
        estimateTextTokens(text.toByteArray(Charsets.UTF_8).size.toLong())

    fun estimateToolTokens(name: String, json: String): Int {
        val raw = json.toByteArray(Charsets.UTF_8).size.toLong()
        // Compact built-ins may contain short localized hints. Keep the ASCII
        // estimate at 3 bytes/token and charge non-ASCII UTF-8 bytes at 2.
        // Unknown tools retain the conservative estimate for their whole schema.
        val estimated = if (name in COMPACT_TOOL_NAMES || name in atomicLiteRtToolNames) {
            val ascii = json.count { it.code <= 0x7F }.toLong()
            val nonAscii = raw - ascii
            // Round the combined weighted estimate once, not each subtotal.
            (2 * ascii + 3 * nonAscii + 5) / 6
        } else (raw + 1) / 2
        return (estimated + TOOL_OVERHEAD_TOKENS)
            .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    fun incrementalInputTokens(text: String, results: List<RuntimeToolResult>? = null): Int {
        val bytes = if (results != null) results.sumOf {
            it.name.toByteArray(Charsets.UTF_8).size.toLong() +
                it.output.toByteArray(Charsets.UTF_8).size + TOOL_RESULT_OVERHEAD_BYTES
        } else text.toByteArray(Charsets.UTF_8).size.toLong()
        return estimateTextTokens(bytes)
    }

    /** Inverse of the current conservative 2-byte/token text estimate. */
    fun estimatedTextByteCapacity(tokens: Int): Long =
        tokens.coerceAtLeast(0).toLong() * 2
}
