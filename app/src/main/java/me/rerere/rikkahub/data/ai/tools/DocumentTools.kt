package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.DocumentMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toMetadata
import me.rerere.rikkahub.data.files.DocumentContent
import me.rerere.rikkahub.data.files.shortId
import me.rerere.rikkahub.utils.jsonPrimitiveOrNull

const val READ_DOCUMENT_TOOL = "read_document"

/** 超过这个长度的附件不直接附上全文，只给开头一段，让模型用 [READ_DOCUMENT_TOOL] 按需读取 */
internal const val MAX_INLINE_DOCUMENT_CHARS = 20_000

internal const val DOCUMENT_PREVIEW_CHARS = 1_000

// 绑定本地工作区时超过 32K 字符的工具输出会被截断存成文件，单次返回要明显小于它
private const val MAX_READ_CHARS = 20_000
private const val MAX_SEARCH_RESULTS = 20
private const val SNIPPET_CONTEXT_CHARS = 80

/** Cloud defaults are unchanged; LiteRT limits are resolved once per turn from its actual input capacity. */
data class DocumentReadPolicy(
    val inlineChars: Int = MAX_INLINE_DOCUMENT_CHARS,
    val previewChars: Int = DOCUMENT_PREVIEW_CHARS,
    val readChars: Int = MAX_READ_CHARS,
    val searchResults: Int = MAX_SEARCH_RESULTS,
    val snippetChars: Int = SNIPPET_CONTEXT_CHARS,
    val local: Boolean = false,
) {
    companion object {
        fun forLocal(inputCapacity: Int, documentCount: Int, remainingTokens: Int = inputCapacity): DocumentReadPolicy {
            // Conservative: a UTF-16 character may need three UTF-8 bytes; LiteRT estimates 2 bytes/token.
            // Divide the document allowance across attachments, and reserve room for labels and tool output.
            val available = minOf(inputCapacity, remainingTokens.coerceAtLeast(0))
            val inline = (minOf(inputCapacity / 9, available / 3) / documentCount.coerceAtLeast(1)).coerceIn(2, 800)
            return DocumentReadPolicy(
                inlineChars = inline,
                previewChars = minOf(inline, (inputCapacity / 24).coerceIn(2, 128)),
                readChars = (inputCapacity / 6).coerceIn(24, 500),
                searchResults = if (inputCapacity >= 5500) 5 else 3,
                snippetChars = (inputCapacity / 100).coerceIn(8, 40),
                local = true,
            )
        }
    }
}

/**
 * 对话里有长附件时才提供读取工具。
 *
 * [documents] 是本轮历史里的全部附件，包括已经被压缩掉的：压缩后模型仍然可以回头查，工具列表也不会来回变，
 * 影响提示词缓存。
 */
internal suspend fun createDocumentTools(
    documents: List<UIMessagePart.Document>,
    policy: DocumentReadPolicy = DocumentReadPolicy(),
    read: (UIMessagePart.Document) -> DocumentContent,
): List<Tool> {
    val available = documents.distinctBy { it.shortId }
    val hasLongDocument = withContext(Dispatchers.IO) {
        available.any { document ->
            (read(document) as? DocumentContent.Text)?.let { it.text.length > policy.inlineChars } == true
        }
    }
    if (!hasLongDocument) return emptyList()
    return listOf(readDocumentTool(available, read, policy))
}

internal fun List<UIMessage>.attachedDocuments(): List<UIMessagePart.Document> =
    flatMap { it.parts.filterIsInstance<UIMessagePart.Document>() }

private fun readDocumentTool(
    documents: List<UIMessagePart.Document>,
    read: (UIMessagePart.Document) -> DocumentContent,
    policy: DocumentReadPolicy,
) = Tool(
    name = READ_DOCUMENT_TOOL,
    description = if (policy.local) "Read attached file by ID and offset, or search for text. Continue using next offset." else """
        Read or search a file the user attached to this conversation. Long attachments appear in the conversation
        as an <UploadFile> with an id and only a short preview; use this tool to get the rest.
        Without `query`, returns up to ${policy.readChars} characters starting at `offset`; continue from the returned next offset.
        With `query`, returns the matching snippets with their offsets, which can be used to read the surrounding text.
        To find specific information, search first. To summarize or translate the whole file, read it through to the end.
        If the id is unknown, the available files are listed.
    """.trimIndent(),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("file_id", buildJsonObject {
                    put("type", "string")
                    put("description", "The id attribute of the <UploadFile>")
                })
                put("offset", buildJsonObject {
                    put("type", "integer")
                    put("description", "Character position to start reading or searching from (default: 0)")
                })
                put("query", buildJsonObject {
                    put("type", "string")
                    put("description", "Text to search for, case-insensitive. Not a regular expression. Omit to read")
                })
            },
            required = listOf("file_id"),
        )
    },
    execute = { input ->
        val fileId = input.stringParam("file_id")?.trim().orEmpty()
        val offset = input.jsonObject["offset"]?.jsonPrimitiveOrNull?.intOrNull?.coerceAtLeast(0) ?: 0
        val query = input.stringParam("query")?.trim().orEmpty()
        val document = documents.find { it.shortId == fileId }
        val maxQueryChars = if (policy.local) (policy.readChars / 4).coerceIn(4, 64) else 256
        val output = if (query.length > maxQueryChars) {
            "[ERROR, search query is too long]"
        } else if (document == null) {
            buildString {
                appendLine("[ERROR, unknown file_id: ${fileId.takeWholeChars(80)}. Available files:]")
                documents.let { if (policy.local) it.take(5) else it }.forEach { appendLine("${it.shortId}: ${it.fileName.takeWholeChars(if (policy.local) 80 else it.fileName.length)}") }
                if (policy.local && documents.size > 5) appendLine("More attachments: use their preview IDs.")
            }.trimEnd()
        } else {
            withContext(Dispatchers.IO) {
                when (val content = read(document)) {
                    is DocumentContent.Unreadable -> content.reason
                    is DocumentContent.Text ->
                        if (query.isEmpty()) {
                            readDocumentRange(content.text, offset, policy.readChars)
                        } else {
                            searchDocument(
                                content.text, query, offset,
                                if (policy.local) minOf(policy.searchResults,
                                    (policy.readChars / (policy.snippetChars * 3 + query.length + 35)).coerceAtLeast(1)
                                ) else policy.searchResults,
                                policy.snippetChars,
                            )
                        }
                }
            }
        }
        listOf(
            UIMessagePart.Text(
                text = output,
                metadata = document?.let { DocumentMetadata(documentName = it.fileName).toMetadata() },
            )
        )
    },
)

