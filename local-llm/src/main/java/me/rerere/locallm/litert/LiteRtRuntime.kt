package me.rerere.locallm.litert

import android.content.Context
import android.graphics.Bitmap
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ExecutorStats
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.ExperimentalFlags
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.ToolProvider
import com.google.ai.edge.litertlm.ToolCall
import com.google.ai.edge.litertlm.Role
import com.google.ai.edge.litertlm.ThinkingConfig
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.trySendBlocking
import me.rerere.ai.agent.AgentFinishReason
import me.rerere.ai.ui.UIMessagePart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import me.rerere.locallm.DEFAULT_IDLE_TEARDOWN_SECONDS
import java.util.concurrent.TimeUnit
import me.rerere.locallm.LocalRuntime
import me.rerere.locallm.LocalRuntimePreferences
import me.rerere.locallm.nativeSpeculativeConfig

/** Role labels used in [Turn] signatures. Kept as plain strings so [turnSignature] is a
 *  pure function the provider and the runtime can both call without sharing an enum. */
const val ROLE_USER = "user"
const val ROLE_ASSISTANT = "assistant"

/**
 * Stable, content-derived signature for one conversation turn. Used to decide whether the
 * warm [Conversation]'s KV cache can be reused (see [planTurns]). A content digest
 * prevents ordinary String.hashCode collisions from accepting stale KV state.
 */
private fun contentDigest(text: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
    val hex = "0123456789abcdef"
    return buildString(digest.size * 2) {
        digest.forEach {
            val value = it.toInt() and 0xff
            append(hex[value ushr 4])
            append(hex[value and 0xf])
        }
    }
}

fun turnSignature(role: String, text: String): String = "$role|${text.length}|${contentDigest(text)}"

/**
 * One rendered conversation turn handed from [LiteRtProvider] to [LiteRtRuntime].
 *
 * [rawText] is the turn's content WITHOUT any "User:/Assistant:" markers — when this turn is
 * the single new turn appended to a warm Conversation, [rawText] is sent as-is and the SDK's
 * chat template applies role wrapping. Cold USER turns restore earlier turns as native
 * SDK Message.user/model items in ConversationConfig.initialMessages.
 */
/** Preserve the host's structured assistant content for native SDK Cold replay.
 * Do not infer tool calls from arbitrary assistant text containing <tool_call> tags.
 */
sealed interface NativeReplayPart {
    data class Text(val text: String) : NativeReplayPart
    data class Tool(
        val name: String,
        val argumentsJson: String,
        val output: String?,
        val batchId: String? = null,
    ) : NativeReplayPart
}

data class Turn(
    val role: String,
    val rawText: String,
    val nativeParts: List<NativeReplayPart> = emptyList(),
    val images: List<UIMessagePart.Image> = emptyList(),
    val audio: List<UIMessagePart.Audio> = emptyList(),
) {
    val signature: String by lazy {
        buildString {
        append(turnSignature(role, rawText))
        images.forEach { append("|image:${contentDigest(it.url)}") }
        audio.forEach { append("|audio:${contentDigest(it.url)}") }
        if (nativeParts.any { it is NativeReplayPart.Tool }) {
            append("|structured:${contentDigest(nativeParts.joinToString(separator = "") { part ->
                when (part) {
                    is NativeReplayPart.Text -> "text:${part.text.length}:${part.text}"
                    is NativeReplayPart.Tool -> listOf(part.name, part.argumentsJson, part.output, part.batchId).joinToString(separator = "") {
                        if (it == null) "-1:" else "${it.length}:$it"
                    }.let { "tool:$it" }
                }
            })}")
        }
        }
    }
}

/**
 * One tool call the model asked for, lifted out of the SDK's `ToolCall` so callers do not
 * have to depend on litertlm types. [argumentsJson] is the arguments object serialised back
 * to a JSON string, matching the `input` field of `UIMessagePart.Tool`.
 */
data class RuntimeToolCall(val id: String, val name: String, val argumentsJson: String)

/** Each SDK manual-tool callback contains its own completed calls, not a cumulative list. */
internal fun runtimeToolChunk(requestId: String, firstIndex: Int, calls: List<ToolCall>): List<RuntimeToolCall> =
    calls.mapIndexed { index, call ->
        RuntimeToolCall("litert-$requestId-tool-${firstIndex + index}", call.name, LiteRtRuntime.argumentsToJson(call.arguments))
    }

/** Optional SDK metrics; no prompt, token contents or tool arguments are logged. */
private fun logExecutorStats(requestId: String, stats: ExecutorStats, parent: String = "") {
    val module = listOf(parent, stats.moduleName).filter { it.isNotEmpty() }.joinToString("/")
    android.util.Log.i("LiteRtRuntime", "perf: request=$requestId executorStats module=$module metrics=${stats.metrics} latenciesUs=${stats.latenciesInMicroseconds}")
    stats.substats.forEach { logExecutorStats(requestId, it, module) }
}

/** Executed by RikkaHub (including approval/denial), not by LiteRT-LM. */
data class RuntimeToolResult(
    val id: String,
    val name: String,
    val argumentsJson: String,
    val output: String,
)

/** SDK tool calls awaiting their corresponding host-approved results. */
internal data class PendingToolBatch(
    val anchorSignatures: List<String>,
    val calls: List<RuntimeToolCall>,
    val assistantPrefix: String? = null,
)

/**
 * The SDK has finished a native TOOL reply, but RikkaHub has not yet supplied the
 * final assistant message back to this Provider. RikkaHub stores tool calls, results
 * and subsequent model text inside ONE assistant UIMessage; the SDK stores them as
 * MODEL -> TOOL -> MODEL messages. Never guess a processed signature from the SDK
 * output alone: wait for the next request and check RikkaHub's *actual* history.
 */
internal data class CompletedNativeToolTurn(
    val precedingTurns: List<Turn>,
    val assistantBeforeFinalReply: Turn,
    val finalReply: String,
) {
    /** A literal rendering of a tool call cannot substitute for the original native parts. */
    fun matches(assistant: Turn): Boolean {
        val before = assistantBeforeFinalReply
        if (assistant.role != ROLE_ASSISTANT || finalReply.isBlank()) return false
        if (assistant.rawText != before.rawText + finalReply) return false
        val prefix = before.nativeParts
        if (prefix.none { it is NativeReplayPart.Tool } || assistant.nativeParts.size <= prefix.size) return false
        if (assistant.nativeParts.subList(0, prefix.size) != prefix) return false
        // A streamed final reply can be split across several visible text parts.
        val tail = assistant.nativeParts.drop(prefix.size)
        return tail.all { it is NativeReplayPart.Text } &&
            tail.joinToString("") { (it as NativeReplayPart.Text).text } == finalReply
    }
}

/**
 * Reconcile the completed SDK tool turn with RikkaHub's returned conversation.
 * A valid follow-up must be exactly [unchanged prefix, completed ASSISTANT, new USER].
 * Compare full raw text (not only hashes) to fail closed on edits, transformed output,
 * inserted notices, removed tool results or context trimming. Cold recovery remains
 * available when the model's visible reply differs from its raw SDK callback.
 */
internal fun reconciledToolTurnSignatures(
    completed: CompletedNativeToolTurn?,
    history: List<Turn>,
): List<String>? {
    if (completed == null) return null
    if (history.size != completed.precedingTurns.size + 2) return null
    if (history.last().role != ROLE_USER) return null
    if (history.dropLast(2) != completed.precedingTurns) return null
    if (!completed.matches(history[history.lastIndex - 1])) return null
    return history.dropLast(1).map { it.signature }
}

/**
 * Match executed host results to the *exact* SDK calls from the preceding generation.
 * Call ids matter: two invocations of the same function must not be confused. Fail
 * closed on edits, partial approvals, duplicate ids or argument changes.
 */
internal fun matchNativeToolResults(
    pending: PendingToolBatch?,
    history: List<Turn>,
    supplied: List<RuntimeToolResult>,
): List<RuntimeToolResult>? {
    if (pending == null || pending.calls.isEmpty() || history.lastOrNull()?.role != ROLE_ASSISTANT) return null
    if (history.dropLast(1).map { it.signature } != pending.anchorSignatures) return null
    if (pending.assistantPrefix != null && !history.last().rawText.startsWith(pending.assistantPrefix)) return null
    if (supplied.map { it.id }.distinct().size != supplied.size) return null
    val byId = supplied.associateBy { it.id }
    return pending.calls.map { call ->
        val result = byId[call.id] ?: return null
        if (call.name != result.name || !sameToolArguments(call.argumentsJson, result.argumentsJson)) return null
        if (result.output.isBlank()) return null
        result
    }
}

private fun sameToolArguments(a: String, b: String): Boolean = runCatching {
    Json.parseToJsonElement(a) == Json.parseToJsonElement(b)
}.getOrDefault(false)

/** Diagnostic only: never loosen [matchNativeToolResults] to force a tool execution. */
internal fun nativeToolMatchFailureReason(
    pending: PendingToolBatch?,
    history: List<Turn>,
    supplied: List<RuntimeToolResult>,
): String {
    if (pending == null) return "pending-batch-missing"
    if (pending.calls.isEmpty()) return "pending-batch-empty"
    if (history.lastOrNull()?.role != ROLE_ASSISTANT) return "history-not-assistant-ending"
    if (history.dropLast(1).map { it.signature } != pending.anchorSignatures) {
        return "history-prefix-changed-or-trimmed"
    }
    if (pending.assistantPrefix != null && !history.last().rawText.startsWith(pending.assistantPrefix)) return "assistant-prefix-changed"
    if (supplied.map { it.id }.distinct().size != supplied.size) return "duplicate-result-id"
    val byId = supplied.associateBy { it.id }
    for (call in pending.calls) {
        val result = byId[call.id] ?: return "result-id-missing"
        if (call.name != result.name) return "tool-name-changed"
        if (!sameToolArguments(call.argumentsJson, result.argumentsJson)) return "tool-arguments-changed"
        if (result.output.isBlank()) return "empty-result"
    }
    return "unknown-mismatch"
}

/** Translate only structured host Tool parts into native LiteRT roles.
 * Text-only assistant turns retain their original MODEL role.
 * Unexecuted/malformed tool parts return null instead of inventing a tool result.
 */
internal fun nativeReplayHistory(
    history: List<Turn>,
    userMessage: (Turn) -> Message = { Message.user(it.rawText) },
): List<Message>? {
    val result = mutableListOf<Message>()
    for (turn in history) {
        when (turn.role) {
            ROLE_USER -> result.add(userMessage(turn))
            ROLE_ASSISTANT -> {
                if (turn.nativeParts.none { it is NativeReplayPart.Tool }) {
                    result.add(Message.model(turn.rawText))
                    continue
                }
                val pendingText = StringBuilder()
                var i = 0
                while (i < turn.nativeParts.size) {
                    when (val part = turn.nativeParts[i]) {
                        is NativeReplayPart.Text -> {
                            pendingText.append(part.text)
                            i++
                        }
                        is NativeReplayPart.Tool -> {
                            val calls = mutableListOf<ToolCall>()
                            val responses = mutableListOf<Content>()
                            // Preserve original SDK generation batches, even when
                            // successive tool-only responses have no intervening text.
                            val batchId = part.batchId
                            while (i < turn.nativeParts.size) {
                                val tool = turn.nativeParts[i] as? NativeReplayPart.Tool ?: break
                                if (tool.batchId != batchId) break
                                val args = runCatching {
                                    Json.parseToJsonElement(tool.argumentsJson).let { it as? JsonObject }
                                }.getOrNull() ?: return null
                                if (tool.name.isBlank() || tool.output.isNullOrBlank()) return null
                                calls.add(ToolCall(tool.name, args.mapValues { (_, v) -> v.toToolValue() }))
                                responses.add(Content.ToolResponse(tool.name, tool.output))
                                i++
                            }
                            val textContents = if (pendingText.isEmpty()) {
                                Contents.of(emptyList<Content>())
                            } else Contents.of(pendingText.toString())
                            result.add(Message.model(contents = textContents, toolCalls = calls))
                            result.add(Message.tool(Contents.of(responses)))
                            pendingText.clear()
                        }
                    }
                }
                if (pendingText.isNotEmpty()) result.add(Message.model(pendingText.toString()))
            }
            else -> return null
        }
    }
    return result
}

/** Only complete, native-replayable, text histories can be prefilled without a new user message. */
internal fun nativePrewarmHistory(history: List<Turn>): List<Message>? {
    if (history.isEmpty()) return emptyList()
    if (history.last().role != ROLE_ASSISTANT || history.any { it.images.isNotEmpty() || it.audio.isNotEmpty() }) return null
    val messages = nativeReplayHistory(history) ?: return null
    // A trailing TOOL message is not a completed assistant turn.
    return messages.takeIf { it.lastOrNull()?.role == com.google.ai.edge.litertlm.Role.MODEL }
}

