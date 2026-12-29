package me.rerere.rikkahub.data.ai.transformers

import androidx.core.net.toFile
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.DocumentMetadata
import me.rerere.ai.ui.toMetadata
import me.rerere.rikkahub.data.ai.tools.DocumentReadPolicy
import me.rerere.rikkahub.data.ai.tools.READ_DOCUMENT_TOOL
import me.rerere.rikkahub.data.ai.tools.documentPageCount
import me.rerere.rikkahub.data.ai.tools.takeWholeChars
import me.rerere.rikkahub.data.files.DocumentContent
import me.rerere.rikkahub.data.files.DocumentReader
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.files.shortId

/** 把附件变成文字发给模型：短的附上全文，长的在有读取工具时只附开头一段 */
class DocumentAsPromptTransformer(private val documentReader: DocumentReader) : InputMessageTransformer {
    override suspend fun transform(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> = withContext(Dispatchers.IO) {
        messages.map { message ->
            val documents = message.parts.filterIsInstance<UIMessagePart.Document>()
            if (documents.isEmpty()) return@map message
            val prompts = documents.map { document ->
                val content = documentReader.read(document)
                UIMessagePart.Text(
                    buildDocumentPrompt(
                        document = document,
                        content = content,
                        path = resolveWorkspacePath(document),
                        canReadMore = ctx.canReadDocuments,
                        policy = ctx.documentPolicy,
                    ),
                    metadata = if (ctx.documentPolicy.local && ctx.canReadDocuments &&
                        content is DocumentContent.Text && content.text.length > ctx.documentPolicy.inlineChars
                    ) DocumentMetadata(documentPreview = true).toMetadata() else null
                )
            }
            message.copy(parts = prompts.asReversed() + message.parts)
        }
    }

    // 上传文件保存在 filesDir/upload 下, 该目录通过 proot 挂载到 workspace 的 /upload
    // 返回文件在 workspace 内的绝对路径, 便于 AI 用 workspace 工具直接读取原始文件
    private fun resolveWorkspacePath(document: UIMessagePart.Document): String? {
        val file = runCatching { document.url.toUri().toFile() }.getOrNull() ?: return null
        if (file.parentFile?.name != FileFolders.UPLOAD) return null
        return "/upload/${file.name}"
    }
}

internal fun buildDocumentPrompt(
    document: UIMessagePart.Document,
    content: DocumentContent,
    path: String?,
    canReadMore: Boolean,
    policy: DocumentReadPolicy = DocumentReadPolicy(),
): String {
    val text = when (content) {
        is DocumentContent.Text -> content.text
        is DocumentContent.Unreadable -> content.reason
    }
    val previewOnly = (canReadMore || policy.local) && text.length > policy.inlineChars
    return buildString {
        append("<UploadFile")
        if (previewOnly) append(" id=\"${document.shortId}\"")
        append(" name=\"${document.fileName}\"")
        if (path != null) append(" path=\"$path\"")
        if (previewOnly) {
            append(" chars=\"${text.length}\"")
            documentPageCount(text)?.let { append(" pages=\"$it\"") }
        }
        appendLine(">")
        appendLine("```")
        appendLine(if (previewOnly) text.takeWholeChars(policy.previewChars) else text)
        appendLine("```")
        if (previewOnly) {
            if (canReadMore) appendLine("[Preview only. Use $READ_DOCUMENT_TOOL with this id to read or search the rest.]")
            else appendLine("[Preview only. Remaining text is not available in this request.]")
        }
        append("</UploadFile>")
    }
}