private fun JsonElement.stringParam(key: String): String? = jsonObject[key]?.jsonPrimitiveOrNull?.contentOrNull

internal fun readDocumentRange(text: String, offset: Int, maxChars: Int = MAX_READ_CHARS): String {
    if (offset >= text.length) return outOfRange(text, offset)
    val start = text.charBoundary(offset)
    var end = text.charBoundary(minOf(start + maxChars, text.length))
    if (end < text.length) {
        // 尽量在换行处断开；最后一个换行太靠前时不管它，免得一次只返回一小段
        val lineBreak = text.lastIndexOf('\n', end - 1)
        if (lineBreak >= start + maxChars / 2) end = lineBreak + 1
    }
    val next = if (end < text.length) "next offset: $end" else "end of file"
    return "[chars $start-$end of ${text.length}, $next]\n${text.substring(start, end)}"
}

internal fun searchDocument(text: String, query: String, offset: Int, maxResults: Int = MAX_SEARCH_RESULTS, snippetChars: Int = SNIPPET_CONTEXT_CHARS): String {
    if (offset >= text.length) return outOfRange(text, offset)
    val matches = mutableListOf<IntRange>()
    var matchCount = 0
    query.toLooseRegex().findAll(text, offset).forEach {
        matchCount++
        if (matches.size <= maxResults) matches.add(it.range)
    }
    val from = if (offset > 0) " from offset $offset" else ""
    if (matches.isEmpty()) return "[no matches$from]"
    val sections = text.sectionMarkers()
    return buildString {
        append("[${matchCount} matches$from")
        if (matchCount > maxResults) {
            append(", showing the first $maxResults, next offset: ${matches[maxResults].first}")
        }
        append("]")
        matches.take(maxResults).forEach { range ->
            val start = text.charBoundary((range.first - snippetChars).coerceAtLeast(0))
            val end = text.charBoundary(minOf(range.last + 1 + snippetChars, start + snippetChars * 3 + query.length, text.length))
            val section = sections.lastOrNull { it.first <= range.first }?.let { " (${it.second})" }.orEmpty()
            append("\noffset ${range.first}$section: ...")
            append(text.substring(start, end).replace(WHITESPACE, " ").trim())
            append("...")
        }
    }
}

/** PDF 的页数；其他格式没有页码标记，返回 null */
internal fun documentPageCount(text: String): Int? = PAGE_MARKER.findAll(text).count().takeIf { it > 0 }

/** 从开头截取不超过 [maxChars] 个字符，不会切开代理对 */
internal fun String.takeWholeChars(maxChars: Int): String = substring(0, charBoundary(minOf(maxChars, length)))

private val WHITESPACE = Regex("\\s+")

// PdfParser 和 PptxParser 在每页开头写的标记
private val PAGE_MARKER = Regex("^---Page (\\d+):$", RegexOption.MULTILINE)
private val SLIDE_MARKER = Regex("^## Slide (\\d+)$", RegexOption.MULTILINE)

private fun String.sectionMarkers(): List<Pair<Int, String>> =
    PAGE_MARKER.findAll(this).map { it.range.first to "page ${it.groupValues[1]}" }.toList().ifEmpty {
        SLIDE_MARKER.findAll(this).map { it.range.first to "slide ${it.groupValues[1]}" }.toList()
    }

/** PDF 提取的文字会在行尾断开词语和句子，所以查询里的空白可以匹配换行，汉字之间也允许有空白 */
private fun String.toLooseRegex(): Regex {
    val points = codePoints().toArray()
    val pattern = StringBuilder()
    points.forEachIndexed { i, point ->
        val previous = points.getOrNull(i - 1)
        when {
            Character.isWhitespace(point) -> if (previous == null ||
                !Character.isWhitespace(previous)) {
                pattern.append("\\s+")
            }
            else -> {
                if (previous != null && Character.isIdeographic(previous) && Character.isIdeographic(point)) {
                    pattern.append("\\s*")
                }
                pattern.append(Regex.escape(String(Character.toChars(point))))
            }
        }
    }
    return Regex(pattern.toString(), RegexOption.IGNORE_CASE)
}

private fun String.charBoundary(index: Int): Int =
    if (index in 1..<length && this[index].isLowSurrogate() && this[index - 1].isHighSurrogate()) index - 1 else index

private fun outOfRange(text: String, offset: Int) =
    "[ERROR, offset $offset is out of range, the file has ${text.length} characters]"