private fun JsonElement.toToolValue(): Any? = when (this) {
    JsonNull -> null
    is JsonObject -> mapValues { (_, value) -> value.toToolValue() }
    is JsonArray -> map { it.toToolValue() }
    is JsonPrimitive -> if (isString) content else booleanOrNull ?: longOrNull ?: doubleOrNull ?: content
}

/** Rebuild a TOOL-ending assistant turn with real MODEL(toolCalls) -> TOOL roles.
 * The final TOOL message must be sent through sendMessageStream, not prefilled twice.
 */
internal fun nativeColdToolContinuation(
    history: List<Turn>,
    userMessage: (Turn) -> Message = { Message.user(it.rawText) },
): Pair<List<Message>, Message>? {
    if (history.lastOrNull()?.role != ROLE_ASSISTANT) return null
    val messages = nativeReplayHistory(history, userMessage) ?: return null
    if (messages.size < 2 || messages.last().role != Role.TOOL ||
        messages[messages.lastIndex - 1].toolCalls.isEmpty()
    ) return null
    return messages.dropLast(1) to messages.last()
}

/** Only prepare a text-only Cold TOOL prefix at Conversation creation. Historical
 * attachments retain the existing replay path; their URI contents may have changed. */
internal fun prepareNativeColdToolReplay(
    history: List<Turn>,
    userMessage: (Turn) -> Message = { Message.user(it.rawText) },
): Pair<List<Message>, Message>? {
    if (history.any { it.images.isNotEmpty() || it.audio.isNotEmpty() }) return null
    return nativeColdToolContinuation(history, userMessage)
}

/** The initialMessages end at MODEL(toolCalls), not at the trailing TOOL response.
 * Match the entire host history (including tool arguments, results and batch order). */
internal fun matchesPreparedColdToolReplay(
    preparedHistorySignatures: List<String>?,
    historySignatures: List<String>,
    pristineConversation: Boolean,
    prefixPrewarmed: Boolean,
): Boolean = pristineConversation && !prefixPrewarmed &&
    preparedHistorySignatures != null && preparedHistorySignatures == historySignatures

/** Use the public 0.19.1 TOOL-role API; no hand-written <tool_result> wrappers. */
internal fun nativeToolResponseMessage(results: List<RuntimeToolResult>): Message = Message.tool(
    Contents.of(results.map { Content.ToolResponse(it.name, it.output) })
)

/**
 * What [LiteRtRuntime.streamTurns] emits.
 *
 * The runtime disables the SDK's automatic tool calling, so a turn can end either with
 * generated text, with tool calls the host must execute, or with both. Tool calls are
 * surfaced rather than run here so the host can apply approval and the HARDLINE floor.
 */
sealed interface StreamEvent {
    /** The SDK's incremental text chunk. The runtime keeps its own complete reply for KV matching. */
    data class Delta(val text: String) : StreamEvent

    data class ThinkingDelta(val text: String) : StreamEvent

    /** Tool calls the model emitted this turn, in the order the model produced them. */
    data class ToolCalls(val calls: List<RuntimeToolCall>) : StreamEvent

    /** SDK-reported KV occupancy after a successful generation, never a delta. */
    data class ContextTokens(val count: Int) : StreamEvent

    /** Content-less native end-of-turn metadata, introduced in LiteRT-LM 0.21.0. */
    data class TurnFinished(val reason: String) : StreamEvent
}

/**
 * Outcome of [planTurns]: whether the live [Conversation]'s KV cache can be reused.
 */
sealed interface TurnPlan {
    /** Reuse the warm Conversation; send only `history[sendFromIndex]` (guaranteed exactly
     *  one new turn). The KV cache already holds every turn before [sendFromIndex]. */
    data class Warm(val sendFromIndex: Int) : TurnPlan

    /** Recreate the Conversation and replay roles with initialMessages (or tool fallback). */
    data object Cold : TurnPlan
}

/**
 * Thrown when a `.litertlm` model file is structurally broken in a way that retrying
 * with a different accelerator might not fix (e.g. broken archive or schema mismatch).
 * The caller must NOT delete the model file automatically: JNI diagnostics can be misleading.
 */
class LiteRtModelCorruptException(
    val modelPath: String,
    cause: Throwable,
) : RuntimeException(
    "LiteRT model file appears corrupt or incompatible: ${cause.message}",
    cause,
)

/**
 * Thrown when engine init fails specifically inside the vision executor — the model file
 * itself is fine, but this device's GPU vision pipeline cannot be initialised. The
 * canonical signature is an error message containing `vision_litert_compiled_model_executor`
 * (the SDK's per-modality executor that fails when `CreateSharedMemoryManager` is
 * unimplemented in the OpenGL fallback path — upstream LiteRT-LM #2292, hitting Adreno
 * 7xx + OEM ROMs that block `libvndksupport.so` discovery).
 *
 * The runtime self-recovers by retrying with `supportImage=false` (text-only) once. The
 * provider catches this and persists the per-model decision so subsequent loads skip
 * the doomed GPU vision attempt entirely. Multimodal models still load — they just
 * cannot accept images on this device.
 */
class LiteRtVisionUnavailableException(
    val modelPath: String,
    cause: Throwable,
) : RuntimeException(
    "LiteRT vision encoder failed to initialise on this device's GPU: ${cause.message}",
    cause,
)

/**
 * Wraps Google's LiteRT-LM runtime (`com.google.ai.edge.litertlm:litertlm-android`, version
 * pinned in the version catalog) for on-device inference of `.litertlm` model files.
 *
 * # Why this rewrite (vs. the simpler v22A original)
 *
 * The original implementation made three SDK-misuse mistakes Gallery's
 * `LlmChatModelHelper` does NOT make. Each was silently broken on production devices:
 *
 *   1. **Skipped `engine.initialize()`.** `Engine(config)` returns a partially-constructed
 *      handle; only `initialize()` actually loads tokenizer, KV cache, and weights into the
 *      backend.
 *   2. **Did not pass `EngineConfig.maxNumTokens`.** The SDK falls back to an internal default
 *      (~16) when `maxNumTokens` is null, so users saw "I" then nothing.
 *   3. **Inlined the system prompt as `User: …\nAssistant: …` plain text.** The LiteRT-LM
 *      runtime ships per-model chat templates; without `systemInstruction` going through the
 *      template engine, Qwen2.5 (and any chat-tuned model) emits gibberish.
 *
 * # KV-cache reuse across turns (the perf rewrite)
 *
 * The original recreated the [Conversation] on every [ensureLoaded] call, so every turn
 * re-prefilled the ENTIRE conversation history from a cold KV cache — turn N paid for
 * turns 1..N every time. Gallery instead keeps ONE Conversation alive and sends only the
 * new user message each turn, so the KV cache stays warm and each turn prefills only its
 * own new tokens.
 *
 * This runtime now does the same. The Conversation is kept across turns when the
 * (model, accelerator, sampler, system instruction) tuple is unchanged. [streamTurns]
 * compares the caller's full turn list against [LoadedModel.processed] (the signatures the
 * live Conversation has already consumed): a clean single-turn append reuses the warm KV
 * cache. A completed native TOOL turn can also continue Warm, but only after its final
 * assistant rendering matches RikkaHub's returned history exactly. Edits, trimming,
 * cancellation and config changes still force Cold recovery via SDK initialMessages.
 * Non-user-ending tool continuations keep the compatibility text fallback.
 *
 * # Concurrency
 *
 * A single [mutex] serialises all access. The mutex is held for the full duration of each
 * inference, so [LoadedModel.processed] is only ever touched by one coroutine at a time.
 */
