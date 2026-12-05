package me.rerere.ai.provider.providers.google

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.onFailure
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonArrayBuilder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.RemoteMcpApprovalPolicy
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.provider.providers.PartGroup
import me.rerere.ai.provider.providers.groupPartsByToolBoundary
import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.registry.ModelRegistry
import me.rerere.ai.ui.GoogleInteractionsMetadata
import me.rerere.ai.ui.ServerToolMetadata
import me.rerere.ai.ui.ServerToolProtocol
import me.rerere.ai.ui.ServerToolStatus
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.metadataAs
import me.rerere.ai.ui.toMetadata
import me.rerere.ai.util.configureReferHeaders
import me.rerere.ai.util.configureSessionHeaders
import me.rerere.ai.util.encodeBase64
import me.rerere.ai.util.json
import me.rerere.ai.util.mergeCustomBody
import me.rerere.ai.util.mergeCustomHeaders
import me.rerere.ai.util.parseErrorDetail
import me.rerere.ai.util.stringSafe
import me.rerere.common.http.await
import me.rerere.common.http.jsonArrayOrNull
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.common.http.jsonPrimitiveOrNull
import me.rerere.common.http.sse.newEventSource
import me.rerere.common.http.stringOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import kotlin.time.Clock
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "InteractionsAPI"

// Vertex 上的 Interactions API 只开放 global 和 us/eu 多区域，不支持 us-central1 这类单区域
internal val VERTEX_INTERACTIONS_LOCATIONS = setOf("global", "us", "eu")

/**
 * Gemini API 走 `{baseUrl}/interactions`；
 * Vertex 走 `/v1/projects/{project}/locations/{location}/interactions`，us/eu 多区域使用各自的 rep 域名。
 */
internal fun ProviderSetting.Google.interactionsUrl(): String {
    if (!vertexAI) return "$baseUrl/interactions"
    val host = if (location == "global") "aiplatform.googleapis.com" else "aiplatform.$location.rep.googleapis.com"
    return "https://$host/v1/projects/$projectId/locations/$location/interactions"
}

/**
 * Gemini Interactions API (`POST /v1beta/interactions`)，也用于 Vertex AI 服务账号。
 *
 * 默认由客户端管理完整历史（store=false）。可选的服务端历史仅在已验证的
 * 请求前缀上使用 previous_interaction_id；编辑、截断或更换配置时重新建立链。
 *
 * 鉴权（API key 或服务账号 access token）由 [authorize] 注入。
 */
