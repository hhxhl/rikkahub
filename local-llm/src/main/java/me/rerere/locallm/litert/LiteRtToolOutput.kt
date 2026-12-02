package me.rerere.locallm.litert

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Only the text sent to LiteRT is compacted. UIMessagePart.Tool.output (and thus cloud
 * providers, saved transcript, search cards and citation IDs) keeps the original JSON.
 *
 * Never feed the lengthy shared tool description or its example citation URLs back to a
 * small local model. Likewise, avoid presenting the entire search API response as a
 * sample answer: a small model may reproduce it instead of answering the user.
 */
/**
 * Split the same per-batch allowance among calls from the SAME native generation.
 * Subsequent native batches must not shrink results already installed in KV.
 * For non-LiteRT call IDs there is no reliable batch identity: use a stable per-call cap.
 * The minimum allows a compact status/ID envelope; total prefill remains guarded by
 * Provider cold budgeting and Runtime live KV budgeting.
 */
internal fun stableToolOutputByteLimit(historyBudget: Int, callId: String, callIds: List<String>): Int {
    val batch = localToolBatchId(callId)
    val count = if (batch == null) 1 else callIds.distinct().count { localToolBatchId(it) == batch }
    // Allocate half of the history token budget to each complete batch, then
    // convert via the measurement adapter. Same allowance as before (2 B/token).
    val batchBytes = LiteRtTokenEstimator.estimatedTextByteCapacity(historyBudget) / 2
    return (batchBytes / count.coerceAtLeast(1)).coerceIn(128L, Int.MAX_VALUE.toLong()).toInt()
}

private fun String.utf8Size(): Int = toByteArray(Charsets.UTF_8).size

// Status, identifiers and other operation facts must never be clipped or fabricated.
private val essentialResultFields = setOf("success", "error", "code", "action", "id", "url", "status", "read_only",
    "count", "has_more", "publishedDate", "start", "end", "due", "reminder", "all_day")

private fun isEssentialResultField(key: String): Boolean =
    key in essentialResultFields || key.endsWith("_id")

private fun parseStructuredResult(text: String): JsonElement? {
    val trimmed = text.trim()
    // Do not mistake unquoted plain text for a JSON primitive.
    if (trimmed.firstOrNull() !in listOf('{', '[', '"') &&
        trimmed !in listOf("true", "false", "null") &&
        trimmed.toDoubleOrNull() == null) return null
    return runCatching { Json.parseToJsonElement(trimmed) }.getOrNull()
}

internal fun compactLocalToolOutput(toolName: String, rawOutput: String, maxBytes: Int = Int.MAX_VALUE): String {
    require(maxBytes > 0)
    val output = if (toolName == "search_web") compactLocalSearchOutput(rawOutput) else rawOutput
    if (output.utf8Size() <= maxBytes) return output

    val parsed = parseStructuredResult(output)
    if (parsed is JsonObject && toolName == "app_control") {
        return compactAppControlOutput(parsed, maxBytes)
    }
    if (parsed != null) return compactStructuredToolOutput(parsed, maxBytes)

    // Only genuinely unstructured text may be shortened as plain text.
    val marker = "\n[Tool output shortened for local context]"
    if (maxBytes <= marker.length) return utf8Prefix(output, maxBytes)
    return utf8Prefix(output, maxBytes - marker.length) + marker
}

/**
 * App launch targets and candidate records are identifiers, not free text.
 * Preserve complete records and a safe correction instruction. Reduce the
 * number of candidates only when necessary and mark the result truncated.
 * Never present a shortened package or an apparently empty candidate list
 * when a real candidate exists. The normal context budget still applies.
 */
private fun compactAppControlOutput(root: JsonObject, maxBytes: Int): String {
    val candidates = root["candidates"] as? JsonArray
    val core = root.filterKeys {
        isEssentialResultField(it) || it in setOf("target", "package", "client_repeat_blocked", "client_repeat_success")
    }
    val hasError = "error" in root
    val blocked = root["client_repeat_blocked"] == JsonPrimitive(true)
    val minimum = if (candidates.isNullOrEmpty()) 0 else 1
    for (count in (candidates?.size ?: 0) downTo minimum) {
        val compact = buildJsonObject {
            core.forEach { (key, value) -> put(key, value) }
            if (candidates != null) put("candidates", JsonArray(candidates.take(count)))
            if (hasError && candidates != null) {
                // Keep the actionable meaning of message/retry_instruction without
                // duplicating lengthy prose from the shared repeat-failure guard.
                put("message", if (count > 0) {
                    "Use intended package or ask; never repeat failed target."
                } else {
                    "Ask for exact app name or package; never repeat failed target."
                })
            } else if (blocked) {
                put("retry_instruction", "Change arguments or ask; never repeat failed call.")
            }
            put("truncated", true)
        }.toString()
        if (compact.utf8Size() <= maxBytes) return compact
    }
    throw LocalContextBudgetException("App launch result identifiers or candidates exceed the local output budget; increase context or reduce tools.")
}

/**
 * Preserve valid JSON when a result exceeds its allowance. Try retaining a prefix
 * of records with progressively shorter free text, then a root status/ID envelope.
 * A truncated array is explicitly wrapped rather than pretending it is complete.
 */