class LiteRtRuntime(
    private val context: Context,
    private val prefs: LocalRuntimePreferences,
) {

    /** The last successfully initialized normal-chat Engine, not the selected preference.
     * Null means no chat Engine is resident (including while Benchmark is running).
     * A GPU backend here denotes the configured LiteRT main backend, not every operator. */
    data class BackendStatus(
        val modelName: String,
        val backend: String,
        val preloadedOnly: Boolean,
        val note: String? = null,
    )

    private val _backendStatus = MutableStateFlow<BackendStatus?>(null)
    val backendStatus: StateFlow<BackendStatus?> = _backendStatus.asStateFlow()

    private fun actualBackendName(accel: String): String = when (accel) {
        "GPU" -> "GPU"
        "QNN", "NPU", "TPU" -> "NPU"
        else -> "CPU" // The existing NNAPI/unknown mapping uses Backend.CPU().
    }

    /** Call while holding [mutex] whenever the active Engine changes. */
    private fun publishBackendStatus() {
        val running = loaded
        _backendStatus.value = if (running != null) {
            BackendStatus(
                modelName = File(running.engineKey.modelPath).name,
                backend = actualBackendName(running.engineKey.accelerator),
                preloadedOnly = false,
                note = running.backendNote,
            )
        } else {
            preloaded?.let { staged ->
                BackendStatus(
                    modelName = File(staged.engineKey.modelPath).name,
                    backend = actualBackendName(staged.engineKey.accelerator),
                    preloadedOnly = true,
                    note = staged.backendNote,
                )
            }
        }
    }

    private val mutex = Mutex()
    private val generationMutex = Mutex()

    /** Reserve the full provider request, including the Engine-to-stream handoff. */
    suspend fun <T> withGenerationReservation(block: suspend () -> T): T = generationMutex.withLock { block() }

    /** Speculative prefix work must not queue behind a real inference request. */
    suspend fun withGenerationReservation(prefixOnly: Boolean, block: suspend () -> Unit) {
        if (!prefixOnly) {
            withGenerationReservation(block)
            return
        }
        if (!generationMutex.tryLock()) {
            android.util.Log.i("LiteRtRuntime", "perf: prefixPrewarm=skipped reason=generation-busy")
            return
        }
        try { block() } finally { generationMutex.unlock() }
    }
    @Volatile private var loaded: LoadedModel? = null

    /** A native task whose cancellation was not acknowledged. Never reuse or close
     * its objects until its terminal callback has arrived, including on preload/idle. */
    private fun retireQuarantinedLocked(): Boolean {
        val instance = loaded ?: return true
        val completion = instance.unacknowledgedStop ?: return true
        if (!completion.isCompleted) return false
        closeIdleResource("quarantined conversation") { instance.conversation.close() }
        closeIdleResource("quarantined engine") { instance.engine.close() }
        loaded = null
        publishBackendStatus()
        return true
    }

    private fun requireSafeEngineLocked() {
        check(retireQuarantinedLocked()) {
            "LiteRT is still stopping the previous native generation. Retry after it finishes; restart the app if it remains stuck."
        }
    }

    /** Engine-only prefetch; no Conversation/KV state until a real request arrives. */
    @Volatile private var preloaded: PreloadedEngine? = null

    // Box-style backend selection is per model and explicit: no inferred CPU fallback,
    // process-level backend cache, or persistent native-crash blacklisting.

    // ---- Idle teardown ----
    //
    // The Engine + Conversation pin ~2-4 GB of native heap for the loaded model.
    // Keeping them warm is great for response latency on consecutive turns but expensive
    // for an app the user has wandered away from. After [idleTeardownDelayMs] of no
    // [streamTurns] activity, close the engine. Next request re-loads cold (10-60 s on
    // CPU). Configurable per-runtime via [setIdleTeardownDelayMs]; pass 0 to disable.

    @Volatile
    private var idleTeardownDelayMs: Long = TimeUnit.SECONDS.toMillis(DEFAULT_IDLE_TEARDOWN_SECONDS.toLong())

    @Volatile
    private var idleTeardownJob: kotlinx.coroutines.Job? = null

    // ProcessLifecycleOwner updates this before the cached-app freezer can suspend us.
    @Volatile
    private var backgroundSinceMs: Long? = null

    /** Scoped to a running host AgentLoop, not to a pending user approval.
     * All accesses are under mutex; counts allow overlapping scopes for the same session. */
    private val activeAgentRuns = mutableMapOf<String, Int>()

    private val idleScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + Dispatchers.IO
    )

    init {
        // Restore the user's retention setting even if the app was restarted before any
        // settings page was opened. Changes made via Apply are observed automatically.
        idleScope.launch {
            prefs.liteRtRuntimeSettingsFlow(LocalRuntime.LiteRT)
                .map { it.idleTeardownSeconds }
                .distinctUntilChanged()
                .collect { seconds ->
                    mutex.withLock {
                        setIdleTeardownDelayMs(TimeUnit.SECONDS.toMillis(seconds.toLong()))
                    }
                }
        }
    }

    /** Set the idle window. 0 disables the watchdog (engine stays warm until manually
     *  closed). Negative values are clamped to 0. Honored on the next idle event. */
    fun setIdleTeardownDelayMs(ms: Long) {
        idleTeardownDelayMs = ms.coerceAtLeast(0L)
        // If a teardown was scheduled with the old delay, re-arm with the new one.
        armIdleTeardown()
    }

    /** Shorten the idle deadline while the app is hidden, without keeping the process alive. */
    @Synchronized
    fun setAppVisible(visible: Boolean) {
        if (visible == (backgroundSinceMs == null)) return
        backgroundSinceMs = if (visible) null else android.os.SystemClock.elapsedRealtime()
        armIdleTeardown()
    }

    /** Keep only the active session's pending TOOL continuation until the ordinary
     * idle deadline. AgentLoop returns on approval/finish/pause; cancellation releases
     * the scope too. No runtime mutex is held while host tools execute. */
    suspend fun withActiveAgentRun(sessionId: String, block: suspend () -> AgentFinishReason?) {
        mutex.withLock {
            activeAgentRuns[sessionId] = (activeAgentRuns[sessionId] ?: 0) + 1
            armIdleTeardown()
        }
        var reason: AgentFinishReason? = null
        try {
            reason = block()
        } finally {
            withContext(NonCancellable) {
                mutex.withLock {
                    val remaining = (activeAgentRuns[sessionId] ?: 1) - 1
                    if (remaining > 0) activeAgentRuns[sessionId] = remaining
                    else activeAgentRuns.remove(sessionId)
                    // A denied or locally completed batch has no further SDK send to consume it.
                    val current = loaded
                    if (current != null && current.unacknowledgedStop == null && current.pendingToolBatch != null &&
                        shouldDiscardToolBatch(current.sessionId, sessionId, remaining, reason)
                    ) {
                        current.pendingToolBatch = null
                        current.processed.clear()
                    }
                    // An expired background grace can now release the engine immediately.
                    armIdleTeardown()
                }
            }
        }
    }

    /** Keep checking until every idle engine is retired. A busy reservation or a
     *  pending native stop must not consume the only scheduled idle check. */
    @Synchronized
    private fun armIdleTeardown() {
        idleTeardownJob?.cancel()
        val delay = idleTeardownDelayMs
        if (delay <= 0L || (loaded == null && preloaded == null)) return
        idleTeardownJob = idleScope.launch {
            var waitMs = 0L
            while (true) {
                kotlinx.coroutines.delay(waitMs)
                waitMs = mutex.withLock {
                    if (!retireQuarantinedLocked()) return@withLock minOf(delay, 1000L)
                    val now = android.os.SystemClock.elapsedRealtime()
                    val backgroundSince = backgroundSinceMs
                    var next = Long.MAX_VALUE
                    loaded?.let { current ->
                        val activeToolContinuation = shouldRetainToolContinuation(
                            current.sessionId, current.pendingToolBatch != null, activeAgentRuns.keys,
                        )
                        val wait = idleReleaseWaitMs(
                            current.lastUseAtMs, now, delay, current.pendingStreamOwner != null,
                            backgroundSince, activeToolContinuation,
                        )
                        if (activeToolContinuation && backgroundSince != null && wait > 0L &&
                            current.pendingStreamOwner == null
                        ) {
                            android.util.Log.i("LiteRtRuntime", "perf: idleReleaseDeferred=tool-continuation remainingMs=$wait")
                        }
                        if (wait == 0L) {
                            val conversationClosed = closeIdleResource("conversation") { current.conversation.close() }
                            val engineClosed = closeIdleResource("engine") { current.engine.close() }
                            loaded = null
                            val result = if (conversationClosed && engineClosed) "idleRelease" else "idleReleaseFailed"
                            val reason = idleReleaseReason(current.lastUseAtMs, now, delay)
                            android.util.Log.i("LiteRtRuntime", "perf: $result=loaded idleMs=${now - current.lastUseAtMs} reason=$reason")
                        } else next = minOf(next, wait)
                    }
                    preloaded?.let { staged ->
                        val wait = idleReleaseWaitMs(staged.lastUseAtMs, now, delay, false, backgroundSince)
                        if (wait == 0L) {
                            val closed = closeIdleResource("preloaded engine") { staged.engine.close() }
                            preloaded = null
                            val result = if (closed) "idleRelease" else "idleReleaseFailed"
                            val reason = idleReleaseReason(staged.lastUseAtMs, now, delay)
                            android.util.Log.i("LiteRtRuntime", "perf: $result=preloaded idleMs=${now - staged.lastUseAtMs} reason=$reason")
                        } else next = minOf(next, wait)
                    }
                    publishBackendStatus()
                    next
                }
                if (waitMs == Long.MAX_VALUE) break
            }
        }
    }

    private inline fun closeIdleResource(name: String, close: () -> Unit): Boolean =
        runCatching(close).onFailure {
            android.util.Log.e("LiteRtRuntime", "Idle release failed for $name", it)
        }.isSuccess

    /**
     * Snapshot of every config bit that requires Engine teardown. The Engine is the
     * expensive resource (cold-load 10-60s); changing any of these forces a full reload.
     */
    private data class EngineKey(
        val modelPath: String,
        val accelerator: String,
        val maxNumTokens: Int,
        val supportImage: Boolean,
        val supportAudio: Boolean,
        val speculativeDecoding: Boolean,
        val adaptiveSpeculativeDecoding: Boolean,
        val gpuUseIrModel: Boolean,
        /** Per-model vision-backend choice. Mirrors Gallery's `ConfigKeys.VISION_ACCELERATOR`
         *  field. "gpu" / "cpu" / "npu". Default "gpu" matches Gallery's default; null
         *  is reserved for non-multimodal models where supportImage is also false. */
        val visionAccelerator: String,
        val fileSize: Long = File(modelPath).length(),
        val fileModified: Long = File(modelPath).lastModified(),
    )

    /**
     * Snapshot of every config bit that requires only Conversation recreation (cheap) — NOT
     * an Engine reload. When this is unchanged the warm Conversation (and its KV cache) is
     * kept across [ensureLoaded] calls.
     */
    private data class ConversationKey(
        val systemInstructionText: String?,
        val constrainedDecoding: Boolean,
        val topK: Int,
        val topP: Double,
        val temperature: Double,
        /** Exact, ordered declaration JSON strings; changes require a fresh Conversation. */
        val toolDeclarations: List<String>,
        /** Switching thinking mode invalidates the Conversation KV cache, not the Engine. */
        val thinkingConfig: ThinkingConfig?,
    )

    /** Everything needed to (re)build a [Conversation] for the cold path without re-deriving
     *  it from scattered call parameters. */
    private data class ConversationSpec(
        val systemInstruction: Contents?,
        val tools: List<ToolProvider>,
        val thinkingConfig: ThinkingConfig?,
        val constrainedDecoding: Boolean,
        val topK: Int,
        val topP: Double,
        val temperature: Double,
    )

    private class LoadedModel(
        val engineKey: EngineKey,
        var conversationKey: ConversationKey,
        var conversationSpec: ConversationSpec,
        var sessionId: String? = null,
        val engine: Engine,
        var conversation: Conversation,
        /** Captured from `Capabilities.hasSpeculativeDecodingSupport()` at engine build
         *  time. Persisted so we can surface it on warm-reuse paths too. */
        val fileSupportsSpeculativeDecoding: Boolean,
        /** True iff [engineKey.speculativeDecoding] was true at engine.initialize() time.
         *  Surfaced by [LoadOutcome.speculativeDecodingEngaged]. */
        val speculativeDecodingEngaged: Boolean,
        val backendNote: String? = null,
        /** Signatures of the turns the live Conversation's KV cache currently holds, in
         *  order — the caller-supplied history turns plus one synthetic assistant turn for
         *  the response generated last. Cleared whenever the Conversation is recreated. */
        val processed: MutableList<String> = mutableListOf(),
        /** True only for a newly created Conversation that has never received tokens.
         *  An error/cancel makes this false even if [processed] is empty. */
        var pristineConversation: Boolean = true,
        /** A real native prefill of just the system instruction and tools, before any user input. */
        var prefixPrewarmed: Boolean = false,
        /** Prefix already installed in a pristine Conversation via initialMessages. */
        var initialHistorySignatures: List<String> = emptyList(),
        /** Entire host history for a pristine MODEL(toolCalls)-ending initialMessages
         * prefix. Separate from USER-ending prefixes: the last assistant is only
         * partially installed in the SDK, and its final TOOL result must be sent once. */
        var initialColdToolHistorySignatures: List<String>? = null,
        /** Non-null only after the SDK surfaced tool calls and the host has yet to return results. */
        var pendingToolBatch: PendingToolBatch? = null,
        /** Await exact host-history reconciliation before allowing a post-tool Warm append. */
        var completedToolTurn: CompletedNativeToolTurn? = null,
        /** Set after ensureLoaded until streamTurns begins: protects that gap from a
         *  model-selection preload closing the Engine before its actual request starts. */
        var pendingStreamOwner: String? = null,
        var unacknowledgedStop: CompletableDeferred<Throwable?>? = null,
        /** Monotonic timestamp of the last [streamTurns] invocation. The idle-teardown
         *  watchdog ([armIdleTeardown]) uses this to decide whether to close the engine. */
        @Volatile var lastUseAtMs: Long = android.os.SystemClock.elapsedRealtime(),
    )

    private class PreloadedEngine(
        val engineKey: EngineKey,
        val engine: Engine,
        val fileSupportsSpeculativeDecoding: Boolean,
        val speculativeDecodingEngaged: Boolean,
        val backendNote: String? = null,
        @Volatile var lastUseAtMs: Long = android.os.SystemClock.elapsedRealtime(),
    )

    /** Result of best-effort Engine preload; Deferred means an existing request owns
     *  the currently loaded Engine and the preloader should retry after it finishes. */
    enum class PreloadResult { READY, DEFERRED, FAILED }

    /**
     * Pre-initialize only the model Engine. A real request creates the Conversation with
     * its exact system instruction, sampler settings and native tool declarations.
     * Shares [mutex] with ensureLoaded/streamTurns to avoid duplicate initialization.
     * Preload errors are best-effort; normal generation will report them to the caller.
     */
    @OptIn(ExperimentalApi::class)
    suspend fun preloadEngine(
        modelPath: String,
        preferredAccel: String = "GPU",
        maxNumTokens: Int = 4096,
        supportImage: Boolean = false,
        supportAudio: Boolean = false,
        visionAccelerator: String = "gpu",
        speculativeDecoding: Boolean = false,
        gpuUseIrModel: Boolean = false,
        adaptiveSpeculativeDecoding: Boolean = false,
        isCurrent: () -> Boolean = { true },
    ): PreloadResult = mutex.withLock {
        if (!isCurrent()) return@withLock PreloadResult.FAILED
        if (!retireQuarantinedLocked()) return@withLock PreloadResult.DEFERRED
        require(preferredAccel in setOf("CPU", "GPU", "NPU")) {
            "Unsupported LiteRT backend: $preferredAccel"
        }
        val accel = preferredAccel
        val fileSupportsSpec = LiteRtModelMetadata.supportsSpeculativeDecoding(File(modelPath))
        val key = EngineKey(
            modelPath = modelPath,
            accelerator = accel,
            maxNumTokens = maxNumTokens,
            supportImage = supportImage,
            supportAudio = supportAudio,
            speculativeDecoding = speculativeDecoding && fileSupportsSpec,
            adaptiveSpeculativeDecoding = speculativeDecoding && fileSupportsSpec && adaptiveSpeculativeDecoding,
            gpuUseIrModel = effectiveGpuIrModel(gpuUseIrModel, accel),
            visionAccelerator = visionAccelerator,
        )
        if (!isCurrent()) return@withLock PreloadResult.FAILED
        val existing = loaded
        if (existing?.engineKey == key) return@withLock PreloadResult.READY
        if (existing != null) {
            // Host tools run outside the mutex. Only speculative preloads should wait
            // for a live continuation. Real requests still go through ensureLoaded.
            val activeToolContinuation = shouldRetainToolContinuation(
                existing.sessionId, existing.pendingToolBatch != null, activeAgentRuns.keys,
            )
            if (shouldDeferModelSwitch(existing.pendingStreamOwner != null, activeToolContinuation)) {
                return@withLock PreloadResult.DEFERRED
            }
            // Close A before loading B to keep only one chat engine resident.
            try { existing.conversation.close() } catch (_: Throwable) {}
            try { existing.engine.close() } catch (_: Throwable) {}
            loaded = null
        }
        preloaded?.let { staged ->
            if (staged.engineKey == key) {
                staged.lastUseAtMs = android.os.SystemClock.elapsedRealtime()
                armIdleTeardown()
                return@withLock PreloadResult.READY
            }
        }
        // Replace only an unused staged Engine; never interrupt a live Conversation.
        try { preloaded?.engine?.close() } catch (_: Throwable) {}
        preloaded = null
        publishBackendStatus()


        if (!isCurrent()) return@withLock PreloadResult.FAILED
        try {
            val engine = createEngineWithBackend(key, accel)
            preloaded = PreloadedEngine(
                engineKey = key,
                engine = engine,
                fileSupportsSpeculativeDecoding = fileSupportsSpec,
                speculativeDecodingEngaged = key.speculativeDecoding,
            )
            publishBackendStatus()
            android.util.Log.i(
                "LiteRtRuntime",
                "preloadEngine: ready ${File(modelPath).name}, $accel, " +
                    "$maxNumTokens tokens (conversation deferred)",
            )
            armIdleTeardown()
            return@withLock PreloadResult.READY
        } catch (t: Throwable) {
            android.util.Log.w("LiteRtRuntime", "preloadEngine: $accel failed", t)
        }
        // Do not prevent the normal generation path from retrying and reporting errors.
        PreloadResult.FAILED
    }

    /** Called by the provider in finally. If argument preparation or media conversion
     *  failed before streamTurns started, do not leave the old Engine permanently reserved. */
    suspend fun releasePendingStream(modelPath: String, requestId: String) = mutex.withLock {
        loaded?.takeIf {
            it.engineKey.modelPath == modelPath && it.pendingStreamOwner == requestId
        }?.let {
            it.pendingStreamOwner = null
            it.lastUseAtMs = android.os.SystemClock.elapsedRealtime()
            armIdleTeardown()
        }
    }

    /** Release only an unused staged Engine, without touching an active Conversation. */
    suspend fun discardPreloadedEngine(modelPath: String? = null) = mutex.withLock {
        val staged = preloaded ?: return@withLock
        if (modelPath == null || staged.engineKey.modelPath == modelPath) {
            try { staged.engine.close() } catch (_: Throwable) {}
            preloaded = null
            publishBackendStatus()
        }
    }

    /** Classify native initialization errors without changing the selected backend. */
    private fun classifyEngineError(modelPath: String, t: Throwable): Throwable {
        // Walk the cause chain — the SDK's native exception is typically the innermost
        // cause; surrounding wrappers add their own (less specific) messages.
        val msg = generateSequence<Throwable>(t) { it.cause }
            .map { it.message.orEmpty() }
            .joinToString("\n")
        if (isVisionExecutorError(msg)) {
            return LiteRtVisionUnavailableException(modelPath, t)
        }
        if (msg.contains("Constrained decoding is not supported", ignoreCase = true)) {
            return IllegalStateException("This model does not support constrained decoding. Disable constrained decoding in LiteRT runtime settings.", t)
        }
        val isCorrupt =
            msg.contains("Invalid magic number", ignoreCase = true) ||
            msg.contains("Failed to decompress", ignoreCase = true) ||
            msg.contains("No KV cache inputs found", ignoreCase = true) ||
            msg.contains("FAILED_PRECONDITION", ignoreCase = true) ||
            (msg.contains("INVALID_ARGUMENT", ignoreCase = true) &&
                (msg.contains("tokenizer", ignoreCase = true) ||
                 msg.contains("Section not found", ignoreCase = true) ||
                 msg.contains("Uncompressed size", ignoreCase = true)))
        return if (isCorrupt) LiteRtModelCorruptException(modelPath, t) else t
    }

    /**
     * Map our internal accelerator label → the SDK's [Backend] sealed-class instance.
     *
     * NPU/TPU both map to `Backend.NPU` with the app's native library dir, matching
     * Gallery's `LlmChatModelHelper.kt`: both labels share the QNN delegate loader path.
     */
    private fun acceleratorToBackend(accel: String): Backend = when (accel) {
        "QNN", "NPU", "TPU" -> Backend.NPU(nativeLibraryDir = context.applicationInfo.nativeLibraryDir)
        "GPU" -> Backend.GPU()
        else -> Backend.CPU()
    }

    /**
     * Configure the engine + conversation for the next [streamTurns] call.
     *
     * Engine reuse: when every [EngineKey] field matches, the (expensive) Engine is kept.
     * Conversation reuse: when the [ConversationKey] ALSO matches, the warm Conversation —
     * and its KV cache — is kept untouched, so the next [streamTurns] can warm-continue.
     * When only the ConversationKey changed (system instruction / sampler), the Engine is
     * kept but the Conversation is recreated and [LoadedModel.processed] is cleared.
     *
     * If the selected backend fails, report the error without changing the backend.
     *
     * Returns the resolved accelerator label that was actually used.
     */
    @OptIn(ExperimentalApi::class) // ExperimentalFlags.* + Capabilities.hasSpeculativeDecodingSupport
    suspend fun ensureLoaded(
        modelPath: String,
        requestId: String,
        preferredAccel: String = "GPU",
        maxNumTokens: Int = 4096,
        supportImage: Boolean = false,
        supportAudio: Boolean = false,
        speculativeDecoding: Boolean = false,
        gpuUseIrModel: Boolean = false,
        /** "gpu" | "cpu" | "npu". Defaults to "gpu" matching Gallery's
         *  DEFAULT_VISION_ACCELERATOR. Ignored when supportImage = false. */
        visionAccelerator: String = "gpu",
        systemInstructionText: String? = null,
        tools: List<ToolProvider> = emptyList(),
        toolDeclarations: List<String> = emptyList(),
        thinkingConfig: ThinkingConfig? = null,
        constrainedDecoding: Boolean = false,
        topK: Int = 64,
        topP: Double = 0.95,
        temperature: Double = 1.0,
        /** Current user-ending history; initialMessages are used only for a new Conversation. */
        initialTurnHistory: List<Turn> = emptyList(),
        warmToolResults: List<RuntimeToolResult> = emptyList(),
        /** Optional provider cold preparation, invoked only if live KV cannot be used. */
        prepareColdHistory: (() -> List<Turn>)? = null,
        preferContextCompression: Boolean = false,
        responseReservePercent: Int = 25,
        prefixOnly: Boolean = false,
        sessionId: String? = null,
        adaptiveSpeculativeDecoding: Boolean = false,
        isPrewarmCurrent: () -> Boolean = { true },
    ): LoadOutcome = mutex.withLock {
        if (prefixOnly && !isPrewarmCurrent()) throw CancellationException("Superseded LiteRT prewarm")
        requireSafeEngineLocked()
        if (prefixOnly) require(prepareColdHistory == null && sessionId != null)
        require(preferredAccel in setOf("CPU", "GPU", "NPU")) {
            "Unsupported LiteRT backend: $preferredAccel"
        }
        val accel = preferredAccel
        // Provider and preloader already inspect model metadata. Reuse their file-keyed
        // capability snapshot instead of opening ModelInfo again for every warm request.
        val supportsSpeculativeDecoding = LiteRtModelMetadata.supportsSpeculativeDecoding(File(modelPath))
        val effectiveSpeculativeDecoding = speculativeDecoding && supportsSpeculativeDecoding

        val desiredEngineKey = EngineKey(
            modelPath = modelPath,
            accelerator = accel,
            maxNumTokens = maxNumTokens,
            supportImage = supportImage,
            supportAudio = supportAudio,
            speculativeDecoding = effectiveSpeculativeDecoding,
            adaptiveSpeculativeDecoding = effectiveSpeculativeDecoding && adaptiveSpeculativeDecoding,
            gpuUseIrModel = effectiveGpuIrModel(gpuUseIrModel, accel),
            visionAccelerator = visionAccelerator,
        )
        val systemInstruction: Contents? =
            if (!systemInstructionText.isNullOrBlank()) Contents.of(systemInstructionText) else null
        val desiredConversationKey = ConversationKey(
            systemInstructionText = systemInstructionText?.takeIf { it.isNotBlank() },
            constrainedDecoding = constrainedDecoding,
            topK = topK,
            topP = topP,
            temperature = temperature,
            toolDeclarations = toolDeclarations.toList(),
            thinkingConfig = thinkingConfig,
        )
        val desiredConversationSpec = ConversationSpec(
            systemInstruction = systemInstruction,
            tools = tools,
            thinkingConfig = thinkingConfig,
            constrainedDecoding = constrainedDecoding,
            topK = topK,
            topP = topP,
            temperature = temperature,
        )

        val current = loaded
        val sameConversation = current != null && current.engineKey == desiredEngineKey &&
            current.conversationKey == desiredConversationKey && current.sessionId == sessionId
        // A prewarm targets the visible conversation, not merely the selected model.
        // Never disturb a reserved request or pending native tool continuation.
        if (prefixOnly && current != null) {
            val signatures = initialTurnHistory.map { it.signature }
            val reason = when {
                current.pendingStreamOwner != null || current.pendingToolBatch != null -> "active-request"
                sameConversation && current.completedToolTurn != null -> "completed-tool-turn"
                sameConversation && current.pristineConversation && current.prefixPrewarmed &&
                    current.initialHistorySignatures == signatures -> "prefix-already-ready"
                sameConversation && !current.pristineConversation && current.processed.isNotEmpty() &&
                    current.processed == signatures -> "live-history-matches"
                else -> null
            }
            if (reason != null) {
                android.util.Log.i("LiteRtRuntime", "perf: prefixPrewarm=skipped reason=$reason")
                return@withLock LoadOutcome(
                    accelerator = current.engineKey.accelerator,
                    visionEnabled = current.engineKey.supportImage,
                    visionFellBackToTextOnly = false,
                    fileSupportsSpeculativeDecoding = current.fileSupportsSpeculativeDecoding,
                    speculativeDecodingEngaged = current.speculativeDecodingEngaged,
                )
            }
        }
        // Read actual KV only for a verified append or exact pending TOOL continuation.
        // Configuration changes, edited history, media and missing KV counts go cold.
        val warmRemaining = if (prepareColdHistory != null && sameConversation && current != null) {
            val addedTokens = reusablePrewarmedInputTokens(
                current.pristineConversation && current.prefixPrewarmed,
                current.initialHistorySignatures, initialTurnHistory, warmToolResults,
            ) ?: reusableInputTokens(
                current.processed, current.completedToolTurn, current.pendingToolBatch,
                initialTurnHistory, warmToolResults,
            )
            if (addedTokens != null) {
                val occupied = runCatching { current.conversation.getTokenCount() }.getOrNull()
                remainingWarmTokens(maxNumTokens, occupied, addedTokens)?.also { remaining ->
                    android.util.Log.i(
                        "LiteRtRuntime",
                        "prefill budget: mode=warm-check kv=${occupied}t new=${addedTokens}t " +
                            "remaining=${remaining}t reserve=${LiteRtProvider.responseReserveTokens(maxNumTokens, responseReservePercent)}t",
                    )
                }
            } else null
        } else null
        val reserve = LiteRtProvider.responseReserveTokens(maxNumTokens, responseReservePercent)
        if (warmRemaining != null && warmRemaining < reserve && preferContextCompression &&
            initialTurnHistory.count { it.role == ROLE_USER } > 1) {
            android.util.Log.i("LiteRtRuntime", "Warm KV budget requests preflight compression")
            throw LocalContextCompressionRequiredException()
        }
        val acceptedWarm = warmRemaining?.takeIf { it >= reserve }
        // Cold preparation may request compression or reject an oversized latest input.
        // Do it before changing the live Engine/Conversation, even on a same-key cold replay.
        val selectedHistory = if (prepareColdHistory != null && acceptedWarm == null) {
            prepareColdHistory()
        } else initialTurnHistory
        // Use the provider's final, cold-budgeted history. For a completed text TOOL
        // batch, create the Conversation with its real MODEL(toolCalls) prefix instead
        // of creating an empty Conversation that streamTurns would immediately rebuild.
        val preparedColdToolReplay by lazy {
            if (!prefixOnly && warmToolResults.isNotEmpty()) {
                prepareNativeColdToolReplay(selectedHistory, ::nativeUserMessage)
            } else null
        }
        val nativeHistory by lazy {
            if (prefixOnly) requireNotNull(nativePrewarmHistory(selectedHistory)) { "Unsupported history for LiteRT prewarm" }
            else preparedColdToolReplay?.first ?: nativeInitialHistory(selectedHistory, ::nativeUserMessage)
        }
        val nativeInitialMessages by lazy { nativeHistory.orEmpty() }
        val nativeInitialSignatures by lazy {
            if (nativeHistory == null || preparedColdToolReplay != null) emptyList()
            else (if (prefixOnly) selectedHistory else selectedHistory.dropLast(1)).map { it.signature }
        }
        val nativeColdToolSignatures by lazy {
            preparedColdToolReplay?.let { selectedHistory.map { turn -> turn.signature } }
        }
        if (prefixOnly) {
            // Validate and materialize replay before closing any existing Conversation.
            nativeInitialMessages
            if (!isPrewarmCurrent()) throw CancellationException("Superseded LiteRT prewarm")
        }

        if (current != null && current.engineKey == desiredEngineKey) {
            if (sameConversation && !prefixOnly) {
                // Full reuse — Engine AND Conversation kept. The KV cache (and therefore
                // [processed]) is left intact so the next streamTurns can warm-continue.
                current.pendingStreamOwner = requestId
                android.util.Log.i("LiteRtRuntime", "perf: request=$requestId engine=resident conversation=resident warmKv=${acceptedWarm != null}")
                return@withLock LoadOutcome(
                    accelerator = accel,
                    visionEnabled = current.engineKey.supportImage,
                    visionFellBackToTextOnly = false,
                    fileSupportsSpeculativeDecoding = current.fileSupportsSpeculativeDecoding,
                    speculativeDecodingEngaged = current.speculativeDecodingEngaged,
                    warmRemainingTokens = acceptedWarm,
                )
            }
            // Engine kept; the foreground session, config or prewarm history changed.
            // The KV cache is gone, so [processed] must be cleared.
            try { current.conversation.close() } catch (_: Throwable) {}
            current.conversation = try {
                createConversationWithFlags(
                    engine = current.engine,
                    backend = acceleratorToBackend(current.engineKey.accelerator),
                    spec = desiredConversationSpec,
                    initialMessages = nativeInitialMessages,
                    prefixOnly = prefixOnly,
                )
            } catch (t: Throwable) {
                try { current.engine.close() } catch (_: Throwable) {}
                loaded = null
                publishBackendStatus()
                throw t
            }
            current.initialHistorySignatures = nativeInitialSignatures
            current.initialColdToolHistorySignatures = nativeColdToolSignatures
            current.conversationKey = desiredConversationKey
            current.conversationSpec = desiredConversationSpec
            current.sessionId = sessionId
            current.processed.clear()
            current.pendingToolBatch = null
            current.completedToolTurn = null
            current.pristineConversation = true
            current.prefixPrewarmed = prefixOnly
            current.pendingStreamOwner = requestId
            android.util.Log.i("LiteRtRuntime", "perf: request=$requestId engine=resident conversation=recreated")
            return@withLock LoadOutcome(
                accelerator = accel,
                visionEnabled = current.engineKey.supportImage,
                visionFellBackToTextOnly = false,
                fileSupportsSpeculativeDecoding = current.fileSupportsSpeculativeDecoding,
                speculativeDecodingEngaged = current.speculativeDecodingEngaged,
            )
        }

        // Reuse an Engine initialized while the user was opening/selecting this model.
        // Prefix prewarm also enters here using the exact provider-built config.
        preloaded?.let { staged ->
            if (staged.engineKey == desiredEngineKey) {
                preloaded = null
                try {
                    val conv = createConversationWithFlags(
                        staged.engine,
                        acceleratorToBackend(staged.engineKey.accelerator),
                        desiredConversationSpec,
                        initialMessages = nativeInitialMessages,
                        prefixOnly = prefixOnly,
                    )
                    loaded = LoadedModel(
                        engineKey = staged.engineKey,
                        conversationKey = desiredConversationKey,
                        conversationSpec = desiredConversationSpec,
                        sessionId = sessionId,
                        engine = staged.engine,
                        conversation = conv,
                        fileSupportsSpeculativeDecoding = staged.fileSupportsSpeculativeDecoding,
                        speculativeDecodingEngaged = staged.speculativeDecodingEngaged,
                        backendNote = staged.backendNote,
                        initialHistorySignatures = nativeInitialSignatures,
                        initialColdToolHistorySignatures = nativeColdToolSignatures,
                        prefixPrewarmed = prefixOnly,
                        pendingStreamOwner = requestId,
                    )
                    publishBackendStatus()
                    android.util.Log.i("LiteRtRuntime", "ensureLoaded: reused preloaded Engine")
                    android.util.Log.i("LiteRtRuntime", "perf: request=$requestId engine=preloaded conversation=new")
                    armIdleTeardown()
                    return@withLock LoadOutcome(
                        accelerator = staged.engineKey.accelerator,
                        visionEnabled = staged.engineKey.supportImage,
                        visionFellBackToTextOnly = false,
                        fileSupportsSpeculativeDecoding = staged.fileSupportsSpeculativeDecoding,
                        speculativeDecodingEngaged = staged.speculativeDecodingEngaged,
                    )
                } catch (t: Throwable) {
                    try { staged.engine.close() } catch (_: Throwable) {}
                    publishBackendStatus()
                    if (prefixOnly) throw t // best-effort prewarm; real requests keep the ordinary path
                    android.util.Log.w("LiteRtRuntime", "preloaded Conversation failed; retrying the same backend", t)
                }
            } else {
                // Settings/model changed during the background load; discard stale Engine.
                try { staged.engine.close() } catch (_: Throwable) {}
                preloaded = null
                publishBackendStatus()
            }
        }

        // Engine swap path: tear down any prior Engine + Conversation.
        try { current?.conversation?.close() } catch (_: Throwable) {}
        try { current?.engine?.close() } catch (_: Throwable) {}
        loaded = null
        publishBackendStatus()

        // Match Box: load ONLY the backend explicitly selected for this model.
        // A failure is propagated to the provider; never retry on CPU or persist CPU.
        val loadResult = try {
            tryLoadWithBackend(
                desiredEngineKey, accel, desiredConversationSpec, nativeInitialMessages,
                prefixOnly = prefixOnly,
                isPrewarmCurrent = isPrewarmCurrent,
                fileSupportsSpeculativeDecoding = supportsSpeculativeDecoding,
            )
        } catch (t: Throwable) {
            throw classifyEngineError(modelPath, t)
        }

        loaded = LoadedModel(
            engineKey = desiredEngineKey.copy(
                accelerator = loadResult.accelerator,
                supportImage = loadResult.supportImage,
            ),
            conversationKey = desiredConversationKey,
            conversationSpec = desiredConversationSpec,
            sessionId = sessionId,
            engine = loadResult.engine,
            conversation = loadResult.conversation,
            fileSupportsSpeculativeDecoding = supportsSpeculativeDecoding,
            speculativeDecodingEngaged = effectiveSpeculativeDecoding,
            backendNote = null,
            initialHistorySignatures = nativeInitialSignatures,
            initialColdToolHistorySignatures = nativeColdToolSignatures,
            prefixPrewarmed = prefixOnly,
            pendingStreamOwner = requestId,
        )
        publishBackendStatus()
        android.util.Log.i(
            "LiteRtRuntime",
            "ensureLoaded: accel=${loadResult.accelerator} visionEnabled=${loadResult.supportImage} " +
                "fileSupportsSpecDecoding=$supportsSpeculativeDecoding " +
                "specDecodingEngaged=$effectiveSpeculativeDecoding",
        )
        LoadOutcome(
            accelerator = loadResult.accelerator,
            visionEnabled = loadResult.supportImage,
            visionFellBackToTextOnly = false,
            fileSupportsSpeculativeDecoding = supportsSpeculativeDecoding,
            speculativeDecodingEngaged = effectiveSpeculativeDecoding,
        )
    }

    private class LoadResult(
        val engine: Engine,
        val conversation: Conversation,
        val accelerator: String,
        /** Matches the model's explicit vision setting; no text-only init fallback. */
        val supportImage: Boolean,
    )

    /**
     * Result returned by [ensureLoaded]: the selected accelerator and engine capabilities.
     * [visionFellBackToTextOnly] remains for caller compatibility but is always false in
     * Box-style mode: an initialization failure no longer changes backend or modalities.
     */
    data class LoadOutcome(
        val accelerator: String,
        val visionEnabled: Boolean,
        val visionFellBackToTextOnly: Boolean,
        /** True iff `Capabilities.hasSpeculativeDecodingSupport()` returned true for the
         *  model file. */
        val fileSupportsSpeculativeDecoding: Boolean,
        /** True iff the caller requested speculative decoding AND the file supports it
         *  AND the SDK was configured with a non-OFF mode during engine init. */
        val speculativeDecodingEngaged: Boolean,
        /** Non-null only for a verified warm request with enough live KV headroom. */
        val warmRemainingTokens: Int? = null,
    )

    /**
     * Build + initialize an Engine, then open a Conversation. Throws if either step fails.
     *
     * Mirrors Gallery's `LlmChatModelHelper.initialize()`:
     *   - EngineConfig with explicit `maxNumTokens`
     *   - `cacheDir` only when modelPath sits in `/data/local/tmp`
     *   - explicit per-engine speculative decoding mode
     */
    @OptIn(ExperimentalApi::class)
    private suspend fun tryLoadWithBackend(
        engineKey: EngineKey,
        accel: String,
        conversationSpec: ConversationSpec,
        initialMessages: List<Message> = emptyList(),
        prefixOnly: Boolean = false,
        isPrewarmCurrent: () -> Boolean,
        fileSupportsSpeculativeDecoding: Boolean,
    ): LoadResult {
        val engine = createEngineWithBackend(engineKey, accel)
        // Do not prefill a conversation that became obsolete during slow native init.
        // A newer request can consume this useful staged engine under the same mutex.
        if (prefixOnly && !isPrewarmCurrent()) {
            preloaded = PreloadedEngine(
                engineKey = engineKey,
                engine = engine,
                fileSupportsSpeculativeDecoding = fileSupportsSpeculativeDecoding,
                speculativeDecodingEngaged = engineKey.speculativeDecoding,
            )
            publishBackendStatus()
            armIdleTeardown()
            android.util.Log.i("LiteRtRuntime", "perf: prefixPrewarm=skipped reason=superseded-after-engine-init engine=staged")
            throw CancellationException("Superseded LiteRT prewarm")
        }
        val conv = try {
            createConversationWithFlags(
                engine = engine,
                backend = acceleratorToBackend(accel),
                spec = conversationSpec,
                initialMessages = initialMessages,
                prefixOnly = prefixOnly,
            )
        } catch (t: Throwable) {
            try { engine.close() } catch (_: Throwable) {}
            throw t
        }
        return LoadResult(engine, conv, accel, engineKey.supportImage)
    }

    /** Engine initialization shared by cold generation and background preload. */
    @OptIn(ExperimentalApi::class)
    private suspend fun createEngineWithBackend(engineKey: EngineKey, accel: String): Engine {
        val hardware = withContext(Dispatchers.IO) {
            LiteRtModelMetadata.hardwareInfo(File(engineKey.modelPath))
        }
        hardware?.requireTextBackend(accel)
        val backend = acceleratorToBackend(accel)
        // Only instantiate requested media executors. Prefer the existing working
        // backend when the native model supports it; otherwise use native priority.
        val visionPreference = when (engineKey.visionAccelerator) {
            "cpu" -> "CPU"
            "npu", "tpu" -> "NPU"
            else -> "GPU"
        }
        val visionChoice = if (engineKey.supportImage) {
            hardware?.visionBackend(visionPreference) ?: visionPreference
        } else null
        val audioChoice = if (engineKey.supportAudio) hardware?.audioBackend() ?: "CPU" else null
        val visionBackend = visionChoice?.let(::acceleratorToBackend)
        val audioBackend = audioChoice?.let(::acceleratorToBackend)
        android.util.Log.i("LiteRtRuntime", "model hardware: model=${File(engineKey.modelPath).name} " +
            "text=$accel reported=${hardware?.text?.backends} vision=$visionChoice audio=$audioChoice " +
            "npuBrand=${hardware?.text?.npuBrand} soc=${hardware?.text?.socName} minRuntime=${hardware?.minRuntimeVersion}")

        // cacheDir: matches Google AI Edge Gallery's LlmChatModelHelper exactly. Only set
        // when the model path is the ADB push debug location (/data/local/tmp). For
        // installed models (filesDir/local-models/...) the SDK does its own cache
        // management internally; passing a non-null cacheDir for those paths diverges
        // from Gallery's reference build with unknown side effects on vision-backend init.
        val engineConfig = EngineConfig(
            modelPath = engineKey.modelPath,
            backend = backend,
            visionBackend = visionBackend,
            audioBackend = audioBackend,
            maxNumTokens = engineKey.maxNumTokens,
            speculativeDecodingConfig = nativeSpeculativeConfig(engineKey.speculativeDecoding, engineKey.adaptiveSpeculativeDecoding),
            cacheDir = if (engineKey.modelPath.startsWith("/data/local/tmp"))
                context.getExternalFilesDir(null)?.absolutePath
            else null,
        )

        val engine = withContext(Dispatchers.IO) {
            // Daily conversations should not enable LiteRT-LM benchmark telemetry.
            // Normal chat does not collect BenchmarkInfo. The standalone benchmark()
            // uses its own native handle under the same runtime mutex.
            ExperimentalFlags.enableBenchmark = false
            val previousIrModel = ExperimentalFlags.gpuUseIrModel
            ExperimentalFlags.gpuUseIrModel = engineKey.gpuUseIrModel
            val e = try {
                Engine(engineConfig).also { built ->
                    try {
                        val initStartedNs = System.nanoTime()
                        built.initialize()
                        android.util.Log.i(
                            "LiteRtRuntime",
                            "perf: engineInitMs=${(System.nanoTime() - initStartedNs) / 1_000_000L} " +
                                "accelerator=$accel model=${File(engineKey.modelPath).name} gpuUseIrModel=${engineKey.gpuUseIrModel} specDecodingMode=${engineConfig.speculativeDecodingConfig?.mode}",
                        )
                    } catch (t: Throwable) {
                        // Close the partially-constructed engine to release its native
                        // handle before propagating.
                        try { built.close() } catch (_: Throwable) {}
                        throw t
                    }
                }
            } finally {
                ExperimentalFlags.gpuUseIrModel = previousIrModel
            }
            e
        }

        return engine
    }

    /**
     * Build a Conversation with the constrained-decoding flag dance.
     *
     * Sampler choice mirrors Gallery:
     *   - NPU backend → samplerConfig MUST be null.
     *   - GPU/CPU backend → explicit SamplerConfig with the caller's topK/topP/temperature.
     */
    @OptIn(ExperimentalApi::class)
    private fun createConversationWithFlags(
        engine: Engine,
        backend: Backend,
        spec: ConversationSpec,
        initialMessages: List<Message> = emptyList(),
        prefixOnly: Boolean = false,
    ): Conversation {
        ExperimentalFlags.enableConversationConstrainedDecoding = spec.constrainedDecoding
        return try {
            val startedNs = System.nanoTime()
            val conversation = engine.createConversation(
                ConversationConfig(
                    samplerConfig = if (backend is Backend.NPU) {
                        null
                    } else {
                        SamplerConfig(
                            topK = spec.topK,
                            topP = spec.topP,
                            temperature = spec.temperature,
                        )
                    },
                    systemInstruction = spec.systemInstruction,
                    initialMessages = initialMessages,
                    tools = spec.tools,
                    thinkingConfig = spec.thinkingConfig,
                    // Surface tool calls instead of dispatching them. The SDK would happily
                    // run them itself, but that path skips the host's approval prompt, the
                    // auto-approve allowlist, the HARDLINE floor, and the per-turn
                    // wall-clock budget. [LiteRtProvider] republishes the calls as ordinary
                    // tool parts so the normal execution path applies.
                    automaticToolCalling = false,
                    prefillPrefaceOnInit = prefixOnly,
                )
            )
            if (prefixOnly) {
                // RunPrefill is synchronous in LiteRT-LM 0.20.0; verify that it really filled KV.
                try {
                    val occupied = conversation.getTokenCount()
                    check(occupied > 0) { "LiteRT preface did not populate KV cache" }
                    android.util.Log.i("LiteRtRuntime", "perf: prefixPrewarm=ready kvTokens=$occupied historyMessages=${initialMessages.size}")
                } catch (t: Throwable) {
                    try { conversation.close() } catch (_: Throwable) {}
                    throw t
                }
            }
            android.util.Log.i(
                "LiteRtRuntime",
                "perf: conversationInitMs=${(System.nanoTime() - startedNs) / 1_000_000L} " +
                    "backend=${backend.name}",
            )
            conversation
        } finally {
            ExperimentalFlags.enableConversationConstrainedDecoding = false
        }
    }

    /** Close + rebuild the live Conversation in place, clearing its KV cache. Caller must
     *  hold [mutex] and must clear [LoadedModel.processed] itself. */
    private fun recreateConversationLocked(
        instance: LoadedModel,
        initialMessages: List<Message> = emptyList(),
    ) {
        try { instance.conversation.close() } catch (_: Throwable) {}
        instance.conversation = try {
            createConversationWithFlags(
                engine = instance.engine,
                backend = acceleratorToBackend(instance.engineKey.accelerator),
                spec = instance.conversationSpec,
                initialMessages = initialMessages,
            )
        } catch (t: Throwable) {
            try { instance.engine.close() } catch (_: Throwable) {}
            loaded = null
            publishBackendStatus()
            throw t
        }
        instance.pristineConversation = true
        instance.prefixPrewarmed = false
        instance.pendingToolBatch = null
        instance.completedToolTurn = null
        instance.initialHistorySignatures = emptyList() // overwritten by streamTurns for native cold
        instance.initialColdToolHistorySignatures = null
    }

    /**
     * Stream one assistant response.
     *
     * [history] is the FULL turn list for the conversation (already trimmed to the model's
     * context budget by the caller). The runtime decides — via [planTurns] — whether the
     * live Conversation's KV cache already holds a prefix of [history]:
     *
     *  - **Warm:** the cache holds everything except exactly one newly-appended turn → send
     *    only that turn's [Turn.rawText]; the SDK's chat template applies role wrapping and
     *    the prior turns are reused from the cache (Gallery's behaviour).
     *  - **Native TOOL:** execute only after AgentLoop approval, submit SDK TOOL-role
     *    results, and reconcile the completed assistant against returned host history
     *    before the next ordinary Warm append.
     *  - **Cold:** first turn, changed history or unsupported input → recreate with
     *    role-bearing initialMessages when the last turn is USER. [coldBlob] remains
     *    the compatibility path for unmatched tool continuations ending ASSISTANT.
     *
     * Text events carry incremental SDK chunks; the runtime retains the complete reply
     * only for history reconciliation.
     *
     * Caller MUST have called [ensureLoaded] first. The [mutex] is held for the whole
     * inference so two concurrent callers queue up rather than racing the Conversation.
     */
    @OptIn(ExperimentalApi::class)
    fun streamTurns(
        requestId: String,
        history: List<Turn>,
        coldBlob: String,
        toolResults: List<RuntimeToolResult> = emptyList(),
        images: List<Bitmap> = emptyList(),
        audioClips: List<ByteArray> = emptyList(),
        onThinking: ((String) -> Unit)? = null,
        maxOutputToken: Int? = null,
        preferContextCompression: Boolean = false,
        responseReservePercent: Int = 25,
        forceCold: Boolean = false,
        requireWarm: Boolean = false,
        decoding: me.rerere.locallm.LiteRtDecodingSettings = me.rerere.locallm.LiteRtDecodingSettings(),
    ): Flow<StreamEvent> = channelFlow {
        try { mutex.withLock {
            requireSafeEngineLocked()
            val instance = loaded
                ?: throw IllegalStateException("Call ensureLoaded(...) before streamTurns()")

            val hasMedia = images.isNotEmpty() || audioClips.isNotEmpty()
            val historySignatures = history.map { it.signature }
            // The provider has now entered its generation call, so a pending-request
            // reservation is no longer needed; the mutex protects the active stream.
            check(instance.pendingStreamOwner == requestId) {
                "LiteRT request was superseded before generation started; retry this turn"
            }
            instance.pendingStreamOwner = null
            // A native TOOL continuation completed on the previous request. Only now
            // can we see RikkaHub's finalized assistant part ordering and transformations.
            // Reconcile against actual UI history before trusting the SDK's warm KV state.
            val completedToolTurn = instance.completedToolTurn
            val syncedToolPrefix = reconciledToolTurnSignatures(completedToolTurn, history)
            instance.completedToolTurn = null  // one-shot; mismatches must fall back to Cold
            if (completedToolTurn != null) instance.processed.clear()
            if (syncedToolPrefix != null) {
                instance.processed.addAll(syncedToolPrefix)
                android.util.Log.i("LiteRtRuntime", "streamTurns: tool turn history synchronized")
            } else if (completedToolTurn != null) {
                // No user content in logs; report only the safe Cold decision.
                android.util.Log.d("LiteRtRuntime", "streamTurns: tool turn history mismatch; Cold recovery")
            }
            // The host has finished approval/execution and returned the tool outputs.
            // Continue the SAME Conversation with a real TOOL-role message only when the
            // exact pending call ids, arguments and unchanged conversation prefix match.
            // Otherwise use the existing Cold recovery path (edits/retries/reloads).
            val nativeToolResults = if (!forceCold && !hasMedia) {
                matchNativeToolResults(instance.pendingToolBatch, history, toolResults)
            } else null
            if (!forceCold && toolResults.isNotEmpty() && nativeToolResults == null) {
                android.util.Log.w(
                    "LiteRtRuntime",
                    "streamTurns: native TOOL continuation unavailable: " +
                        nativeToolMatchFailureReason(instance.pendingToolBatch, history, toolResults) +
                        "; hostTurns=${history.size}; results=${toolResults.size}",
                )
            }
            // Construct a role-correct Cold fallback only for actual executed tool parts.
            // Never parse tool-looking text generated by the model into executable calls.
            val coldToolReplay = if (nativeToolResults == null && !hasMedia && toolResults.isNotEmpty()) {
                nativeColdToolContinuation(history, ::nativeUserMessage)
            } else null
            // External attachment URIs may be mutable; never trust a cached prefix
            // containing them solely because its URL is unchanged.
            val mutableMedia = history.any { turn ->
                turn.images.any { !it.url.startsWith("data:", ignoreCase = true) } ||
                    turn.audio.any { !it.url.startsWith("data:", ignoreCase = true) }
            }
            val prewarmedAppend = !forceCold && !hasMedia && !mutableMedia &&
                reusablePrewarmedInputTokens(
                    instance.pristineConversation && instance.prefixPrewarmed,
                    instance.initialHistorySignatures, history, toolResults,
                ) != null
            val planned = when {
                forceCold -> TurnPlan.Cold
                prewarmedAppend -> TurnPlan.Warm(sendFromIndex = history.lastIndex)
                else -> planTurns(instance.processed, historySignatures, hasMedia || mutableMedia)
            }
            // Only a newly appended USER can be submitted as a user message.
            val plan = if (planned is TurnPlan.Warm &&
                history[planned.sendFromIndex].role != ROLE_USER
            ) TurnPlan.Cold else planned
            // A warm-approved request has not passed full-history cold budgeting.
            // Never replay it if the live plan unexpectedly changes after reservation.
            if (requireWarm && nativeToolResults == null && plan !is TurnPlan.Warm) {
                throw LocalContextBudgetException("Verified LiteRT KV prefix changed; retry this turn.")
            }

            val inputText: String = if (nativeToolResults != null) {
                android.util.Log.i(
                    "LiteRtRuntime",
                    "streamTurns: native TOOL continuation, responses=${nativeToolResults.size}",
                )
                ""
            } else when (plan) {
                is TurnPlan.Warm -> {
                    if (prewarmedAppend) {
                        android.util.Log.i("LiteRtRuntime", "perf: prefixPrewarm=hit request=$requestId budget=live-kv")
                    }
                    android.util.Log.d("LiteRtRuntime", "streamTurns: Warm append")
                    history[plan.sendFromIndex].rawText
                }
                TurnPlan.Cold -> {
                    // Both normal Cold and tool-result Cold use real SDK roles.
                    // The compatibility text blob remains for unsupported non-tool agent turns.
                    val expectedSignatures = if (history.lastOrNull()?.role == ROLE_USER) {
                        history.dropLast(1).map { it.signature }
                    } else emptyList()
                    // forceCold rejects previously consumed/live KV, not a pristine
                    // Conversation just created with this exact cold-budgeted TOOL prefix.
                    val matchingPristineToolReplay = coldToolReplay != null &&
                        !hasMedia && !mutableMedia && matchesPreparedColdToolReplay(
                            instance.initialColdToolHistorySignatures, historySignatures,
                            instance.pristineConversation, instance.prefixPrewarmed,
                        )
                    val matchingPristine = coldToolReplay == null && history.lastOrNull()?.role == ROLE_USER &&
                        instance.initialColdToolHistorySignatures == null &&
                        instance.pristineConversation && instance.initialHistorySignatures == expectedSignatures
                    val prewarmHeadroom = if (matchingPristine && instance.prefixPrewarmed && !hasMedia && !mutableMedia) {
                        val occupied = runCatching { instance.conversation.getTokenCount() }.getOrNull()
                        remainingWarmTokens(instance.engineKey.maxNumTokens, occupied,
                            LiteRtTokenEstimator.incrementalInputTokens(history.last().rawText))
                    } else null
                    val canReusePristine = matchingPristineToolReplay ||
                        (matchingPristine && (!instance.prefixPrewarmed ||
                            (prewarmHeadroom != null && prewarmHeadroom >= LiteRtProvider.responseReserveTokens(
                                instance.engineKey.maxNumTokens, responseReservePercent))))
                    if (matchingPristine && instance.prefixPrewarmed && !canReusePristine) {
                        android.util.Log.i("LiteRtRuntime", "perf: prefixPrewarm=miss reason=kv-headroom-or-media")
                    }
                    val nativeHistory = if (canReusePristine) emptyList() else
                        coldToolReplay?.first ?: nativeInitialHistory(history, ::nativeUserMessage)
                    val nativeSignatures = if (nativeHistory != null && coldToolReplay == null) expectedSignatures else emptyList()
                    if (!canReusePristine) {
                        recreateConversationLocked(instance, nativeHistory.orEmpty())
                        instance.initialHistorySignatures = nativeSignatures
                        android.util.Log.i(
                            "LiteRtRuntime",
                            "streamTurns: Cold recreated; nativeHistory=${nativeHistory?.size ?: -1}",
                        )
                    } else {
                        if (matchingPristineToolReplay) {
                            android.util.Log.i("LiteRtRuntime", "perf: coldToolReplay=prepared-hit request=$requestId")
                        } else if (instance.prefixPrewarmed) {
                            android.util.Log.i("LiteRtRuntime", "perf: prefixPrewarm=hit request=$requestId")
                        }
                        android.util.Log.d("LiteRtRuntime", "streamTurns: Cold pristine Conversation with matching prefix")
                    }
                    instance.processed.clear()
                    if (coldToolReplay != null) {
                        android.util.Log.i(
                            "LiteRtRuntime",
                            "streamTurns: Cold native TOOL replay; initialMessages=${coldToolReplay.first.size} reused=$matchingPristineToolReplay",
                        )
                    } else if (nativeHistory == null) {
                        android.util.Log.w("LiteRtRuntime", "streamTurns: unsupported Cold fallback to plain text history")
                    }
                    if (coldToolReplay != null) "" else if (nativeHistory != null) history.last().rawText else coldBlob
                }
            }

            val conv = instance.conversation
            // The live KV count is an inexpensive snapshot, not a hypothetical prompt
            // tokenizer. Use it only for a verified warm append or native TOOL continuation.
            val warmRemaining = if (nativeToolResults != null || plan is TurnPlan.Warm) {
                val inputTokens = LiteRtTokenEstimator.incrementalInputTokens(inputText, nativeToolResults)
                val occupied = runCatching { conv.getTokenCount() }.getOrNull()
                remainingWarmTokens(instance.engineKey.maxNumTokens, occupied, inputTokens)
            } else null
            val reserve = LiteRtProvider.responseReserveTokens(instance.engineKey.maxNumTokens, responseReservePercent)
            if (warmRemaining != null && warmRemaining < reserve && preferContextCompression &&
                history.count { it.role == ROLE_USER } > 1) {
                android.util.Log.i("LiteRtRuntime", "Warm KV budget requests preflight compression")
                throw LocalContextCompressionRequiredException()
            }
            if (requireWarm && (warmRemaining == null || warmRemaining < reserve)) {
                throw LocalContextBudgetException("Verified LiteRT KV headroom is no longer available; retry this turn.")
            }
            // The warm output cap is based on live KV plus only the new input estimate.
            // Keep the SDK's native overflow protection authoritative.
            val effectiveOutputLimit = if (maxOutputToken != null && warmRemaining != null && warmRemaining > 0)
                minOf(maxOutputToken, warmRemaining) else maxOutputToken
            // The other place a broken GPU delegate faults: it can survive engine init and
            // only die once real work is submitted. Re-arm for every turn; the first token
            // below disarms.
            // Build Contents in Gallery's order: images and audio first, text last.
            val contentList = mutableListOf<Content>()
            for (image in images) contentList.add(Content.ImageBytes(image.toPngByteArray()))
            for (clip in audioClips) contentList.add(Content.AudioBytes(clip))
            if (inputText.trim().isNotEmpty()) contentList.add(Content.Text(inputText))
            val inputMessage = when {
                nativeToolResults != null -> nativeToolResponseMessage(nativeToolResults)
                coldToolReplay != null -> coldToolReplay.second
                else -> Message.user(Contents.of(contentList))
            }
            // Consumed (or invalidated) before sending: a failed/cancelled call may not
            // replay the same results into a partially-mutated native Conversation.
            instance.pendingToolBatch = null

            // Set once the SDK reports the generation finished (either way). Read from the
            // flow's coroutine to tell a natural end from a cancellation.
            val generationFinished = java.util.concurrent.atomic.AtomicBoolean(false)
            val cancellationRequested = java.util.concurrent.atomic.AtomicBoolean(false)
            val nativeFinished = CompletableDeferred<Throwable?>()
            val responseBuilder = StringBuilder()
            // Tool callback chunks are independent. requestedTools.size supplies the next ID.
            var nativeFinishReason: String? = null
            var nativeExecutorStats: ExecutorStats? = null
            val requestedTools = mutableListOf<RuntimeToolCall>()
            // From this point onward native state may have changed, even if a send
            // throws or the user cancels before the first token arrives.
            instance.pristineConversation = false
            instance.initialColdToolHistorySignatures = null
            val usedPrewarmedPrefix = instance.prefixPrewarmed
            instance.prefixPrewarmed = false
            val sendStartedNs = System.nanoTime()
            val firstOutputLogged = java.util.concurrent.atomic.AtomicBoolean(false)
            val firstTextLogged = java.util.concurrent.atomic.AtomicBoolean(false)
            val perfMode = when {
                nativeToolResults != null -> "tool-warm"
                usedPrewarmedPrefix -> "prefix-prewarmed"
                plan is TurnPlan.Warm -> "warm"
                else -> "cold"
            }
            fun logFirstOutput(kind: String) {
                if (firstOutputLogged.compareAndSet(false, true)) {
                    android.util.Log.i("LiteRtRuntime", "perf: request=$requestId mode=$perfMode firstOutputMs=${(System.nanoTime() - sendStartedNs) / 1_000_000L} kind=$kind")
                }
            }
            try {
            conv.sendMessageStream(
                inputMessage,
                object : MessageCallback {
                    override fun onMessage(message: Message) {
                        message.finishReason?.let { reason ->
                            nativeFinishReason = reason
                            nativeExecutorStats = message.executorStats
                        }
                        message.channels["thought"]?.let { thinking ->
                            if (thinking.isNotEmpty()) {
                                logFirstOutput("thinking")
                                onThinking?.invoke(thinking)
                                trySendBlocking(StreamEvent.ThinkingDelta(thinking))
                            }
                        }
                        val text = message.toString()
                        if (text.isNotEmpty()) {
                            logFirstOutput("text")
                            if (firstTextLogged.compareAndSet(false, true)) {
                                android.util.Log.i("LiteRtRuntime", "perf: request=$requestId mode=$perfMode firstTextMs=${(System.nanoTime() - sendStartedNs) / 1_000_000L}")
                            }
                            responseBuilder.append(text)
                            trySendBlocking(StreamEvent.Delta(text))
                        }
                        if (message.toolCalls.isNotEmpty()) {
                            logFirstOutput("tool")
                            val fresh = runtimeToolChunk(requestId, requestedTools.size, message.toolCalls)
                            requestedTools.addAll(fresh)
                            trySendBlocking(StreamEvent.ToolCalls(fresh))
                        }
                    }
                    override fun onDone() {
                        android.util.Log.i("LiteRtRuntime", "perf: request=$requestId mode=$perfMode generationMs=${(System.nanoTime() - sendStartedNs) / 1_000_000L} outputReceived=${firstOutputLogged.get()}")
                        val fullResponse = responseBuilder.toString()
                        // The Conversation's KV cache now holds [history…] + the assistant
                        // turn just generated. Record that so the NEXT call can warm-continue
                        // if it is a clean single-turn append. Mutating [processed] here is
                        // safe: the mutex is held for this whole streamTurns invocation.
                        instance.processed.clear()
                        instance.completedToolTurn = null
                        if (!cancellationRequested.get()) {
                            if (nativeToolResults == null && coldToolReplay == null) {
                                // Ordinary turns are represented in RikkaHub as one newly
                                // appended assistant message; regular Warm behaviour is safe.
                                instance.processed.addAll(historySignatures)
                                instance.processed.add(turnSignature(ROLE_ASSISTANT, fullResponse))
                            } else if (requestedTools.isEmpty() && fullResponse.isNotBlank()) {
                                // SDK native history uses MODEL/TOOL/MODEL, while RikkaHub
                                // stores these in one ASSISTANT UIMessage. Reconcile its
                                // exact final rendering on the next call before Warm reuse.
                                instance.completedToolTurn = CompletedNativeToolTurn(
                                    precedingTurns = history.dropLast(1).toList(),
                                    assistantBeforeFinalReply = history.last(),
                                    finalReply = fullResponse,
                                )
                            }
                            if (requestedTools.isNotEmpty()) {
                                // Another tool step must be approved/executed by AgentLoop;
                                // do not mark this multi-tool sequence as complete yet.
                                val anchor = if (history.lastOrNull()?.role == ROLE_ASSISTANT) {
                                    historySignatures.dropLast(1)
                                } else historySignatures
                                instance.pendingToolBatch = PendingToolBatch(
                                    anchor, requestedTools.toList(),
                                    assistantPrefix = history.lastOrNull()?.takeIf { it.role == ROLE_ASSISTANT }?.rawText,
                                )
                            }
                        }
                        instance.lastUseAtMs = android.os.SystemClock.elapsedRealtime()
                        generationFinished.set(true)
                        nativeFinished.complete(null)
                    }
                    override fun onError(throwable: Throwable) {
                        // The KV-cache state is now unknown — force the next turn cold.
                        instance.processed.clear()
                        instance.pendingToolBatch = null
                        instance.completedToolTurn = null
                        instance.lastUseAtMs = android.os.SystemClock.elapsedRealtime()
                        generationFinished.set(true)
                        nativeFinished.complete(throwable)
                    }
                },
                emptyMap(),
                repetitionPenaltyConfig = decoding.nativePenalty(),
                noRepeatNgramConfig = decoding.nativeNgram(),
                maxOutputToken = effectiveOutputLimit,
            )
            } catch (t: Throwable) {
                // A synchronous SDK submission error has no successful generation to reuse.
                instance.processed.clear()
                instance.pendingToolBatch = null
                instance.completedToolTurn = null
                instance.lastUseAtMs = android.os.SystemClock.elapsedRealtime()
                throw t
            }
            try {
                // Do not close the response channel in onDone: publish the final KV
                // snapshot from this coroutine, outside the native callback thread.
                val error = nativeFinished.await()
                if (error == null) {
                    nativeExecutorStats?.let { logExecutorStats(requestId, it) }
                    nativeFinishReason?.let { reason ->
                        android.util.Log.i("LiteRtRuntime", "perf: request=$requestId finishReason=$reason")
                        send(StreamEvent.TurnFinished(reason))
                    }
                    val count = runCatching { conv.getTokenCount() }
                        .onFailure { android.util.Log.d("LiteRtRuntime", "getTokenCount unavailable", it) }
                        .getOrNull()
                    if (count != null && count >= 0) {
                        android.util.Log.i(
                            "LiteRtRuntime",
                            "streamTurns: kvTokens=$count/${instance.engineKey.maxNumTokens}",
                        )
                        send(StreamEvent.ContextTokens(count))
                    }
                } else {
                    throw error
                }
            } finally {
                // A cancelled collector must request native stop before another turn
                // can use the Engine. Keep the mutex until acknowledgment or timeout.
                if (!generationFinished.get()) {
                    cancellationRequested.set(true)
                    android.util.Log.i("LiteRtRuntime", "stream cancelled; request native stop")
                    runCatching { conv.cancelProcess() }
                        .onFailure { android.util.Log.w("LiteRtRuntime", "cancelProcess failed", it) }
                }
                if (cancellationRequested.get()) {
                    withContext(NonCancellable) {
                        val acknowledged = withTimeoutOrNull(1_500L) {
                            nativeFinished.await()
                            true
                        } ?: false
                        if (!acknowledged) {
                            android.util.Log.w(
                                "LiteRtRuntime",
                                "native cancellation not acknowledged within 1500ms; quarantining Engine",
                            )
                            instance.unacknowledgedStop = nativeFinished
                            idleScope.launch {
                                nativeFinished.await()
                                mutex.withLock {
                                    if (loaded === instance) retireQuarantinedLocked()
                                }
                            }
                        }
                    }
                    // A late callback may have raced cancellation. Invalidate its state
                    // after acknowledgement; a quarantined instance will never be reused.
                    if (instance.unacknowledgedStop == null) {
                        instance.processed.clear()
                        instance.pendingToolBatch = null
                        instance.completedToolTurn = null
                    }
                }
            }
        } } finally {
            // Arm (or re-arm) the idle teardown. A new turn cancels the prior schedule and
            // starts a fresh window from now; no turn keeps the existing one ticking.
            armIdleTeardown()
        }
    }.flowOn(Dispatchers.IO)

    /**
     * Cancel the currently-running generation, if any. Safe to call when nothing is
     * generating. Does NOT tear down the Engine or Conversation; the runtime stays warm.
     */
    fun stop() {
        try { loaded?.conversation?.cancelProcess() } catch (_: Throwable) {}
    }

    /**
     * Serializes the standalone LiteRT-LM benchmark with normal chat and preloading.
     * Releasing the chat engine avoids two multi-GB native engines competing on 8 GB devices.
     * A request already generating holds [mutex] until it completes. New requests wait
     * until benchmark() returns. Never expose the benchmark engine as [loaded].
     *
     * JNI benchmark() is synchronous; coroutine cancellation is checked between runs.
     */
    @OptIn(ExperimentalApi::class)
    suspend fun <T> withExclusiveBenchmark(
        modelPath: String, accelerator: String, block: suspend () -> T,
    ): T {
        mutex.lock()
        try {
            requireSafeEngineLocked()
            // ensureLoaded -> streamTurns is a two-call handoff. Do not take its
            // engine away in that gap even though the mutex is briefly unlocked.
            check(loaded?.pendingStreamOwner == null) {
                "A local generation is about to start; retry Benchmark when it finishes"
            }
            idleTeardownJob?.cancel()
            idleTeardownJob = null
            try { loaded?.conversation?.close() } catch (_: Throwable) {}
            try { loaded?.engine?.close() } catch (_: Throwable) {}
            try { preloaded?.engine?.close() } catch (_: Throwable) {}
            loaded = null
            preloaded = null
            publishBackendStatus()
            // The normal chat Engine always starts with this flag off.
            ExperimentalFlags.enableBenchmark = false
            return block()
        } finally {
            mutex.unlock()
        }
    }

    /**
     * Tear down the currently loaded engine + conversation, if any.
     */
    suspend fun closeIfLoaded() = closeIfLoaded {}

    /** Run a disk mutation while generation and engine initialization remain excluded. */
    suspend fun closeIfLoaded(afterClose: suspend () -> Unit) = generationMutex.withLock {
        mutex.withLock {
            requireSafeEngineLocked()
            idleTeardownJob?.cancel()
            idleTeardownJob = null
            try { loaded?.conversation?.close() } catch (_: Throwable) {}
            try { loaded?.engine?.close() } catch (_: Throwable) {}
            try { preloaded?.engine?.close() } catch (_: Throwable) {}
            loaded = null
            preloaded = null
            publishBackendStatus()
            afterClose()
        }
    }

    /** Reconstruct media from the original saved attachment when a Cold prefix is rebuilt. */
    private fun nativeUserMessage(turn: Turn): Message {
        val parts = buildList<Content> {
            for (image in turn.images) {
                val bitmap = image.toLiteRtBitmap(context)
                    ?: error("Cannot restore a historical LiteRT image attachment")
                try { add(Content.ImageBytes(bitmap.toPngByteArray())) } finally { bitmap.recycle() }
            }
            for (audio in turn.audio) {
                add(Content.AudioBytes(audio.toLiteRtAudioBytes(context)
                    ?: error("Cannot restore a historical LiteRT audio attachment")))
            }
            if (turn.rawText.isNotBlank()) add(Content.Text(turn.rawText))
        }
        return Message.user(Contents.of(parts))
    }

    private fun Bitmap.toPngByteArray(): ByteArray {
        val stream = ByteArrayOutputStream()
        this.compress(Bitmap.CompressFormat.PNG, 100, stream)
        return stream.toByteArray()
    }

    companion object {
        /** The experiment is opt-in and only applies to the selected GPU backend. */
        internal fun effectiveGpuIrModel(requested: Boolean, accelerator: String): Boolean =
            requested && accelerator == "GPU"

        /**
         * Pure decision function: given the signatures the live Conversation has already
         * consumed ([processed]) and the caller's full [historySignatures], decide whether
         * the warm KV cache can be reused. Extracted for unit testing.
         *
         * Warm reuse requires ALL of:
         *  - no media inputs (the warm path sends one turn's text and has nowhere to attach
         *    per-call images/audio onto a prior turn);
         *  - the runtime has prior warm state ([processed] non-empty);
         *  - [processed] is a strict prefix of [historySignatures];
         *  - exactly one turn was appended (a clean continuation — more than one, or a
         *    rewritten earlier turn, goes cold so the full history is re-sent correctly).
         *
         * Any "no" answer is [TurnPlan.Cold], which is always correct — the warm path is
         * purely an optimisation.
         */
        /**
         * SDK-native Cold recovery. The newest user input must NOT be in initialMessages:
         * it is passed separately to sendMessageStream and includes current-turn media.
         * Null means this is an agent/tool continuation, not a fresh user turn.
         */
        internal fun nativeInitialHistory(
            history: List<Turn>,
            userMessage: (Turn) -> Message = { Message.user(it.rawText) },
        ): List<Message>? {
            if (history.lastOrNull()?.role != ROLE_USER) return null
            return nativeReplayHistory(history.dropLast(1), userMessage)
        }

        internal fun remainingWarmTokens(contextTokens: Int, occupied: Int?, inputTokens: Int): Int? {
            if (occupied == null || occupied <= 0) return null
            return (contextTokens.toLong() - occupied - inputTokens - LiteRtTokenEstimator.TEMPLATE_OVERHEAD_TOKENS)
                .coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
        }

        /** Only a verified, native-prefilled text prefix may bypass full cold budgeting. */
        internal fun reusablePrewarmedInputTokens(
            prefixReady: Boolean,
            prefix: List<String>,
            history: List<Turn>,
            supplied: List<RuntimeToolResult>,
        ): Int? {
            if (!prefixReady || supplied.isNotEmpty()) return null
            val last = history.lastOrNull() ?: return null
            if (last.role != ROLE_USER || history.any { it.images.isNotEmpty() || it.audio.isNotEmpty() }) return null
            if (prefix.size != history.size - 1 ||
                history.dropLast(1).map { it.signature } != prefix) return null
            return LiteRtTokenEstimator.incrementalInputTokens(last.rawText)
        }

        /** Read-only counterpart of streamTurns' exact prefix and tool-batch checks. */
        internal fun reusableInputTokens(
            processed: List<String>,
            completed: CompletedNativeToolTurn?,
            pending: PendingToolBatch?,
            history: List<Turn>,
            supplied: List<RuntimeToolResult>,
        ): Int? {
            val last = history.lastOrNull() ?: return null
            if (last.images.isNotEmpty() || last.audio.isNotEmpty()) return null
            // Be conservative with mutable historical attachment URIs.
            if (history.any { turn ->
                    turn.images.any { !it.url.startsWith("data:", ignoreCase = true) } ||
                        turn.audio.any { !it.url.startsWith("data:", ignoreCase = true) }
                }) return null
            val matched = matchNativeToolResults(pending, history, supplied)
            if (matched != null) return LiteRtTokenEstimator.incrementalInputTokens("", matched)
            if (supplied.isNotEmpty() || last.role != ROLE_USER) return null
            val prefix = if (completed == null) processed else {
                reconciledToolTurnSignatures(completed, history) ?: return null
            }
            return if (planTurns(prefix, history.map { it.signature }, false) is TurnPlan.Warm) {
                LiteRtTokenEstimator.incrementalInputTokens(last.rawText)
            } else null
        }

        internal fun shouldRecreateForCold(pristineConversation: Boolean): Boolean =
            !pristineConversation

        internal fun shouldDeferModelSwitch(pendingStream: Boolean, activeToolContinuation: Boolean): Boolean =
            pendingStream || activeToolContinuation

        internal fun planTurns(
            processed: List<String>,
            historySignatures: List<String>,
            hasMedia: Boolean,
        ): TurnPlan {
            if (hasMedia) return TurnPlan.Cold
            if (processed.isEmpty()) return TurnPlan.Cold
            if (processed.size >= historySignatures.size) return TurnPlan.Cold
            if (historySignatures.subList(0, processed.size) != processed) return TurnPlan.Cold
            if (historySignatures.size - processed.size != 1) return TurnPlan.Cold
            return TurnPlan.Warm(sendFromIndex = processed.size)
        }

        /**
         * True if the joined cause-chain message text indicates the SDK's vision-modality
         * executor failed at compile / init time. Extracted as a pure function for unit
         * testing. The canonical signature is `vision_litert_compiled_model_executor` (the
         * source file path in the SDK's native stack), but in practice the error can also
         * surface as `vision_litert` truncated, `CreateSharedMemoryManager is not
         * implemented` (the upstream root cause on Adreno 7xx + One UI / OriginOS), or
         * `gpu_backend_opengl.cc` (the file that hosts the stub). Match any of those.
         */
        /**
         * Serialise a `ToolCall`'s argument map to a JSON object string, matching the
         * `input` field of `UIMessagePart.Tool` so the host can parse it exactly like a
         * cloud provider's arguments payload.
         *
         * The SDK decodes arguments into plain Kotlin values (`String`, `Number`,
         * `Boolean`, `List`, `Map`, null) and its own converter is internal, so we walk the
         * structure ourselves. An unrecognised leaf is stringified rather than dropped: a
         * tool receiving a stringly-typed argument can still fail loudly, whereas a missing
         * key looks like the model never supplied it.
         */
        internal fun argumentsToJson(arguments: Map<String, Any?>): String =
            JsonObject(arguments.mapValues { (_, v) -> toJsonElement(v) }).toString()

        private fun toJsonElement(value: Any?): JsonElement = when (value) {
            null -> JsonNull
            is String -> JsonPrimitive(value)
            is Boolean -> JsonPrimitive(value)
            is Number -> JsonPrimitive(value)
            is Map<*, *> -> JsonObject(
                value.entries.associate { (k, v) -> k.toString() to toJsonElement(v) }
            )

            is Iterable<*> -> JsonArray(value.map { toJsonElement(it) })
            is Array<*> -> JsonArray(value.map { toJsonElement(it) })
            else -> JsonPrimitive(value.toString())
        }

        internal fun isVisionExecutorError(joinedMessage: String): Boolean =
            joinedMessage.contains("vision_litert", ignoreCase = true) ||
                joinedMessage.contains("CreateSharedMemoryManager", ignoreCase = true) ||
                joinedMessage.contains("gpu_backend_opengl", ignoreCase = true)
    }
}