internal class InteractionsAPI(
    private val client: OkHttpClient,
    private val authorize: suspend (ProviderSetting.Google, Request) -> Request = { _, request -> request },
) {
    private val history = InteractionHistory()
    private val noRetryClient by lazy { client.newBuilder().retryOnConnectionFailure(false).build() }

    private fun requestClient(params: TextGenerationParams): OkHttpClient =
        if (params.remoteMcpTools.isNotEmpty()) noRetryClient else client

    suspend fun generateText(
        providerSetting: ProviderSetting.Google,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): TextGenerationResult = withContext(Dispatchers.IO) {
        val fullBody = buildRequestBody(messages, params, stream = false, vertexAI = providerSetting.vertexAI)
        val attempt = history.prepare(interactionHistoryScope(providerSetting, params), fullBody)
        suspend fun send(body: JsonObject): JsonObject {
            val request = buildRequest(providerSetting, params, body)
            return requestClient(params).newCall(request).await().use { response ->
                val raw = response.body.string()
                if (!response.isSuccessful) {
                    if (isPreviousInteractionMissing(response.code, raw)) throw PreviousInteractionMissing()
                    throw Exception("Failed to get response: ${response.code} $raw")
                }
                json.parseToJsonElement(raw).jsonObject
            }
        }
        val response = try {
            send(attempt.body)
        } catch (e: PreviousInteractionMissing) {
            if (!attempt.continued) throw e
            history.invalidate(attempt)
            send(attempt.fullBody)
        }
        val result = parseInteraction(response, fallbackModel = params.model.modelId)
        if (response["continuation_token"] == null) {
            rememberHistory(attempt, result.id, result.finishReason, result.message)
        }
        result
    }

    private fun rememberHistory(
        attempt: InteractionHistory.Attempt,
        id: String?,
        status: String?,
        message: UIMessage,
    ) {
        if (attempt.scope == null || id.isNullOrBlank()) return
        // Normalize via the same serializer used for the next request. Failure to
        // reconstruct a prefix must not affect an otherwise successful generation.
        runCatching {
            val output = buildInput(listOf(message)).filterNot {
                it.jsonObjectOrNull?.stringOrNull("type") == "function_result"
            }
            history.remember(attempt, id, status, output)
        }
    }

    fun streamText(
        providerSetting: ProviderSetting.Google,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): Flow<StreamChunk> = flow {
        val fullBody = buildRequestBody(messages, params, stream = true, vertexAI = providerSetting.vertexAI)
        val attempt = history.prepare(interactionHistoryScope(providerSetting, params), fullBody)
        val started = AtomicBoolean(false)
        var emitted = false
        try {
            streamRequest(providerSetting, params, attempt.body, attempt) { started.set(true) }.collect {
                emitted = true
                emit(it)
            }
        } catch (e: PreviousInteractionMissing) {
            // An interaction may already have executed a remote tool even before
            // visible text arrives. Never replay after any accepted server event.
            if (!attempt.continued || started.get() || emitted) throw e
            history.invalidate(attempt)
            streamRequest(providerSetting, params, attempt.fullBody, attempt) {}.collect { emit(it) }
        }
    }.flowOn(Dispatchers.IO)

    private fun streamRequest(
        providerSetting: ProviderSetting.Google,
        params: TextGenerationParams,
        requestBody: JsonObject,
        attempt: InteractionHistory.Attempt,
        onStarted: () -> Unit,
    ): Flow<StreamChunk> = callbackFlow {
        val request = buildRequest(providerSetting, params, requestBody)
        val decoder = InteractionsStreamDecoder(fallbackModel = params.model.modelId)
        val handler = if (attempt.scope != null) StreamChunkHandler(params.model) else null
        var captured: List<UIMessage>? = handler?.let { listOf(UIMessage.user("")) }

        fun sendChunks(chunks: Iterable<StreamChunk>) {
            chunks.forEach { chunk ->
                if (handler != null) {
                    captured = captured?.let { current ->
                        runCatching { handler.handle(current, chunk) }.getOrNull()
                    }
                }
                trySend(chunk).onFailure {
                    Log.w(TAG, "onEvent: chunk dropped")
                }
            }
        }

        val listener = object : EventSourceListener() {
            override fun onEvent(
                eventSource: EventSource,
                id: String?,
                type: String?,
                data: String
            ) {
                try {
                    onStarted()
                    val result = decoder.accept(SseEvent(id = id, event = type, data = data))
                    sendChunks(result.chunks)
                    if (result.completed) {
                        val terminal = decoder.completedInteraction
                        val message = captured?.lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT }
                        if (terminal != null && message != null && terminal["continuation_token"] == null) {
                            rememberHistory(attempt, terminal.stringOrNull("id"), terminal.stringOrNull("status"), message)
                        }
                        close()
                    }
                } catch (e: Throwable) {
                    Log.e(TAG, "Failed to parse stream event (${e.javaClass.simpleName})")
                    close(e)
                }
            }

            override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) {
                var exception = t

                val bodyRaw = response?.body?.stringSafe()
                if (isPreviousInteractionMissing(response?.code, bodyRaw)) {
                    close(PreviousInteractionMissing())
                    return
                }
                try {
                    if (!bodyRaw.isNullOrBlank()) {
                        exception = json.parseToJsonElement(bodyRaw).parseErrorDetail()
                    } else if (t == null && response != null) {
                        exception = Exception("Unknown error: ${response.code}")
                    }
                } catch (e: Throwable) {
                    Log.w(TAG, "onFailure: failed to parse error response")
                } finally {
                    close(exception ?: Exception("Stream failed"))
                }
            }

            override fun onClosed(eventSource: EventSource) {
                sendChunks(decoder.onClosed())
                close()
            }
        }

        val eventSource = requestClient(params).newEventSource(request, listener)

        awaitClose {
            eventSource.cancel()
        }
        // trySend 在缓冲满时会静默丢弃 delta，导致回复中间缺字 (#1295)，因此缓冲必须无界
    }.buffer(Channel.UNLIMITED).flowOn(Dispatchers.IO)

    private suspend fun buildRequest(
        providerSetting: ProviderSetting.Google,
        params: TextGenerationParams,
        requestBody: JsonObject,
    ): Request {
        val url = providerSetting.interactionsUrl()
        val request = Request.Builder()
            .url(url)
            .headers(providerSetting.mergeCustomHeaders(params.customHeaders))
            .configureSessionHeaders(url, params.sessionId)
            .post(json.encodeToString(requestBody).toRequestBody("application/json".toMediaType()))
            .configureReferHeaders(providerSetting.baseUrl)
            .build()
        return authorize(providerSetting, request)
    }

    internal fun buildRequestBody(
        messages: List<UIMessage>,
        params: TextGenerationParams,
        stream: Boolean,
        vertexAI: Boolean = false,
    ): JsonObject = buildJsonObject {
        put("model", params.model.modelId)
        put("stream", stream)
        put("store", false)

        val outputsImage = params.model.outputModalities.contains(Modality.IMAGE)

        val systemMessage = messages.firstOrNull { it.role == MessageRole.SYSTEM }
        if (systemMessage != null && !outputsImage) {
            put(
                "system_instruction",
                systemMessage.parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
            )
        }

        put("input", buildInput(messages))

        val generationConfig = buildJsonObject {
            if (params.temperature != null) put("temperature", params.temperature)
            if (params.topP != null) put("top_p", params.topP)
            if (params.maxTokens != null) put("max_output_tokens", params.maxTokens)
            if (params.model.abilities.contains(ModelAbility.REASONING)) {
                put("thinking_summaries", "auto")
                thinkingLevel(params)?.let { put("thinking_level", it) }
            }
        }
        if (generationConfig.isNotEmpty()) put("generation_config", generationConfig)

        if (outputsImage) {
            putJsonArray("response_format") {
                add(buildJsonObject { put("type", "text") })
                add(buildJsonObject { put("type", "image") })
            }
        }

        // Interactions API 的 tools 是扁平数组，函数工具和内置工具写在同一个 key 下
        val useFunctionTools =
            params.tools.isNotEmpty() && params.model.abilities.contains(ModelAbility.TOOL)
        val builtInTools = buildList {
            params.model.effectiveBuiltInTools().forEach { tool ->
                when (tool) {
                    BuiltInTools.Search -> add(buildJsonObject { put("type", "google_search") })
                    BuiltInTools.UrlContext -> add(buildJsonObject { put("type", "url_context") })
                    BuiltInTools.CodeExecution -> add(buildJsonObject { put("type", "code_execution") })
                    BuiltInTools.GoogleMaps -> {
                        // Do not read or forward device coordinates.
                        add(buildJsonObject { put("type", "google_maps") })
                    }
                    is BuiltInTools.FileSearch -> if (!vertexAI && tool.stores.isNotBlank()) {
                        val stores = tool.resourceNames()
                        require(stores.isNotEmpty() && stores.all { it.matches(Regex("fileSearchStores/[A-Za-z0-9_-]+")) }) {
                            "File Search requires valid fileSearchStores/<id> resource names."
                        }
                        add(buildJsonObject {
                            put("type", "file_search")
                            putJsonArray("file_search_store_names") {
                                stores.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) }
                            }
                        })
                    }
                    BuiltInTools.ImageGeneration -> Unit
                }
            }
        }
        val remoteTools = params.remoteMcpTools
        require(remoteTools.isEmpty() || params.model.abilities.contains(ModelAbility.TOOL)) {
            "Gemini remote MCP requires a tool-capable model."
        }
        if (useFunctionTools || builtInTools.isNotEmpty() || remoteTools.isNotEmpty()) {
            putJsonArray("tools") {
                if (useFunctionTools) {
                    params.tools.forEach { tool ->
                        add(buildJsonObject {
                            put("type", "function")
                            put("name", tool.name)
                            put("description", tool.description)
                            put("parameters", json.encodeToJsonElement(tool.parameters()))
                        })
                    }
                }
                builtInTools.forEach { add(it) }
                remoteTools.forEach { server ->
                    require(server.approvalPolicy == RemoteMcpApprovalPolicy.NO_APPROVAL) {
                        "Gemini remote MCP requires explicit No approval."
                    }
                    require(server.label.matches(Regex("[A-Za-z0-9_]{1,64}"))) {
                        "Invalid Gemini MCP server name."
                    }
                    require(server.url.toHttpUrlOrNull()?.let {
                        it.isHttps && it.username.isEmpty() && it.password.isEmpty()
                    } == true) { "Gemini remote MCP requires an HTTPS server URL." }
                    add(buildJsonObject {
                        put("type", "mcp_server")
                        put("name", server.label)
                        put("url", server.url)
                        val headers = server.headers.toMutableMap()
                        server.authorization?.let { token ->
                            headers.keys.filter { it.equals("Authorization", ignoreCase = true) }
                                .forEach { headers.remove(it) }
                            headers["Authorization"] = "Bearer $token"
                        }
                        if (headers.isNotEmpty()) {
                            put("headers", buildJsonObject {
                                headers.forEach { (name, value) -> put(name, value) }
                            })
                        }
                    })
                }
            }
        }

        // safety_settings 只在 Vertex 上可用，Gemini API 的 Interactions 会直接拒绝该参数
    }.mergeCustomBody(params.customBody)

    // Interactions API 只接受 thinking_level，没有 thinkingBudget
    private fun thinkingLevel(params: TextGenerationParams): String? = when (params.reasoningLevel) {
        ReasoningLevel.AUTO -> null
        ReasoningLevel.OFF -> {
            val supportsMinimal = ModelRegistry.GEMINI_3_SERIES.match(modelId = params.model.modelId) ||
                ModelRegistry.GEMINI_4.match(modelId = params.model.modelId)
            if (supportsMinimal) "minimal" else "low"
        }
        ReasoningLevel.LOW -> "low"
        ReasoningLevel.MEDIUM -> "medium"
        ReasoningLevel.HIGH -> "high"
        ReasoningLevel.XHIGH, ReasoningLevel.MAX -> "xhigh"
    }

    internal fun buildInput(messages: List<UIMessage>): JsonArray = buildJsonArray {
        messages
            .filter { it.role != MessageRole.SYSTEM && it.isValidToUpload() }
            .forEach { message ->
                if (message.role == MessageRole.ASSISTANT) {
                    addModelSteps(message)
                } else {
                    addUserStep(message)
                }
            }
    }

    private fun JsonArrayBuilder.addUserStep(message: UIMessage) {
        val content = message.parts.mapNotNull { it.toInteractionsContent() }
        if (content.isEmpty()) return
        add(buildJsonObject {
            put("type", "user_input")
            putJsonArray("content") { content.forEach { add(it) } }
        })
    }

    private fun JsonArrayBuilder.addModelSteps(message: UIMessage) {
        val contentBuffer = mutableListOf<JsonObject>()

        fun flushContent() {
            if (contentBuffer.isEmpty()) return
            val content = contentBuffer.toList()
            contentBuffer.clear()
            add(buildJsonObject {
                put("type", "model_output")
                putJsonArray("content") { content.forEach { add(it) } }
            })
        }

        for (group in groupPartsByToolBoundary(message.parts)) {
            when (group) {
                is PartGroup.Content -> group.parts.forEach { part ->
                    when (part) {
                        is UIMessagePart.Reasoning -> {
                            // 没有 Interactions 签名的思考来自其他协议，无法作为 thought step 回传
                            val signature = part.metadataAs<GoogleInteractionsMetadata>()?.signature
                                ?: return@forEach
                            flushContent()
                            add(buildJsonObject {
                                put("type", "thought")
                                put("signature", signature)
                                if (part.reasoning.isNotEmpty()) {
                                    putJsonArray("summary") {
                                        add(buildJsonObject {
                                            put("type", "text")
                                            put("text", part.reasoning)
                                        })
                                    }
                                }
                            })
                        }

                        is UIMessagePart.ServerTool -> {
                            val steps = part.toInteractionsServerToolSteps()
                            if (steps.isNotEmpty()) {
                                flushContent()
                                steps.forEach { add(it) }
                            }
                        }

                        is UIMessagePart.Text, is UIMessagePart.Image ->
                            part.toInteractionsContent()?.let { contentBuffer.add(it) }

                        else -> {}
                    }
                }

                is PartGroup.Tools -> {
                    flushContent()
                    // 同一批并发工具调用需先输出全部 function_call，再输出对应结果
                    group.tools.forEach { tool ->
                        add(buildJsonObject {
                            put("type", "function_call")
                            put("id", tool.toolCallId)
                            put("name", tool.toolName)
                            put("arguments", tool.inputAsJson())
                            tool.metadataAs<GoogleInteractionsMetadata>()?.signature?.let {
                                put("signature", it)
                            }
                        })
                    }
                    group.tools.forEach { tool ->
                        add(buildJsonObject {
                            put("type", "function_result")
                            put("call_id", tool.toolCallId)
                            put("name", tool.toolName)
                            putJsonArray("result") {
                                val content = tool.output
                                    .filter { it is UIMessagePart.Text || it is UIMessagePart.Image }
                                    .mapNotNull { it.toInteractionsContent() }
                                if (content.isEmpty()) {
                                    add(buildJsonObject {
                                        put("type", "text")
                                        put("text", " ")
                                    })
                                } else {
                                    content.forEach { add(it) }
                                }
                            }
                        })
                    }
                }
            }
        }

        flushContent()
    }

    private fun UIMessagePart.toInteractionsContent(): JsonObject? = when (this) {
        is UIMessagePart.Text -> if (text.isEmpty()) {
            null
        } else {
            buildJsonObject {
                put("type", "text")
                put("text", text)
            }
        }

        is UIMessagePart.Image -> encodeBase64(false).getOrNull()?.let { encoded ->
            buildJsonObject {
                put("type", "image")
                if (encoded.base64.startsWith("http")) {
                    put("uri", encoded.base64)
                } else {
                    put("mime_type", encoded.mimeType)
                    // data URL 会原样返回，这里只取 base64 数据部分
                    put("data", encoded.base64.substringAfter(";base64,"))
                }
            }
        }

        is UIMessagePart.Video -> encodeBase64(false).getOrNull()?.let { base64Data ->
            buildJsonObject {
                put("type", "video")
                put("mime_type", "video/mp4")
                put("data", base64Data)
            }
        }

        is UIMessagePart.Audio -> encodeBase64(false).getOrNull()?.let { base64Data ->
            buildJsonObject {
                put("type", "audio")
                put("mime_type", "audio/mp3")
                put("data", base64Data)
            }
        }

        else -> null
    }

    private fun UIMessagePart.ServerTool.toInteractionsServerToolSteps(): List<JsonObject> {
        val metadata = metadataAs<ServerToolMetadata>() ?: return emptyList()
        if (metadata.protocol != ServerToolProtocol.GOOGLE_INTERACTIONS) return emptyList()
        // call 与 result 必须成对回传，流被中断导致缺少结果时整体丢弃
        val call = metadata.call ?: return emptyList()
        val result = metadata.result ?: return emptyList()
        return listOf(call, result)
    }

    internal fun parseInteraction(interaction: JsonObject, fallbackModel: String? = null): TextGenerationResult {
        val parts = mutableListOf<UIMessagePart>()
        val annotations = mutableListOf<UIMessageAnnotation>()

        interaction["steps"]?.jsonArrayOrNull.orEmpty().forEachIndexed { index, element ->
            val step = element.jsonObjectOrNull ?: return@forEachIndexed
            val type = step.stringOrNull("type") ?: return@forEachIndexed
            when {
                type == "thought" -> {
                    val now = Clock.System.now()
                    parts.add(
                        UIMessagePart.Reasoning(
                            reasoning = step["summary"]?.jsonArrayOrNull.orEmpty()
                                .mapNotNull { it.jsonObjectOrNull?.stringOrNull("text") }
                                .joinToString(""),
                            createdAt = now,
                            finishedAt = now,
                            metadata = interactionsSignatureMetadata(step.stringOrNull("signature")),
                        )
                    )
                }

                type == "model_output" -> step["content"]?.jsonArrayOrNull.orEmpty().forEach { item ->
                    val content = item.jsonObjectOrNull ?: return@forEach
                    when (content.stringOrNull("type")) {
                        "text" -> {
                            parts.add(UIMessagePart.Text(content.stringOrNull("text") ?: ""))
                            annotations.addAll(content["annotations"].toInteractionsAnnotations())
                        }

                        "image" -> content.stringOrNull("data")?.let { data ->
                            val mimeType = content.stringOrNull("mime_type") ?: "image/png"
                            parts.add(UIMessagePart.Image(url = "data:$mimeType;base64,$data"))
                        }
                    }
                }

                type == "function_call" -> parts.add(
                    UIMessagePart.Tool(
                        toolCallId = step.stringOrNull("id") ?: "${interaction.stringOrNull("id")}:tool-$index",
                        toolName = step.stringOrNull("name") ?: "",
                        input = step["arguments"]?.let(json::encodeToString) ?: "",
                        output = emptyList(),
                        metadata = interactionsSignatureMetadata(step.stringOrNull("signature")),
                    )
                )

                isInteractionsServerToolCall(type) -> parts.add(
                    UIMessagePart.ServerTool(
                        toolCallId = step.stringOrNull("id") ?: "",
                        toolName = step.stringOrNull("name") ?: type.removeSuffix("_call"),
                        input = step["arguments"],
                        status = ServerToolStatus.IN_PROGRESS,
                        metadata = ServerToolMetadata(
                            protocol = ServerToolProtocol.GOOGLE_INTERACTIONS,
                            call = step,
                            callIndex = index,
                        ).toMetadata(),
                    )
                )

                isInteractionsServerToolResult(type) -> {
                    val callId = step.stringOrNull("call_id") ?: ""
                    val resultMetadata = ServerToolMetadata(
                        protocol = ServerToolProtocol.GOOGLE_INTERACTIONS,
                        result = step,
                        resultIndex = index,
                    ).toMetadata()
                    val existingIndex = parts.indexOfFirst {
                        it is UIMessagePart.ServerTool && it.toolCallId == callId
                    }
                    if (existingIndex < 0) {
                        parts.add(
                            UIMessagePart.ServerTool(
                                toolCallId = callId,
                                toolName = step.stringOrNull("name") ?: type.removeSuffix("_result"),
                                output = step["result"],
                                status = step.interactionsServerToolResultStatus(),
                                metadata = resultMetadata,
                            )
                        )
                    } else {
                        val existing = parts[existingIndex] as UIMessagePart.ServerTool
                        parts[existingIndex] = existing.copy(
                            output = step["result"],
                            status = step.interactionsServerToolResultStatus(),
                            metadata = JsonObject(existing.metadata.orEmpty() + resultMetadata),
                        )
                    }
                }
            }
        }

        return TextGenerationResult(
            id = interaction.stringOrNull("id") ?: "",
            model = interaction.stringOrNull("model") ?: fallbackModel ?: "",
            message = UIMessage(
                role = MessageRole.ASSISTANT,
                parts = parts,
                annotations = annotations.distinct(),
            ),
            finishReason = interaction.stringOrNull("status"),
            usage = parseInteractionsUsage(interaction["usage"]?.jsonObjectOrNull),
        )
    }
}