private fun compactStructuredToolOutput(value: JsonElement, maxBytes: Int): String {
    fun fits(candidate: JsonElement): String? = candidate.toString().takeIf { it.utf8Size() <= maxBytes }
    val root = when (value) {
        is JsonObject -> value
        is JsonArray -> buildJsonObject { put("items", value) }
        is JsonPrimitive -> buildJsonObject { put("result", value) }
    }

    // Keep at least one meaningful record before considering an empty list.
    for (textBytes in listOf(280, 120, 64, 24, 0)) {
        for (items in listOf(20, 10, 5, 3, 2, 1)) {
            val shortened = shrinkResult(root, items, textBytes) as JsonObject
            val candidate = JsonObject(shortened + ("truncated" to JsonPrimitive(true)))
            fits(candidate)?.let { return it }
        }
    }

    // Never report a fabricated success/failure, alter an ID, or replace an error
    // with an empty result. If even the essential envelope cannot fit, fail closed.
    val essential = root.filterKeys(::isEssentialResultField)
    val marker = JsonPrimitive(true)
    val envelope = JsonObject(essential + ("truncated" to marker))
    fits(envelope)?.let { return it }
    // Never silently return a misleading empty object.
    throw LocalContextBudgetException("Tool result status or identifiers exceed the local JSON output budget; increase context or reduce tools.")
}

private fun shrinkResult(value: JsonElement, maxItems: Int, maxTextBytes: Int): JsonElement = when (value) {
    is JsonObject -> buildJsonObject {
        for ((key, child) in value) {
            if (isEssentialResultField(key) && child is JsonPrimitive) {
                put(key, child)
            } else if (key == "error") {
                // Structured errors may contain a code and message. Preserve the
                // original error object rather than lose its failure semantics.
                put(key, child)
            } else if (child is JsonPrimitive && child.isString) {
                if (maxTextBytes > 0) {
                    put(key, JsonPrimitive(utf8Prefix(child.content, maxTextBytes)))
                }
            } else {
                put(key, shrinkResult(child, maxItems, maxTextBytes))
            }
        }
    }
    is JsonArray -> JsonArray(value.take(maxItems).map { shrinkResult(it, maxItems, maxTextBytes) })
    is JsonPrimitive -> if (value.isString) JsonPrimitive(utf8Prefix(value.content, maxTextBytes)) else value
}

/** Truncate by UTF-8 bytes without splitting surrogate pairs. */
internal fun utf8Prefix(text: String, maxBytes: Int): String {
    if (maxBytes <= 0) return ""
    var index = 0
    var used = 0
    while (index < text.length) {
        val cp = text.codePointAt(index)
        val bytes = when {
            cp <= 0x7f -> 1
            cp <= 0x7ff -> 2
            cp <= 0xffff -> 3
            else -> 4
        }
        if (bytes > maxBytes - used) break
        used += bytes
        index += Character.charCount(cp)
    }
    return text.substring(0, index)
}

internal fun compactLocalSearchOutput(rawOutput: String): String {
    val parsed = parseStructuredResult(rawOutput)
    val payload = parsed as? JsonObject ?: return parsed?.toString() ?: safeCharPrefix(rawOutput, 500)
    // Errors and other non-search-shaped payloads must not turn into an empty
    // successful search result.
    if ("error" in payload || "success" in payload && payload["success"] == JsonPrimitive(false) ||
        payload["items"] !is JsonArray) return payload.toString()
    val items = (payload["items"] as? JsonArray).orEmptyItems()
    return buildJsonObject {
        if (items.size > 3) put("truncated", true)
        // Provider-supplied answer can be useful, but not if it dominates 4096-token context.
        payload["answer"].stringOrNull()?.takeIf(String::isNotBlank)?.let {
            put("answer", safeCharPrefix(it, 320))
        }
        put("items", JsonArray(items.take(3).mapNotNull { element ->
            val item = element as? JsonObject ?: return@mapNotNull null
            buildJsonObject {
                for (key in listOf("id", "title", "url", "publishedDate")) {
                    item[key].stringOrNull()?.let { put(key, it) }
                }
                item["text"].stringOrNull()?.takeIf(String::isNotBlank)?.let {
                    put("text", safeCharPrefix(it, 280))
                }
                val highlights = (item["highlights"] as? JsonArray).orEmptyItems()
                    .mapNotNull { it.stringOrNull() }.take(2)
                    .map { JsonPrimitive(safeCharPrefix(it, 120)) }
                if (highlights.isNotEmpty()) put("highlights", JsonArray(highlights))
            }
        }))
    }.toString()
}

private fun safeCharPrefix(text: String, limit: Int): String {
    val prefix = text.take(limit)
    return if (prefix.lastOrNull()?.isHighSurrogate() == true) prefix.dropLast(1) else prefix
}

private fun JsonElement?.stringOrNull(): String? = (this as? JsonPrimitive)
    ?.takeIf { it.isString }
    ?.content

private fun JsonArray?.orEmptyItems(): List<JsonElement> = this?.toList().orEmpty()