private const val BACKGROUND_IDLE_RELEASE_GRACE_MS = 2_000L

/** Pending native calls alone are not a reason to keep the GPU allocated: the
 * agent may have returned to wait for user approval, or another session may be active. */
internal fun shouldRetainToolContinuation(
    sessionId: String?,
    hasPendingToolBatch: Boolean,
    activeAgentSessions: Set<String>,
): Boolean = hasPendingToolBatch && sessionId != null && sessionId in activeAgentSessions

/** Only the last run of the owning session can retire a batch. A null reason means cancellation or error. */
internal fun shouldDiscardToolBatch(
    owner: String?,
    sessionId: String,
    remainingRuns: Int,
    reason: AgentFinishReason?,
): Boolean = owner == sessionId && remainingRuns == 0 &&
    reason !is AgentFinishReason.AwaitingApproval && reason != AgentFinishReason.Paused

/** Zero means due now; a reserved request is checked again without closing its engine. */
internal fun idleReleaseWaitMs(
    lastUseMs: Long,
    nowMs: Long,
    timeoutMs: Long,
    reserved: Boolean,
    backgroundSinceMs: Long? = null,
    activeToolContinuation: Boolean = false,
): Long {
    // Zero retention setting disables automatic release, including the background policy.
    if (timeoutMs <= 0L) return Long.MAX_VALUE
    if (reserved) return minOf(timeoutMs, 1000L)
    val idleWait = (timeoutMs - (nowMs - lastUseMs)).coerceAtLeast(0L)
    // Host tools may need a native TOOL reply in the same Conversation. Suppress
    // only the shortened background grace, never the configured idle deadline.
    if (activeToolContinuation) return idleWait
    val backgroundWait = backgroundSinceMs?.let {
        (BACKGROUND_IDLE_RELEASE_GRACE_MS - (nowMs - it)).coerceAtLeast(0L)
    } ?: Long.MAX_VALUE
    return minOf(idleWait, backgroundWait)
}

private fun idleReleaseReason(lastUseMs: Long, nowMs: Long, timeoutMs: Long): String =
    if (nowMs - lastUseMs >= timeoutMs) "timeout" else "background"