internal fun interactionsSignatureMetadata(signature: String?): JsonObject? =
    signature?.takeIf { it.isNotEmpty() }?.let { GoogleInteractionsMetadata(signature = it).toMetadata() }

// function_call / function_result 由客户端执行，其余 *_call / *_result 都是服务端工具
internal fun isInteractionsServerToolCall(type: String): Boolean =
    type.endsWith("_call") && type != "function_call"

internal fun isInteractionsServerToolResult(type: String): Boolean =
    type.endsWith("_result") && type != "function_result"

internal fun JsonObject.interactionsServerToolResultStatus(): ServerToolStatus =
    if (this["is_error"]?.jsonPrimitiveOrNull?.booleanOrNull == true) {
        ServerToolStatus.FAILED
    } else {
        ServerToolStatus.COMPLETED
    }

internal fun JsonElement?.toInteractionsAnnotations(): List<UIMessageAnnotation> =
    this?.jsonArrayOrNull.orEmpty().mapNotNull { element ->
        val annotation = element.jsonObjectOrNull ?: return@mapNotNull null
        val type = annotation.stringOrNull("type")
        val url = when (type) {
            "url_citation", "place_citation" -> annotation.stringOrNull("url")
            "file_citation" -> annotation.stringOrNull("document_uri")
            else -> null
        } ?: return@mapNotNull null
        // Only web links can be opened by the existing citation UI; retain other
        // document references in the server tool's raw result.
        val parsed = url.toHttpUrlOrNull() ?: return@mapNotNull null
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return@mapNotNull null
        val title = when (type) {
            "place_citation" -> annotation.stringOrNull("name")?.let { "Google Maps: $it" } ?: "Google Maps"
            "file_citation" -> annotation.stringOrNull("file_name") ?: annotation.stringOrNull("source")
            else -> annotation.stringOrNull("title")
        }
        UIMessageAnnotation.UrlCitation(title = title ?: url, url = url)
    }

internal fun parseInteractionsUsage(usage: JsonObject?): TokenUsage? {
    if (usage == null) return null
    fun count(key: String) = usage[key]?.jsonPrimitiveOrNull?.intOrNull ?: 0
    return TokenUsage(
        promptTokens = count("total_input_tokens"),
        // total_output_tokens 不包含思考 token
        completionTokens = count("total_output_tokens") + count("total_thought_tokens"),
        totalTokens = count("total_tokens"),
        cachedTokens = count("total_cached_tokens"),
    )
}
