package me.rerere.ai.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.sum
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.RemoteMcpApprovalPolicy
import me.rerere.ai.ui.remoteMcpApprovalRequest
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.finishReasoning
import me.rerere.ai.util.json
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.TimeMark
import kotlin.time.TimeSource

// 输出为空的工具会被当成没执行过，之后每一步都会再执行一次，所以换成占位文本
private const val EMPTY_TOOL_OUTPUT = "(no output)"

private class StreamChunkHandlingException(override val cause: Throwable) : RuntimeException(cause)

internal class AgentLoop(
    private val request: AgentRequest,
    private val hooks: AgentHooks,
    private val events: FlowCollector<AgentEvent>,
) {
    private val history: List<UIMessage>

    // 本轮的助手消息；新的一轮在第一次请求模型时才创建
    private var message: UIMessage?
    private val failureGuard = FailedToolCallGuard()
    private val denialGuard = DeniedToolCallGuard()
    private val completedCalls = mutableListOf<UIMessagePart.Tool>()
    private enum class BatchResult { Continue, RepeatedFailure, RepeatedSuccess, Denied, RepeatedDenial }

    init {
        val last = request.messages.lastOrNull()
        if (last?.role == MessageRole.ASSISTANT) {
            history = request.messages.dropLast(1)
            message = last
        } else {
            history = request.messages
            message = null
        }
        // Reconstruct this real user turn only, including saved steps before a compression checkpoint.
        val lastUser = request.messages.indexOfLast { it.role == MessageRole.USER && !it.isContextCheckpoint && !it.isSynthetic }
        val turnCalls = request.messages.drop(lastUser + 1).filter { it.role == MessageRole.ASSISTANT }
            .flatMap { it.getTools() }
        turnCalls.forEach(denialGuard::record)
        turnCalls.filter { it.isExecuted }.forEach {
            completedCalls += it
            failureGuard.record(it, it.output)
        }
    }

    suspend fun run() {
        var steps = 0
        while (true) {
            val current = message
            var toolsExecuted = false
            if (current != null && current.getTools().any { !it.isExecuted }) {
                val pending = requestApprovals(current)
                if (pending.isNotEmpty()) return finish(AgentFinishReason.AwaitingApproval(pending))
                when (executeTools()) {
                    BatchResult.RepeatedFailure -> {
                        val final = checkNotNull(message)
                        update(final.copy(parts = final.parts + UIMessagePart.Text(hooks.repeatedToolFailureMessage()), finishedAt = now()))
                        return finish(AgentFinishReason.RepeatedToolFailure)
                    }
                    BatchResult.RepeatedSuccess -> {
                        val final = checkNotNull(message)
                        update(final.copy(parts = final.parts + UIMessagePart.Text(hooks.repeatedToolSuccessMessage()), finishedAt = now()))
                        return finish(AgentFinishReason.Completed)
                    }
                    BatchResult.Denied -> {
                        val final = checkNotNull(message)
                        update(final.copy(parts = final.parts + UIMessagePart.Text(hooks.toolDeniedMessage()), finishedAt = now()))
                        return finish(AgentFinishReason.Completed)
                    }
                    BatchResult.RepeatedDenial -> {
                        val final = checkNotNull(message)
                        update(final.copy(parts = final.parts + UIMessagePart.Text(hooks.repeatedToolDenialMessage()), finishedAt = now()))
                        return finish(AgentFinishReason.Completed)
                    }
                    BatchResult.Continue -> Unit
                }
                toolsExecuted = true
            } else if (current != null && steps > 0) {
                return finish(AgentFinishReason.Completed)
            }
            if (steps >= (request.maxSteps - request.initialSteps).coerceAtLeast(0)) {
                return finish(AgentFinishReason.StepLimitReached)
            }
            // 只在刚执行完工具时问：接着一条已经执行完的消息继续时不问，否则暂停之后再运行又会立刻暂停
            if (toolsExecuted && !checkNotNull(message).hasTrailingRemoteApprovalDecision() && hooks.shouldPause(checkNotNull(message))) return finish(AgentFinishReason.Paused)
            generateStep()
            steps++
        }
    }

    // 新的工具调用按定义判断是否需要审批，需要的标为 Pending；返回仍在等待审批的调用
    private suspend fun requestApprovals(current: UIMessage): Set<String> {
        val updated = current.copy(
            parts = current.parts.map { part ->
                if (part is UIMessagePart.Tool && !part.isExecuted &&
                    part.approvalState == ToolApprovalState.Auto &&
                    !denialGuard.blocks(part) &&
                    failureGuard.blockedOutput(part) == null &&
                    (part.remoteMcpApprovalRequest != null || findTool(part.toolName)?.needsApproval?.invoke(part.inputAsJson()) == true)
                ) {
                    part.copy(approvalState = ToolApprovalState.Pending)
                } else {
                    part
                }
            }
        )
        if (updated != current) update(updated)
        return updated.getTools().filter { it.isPending }.mapTo(LinkedHashSet()) { it.toolCallId }
    }

    private suspend fun generateStep() {
        appendPendingParts()
        val current = message
        val step = hooks.prepareStep(if (current == null) history else history + current)
        val params = step.params.copy(tools = request.tools)
        // 只带着追加内容创建的消息还没有模型 id
        val base = current?.let { it.copy(modelId = it.modelId ?: params.model.id) } ?: UIMessage(
            role = MessageRole.ASSISTANT,
            parts = emptyList(),
            modelId = params.model.id,
        )
        val generated = if (request.stream) {
            stream(step.messages, params, base)
        } else {
            generate(step.messages, params, base)
        }
        update(hooks.finishStep(generated, newPartsFrom = base.parts.size).copy(finishedAt = now()))
    }

    // 续写普通回复时最后一个 part 不是执行完的工具或通知，这时追加会把续写变成新的一轮
    private suspend fun appendPendingParts() {
        val current = message
        if (current?.hasTrailingRemoteApprovalDecision() == true) return
        if (current != null && !current.parts.lastOrNull().isModelsTurn()) return
        val parts = hooks.pendingParts()
        if (parts.isEmpty()) return
        val base = current ?: UIMessage(role = MessageRole.ASSISTANT, parts = emptyList())
        update(base.copy(parts = base.parts + parts))
    }

    private suspend fun stream(
        messages: List<UIMessage>,
        params: TextGenerationParams,
        base: UIMessage,
    ): UIMessage {
        // 多轮工具调用共用同一条助手消息，消息上已有的 usage 和耗时来自之前的步骤。
        // 本步从清空的统计开始（merge 只适合同一次请求内的快照），再与之前的步骤累加。
        val stepStart = base.copy(usage = null, generationTimeMs = null, finishReason = null, contextTokenCount = null, contextHistoryTrimmed = false, contextCapacityTokens = null, unavailableToolNames = emptyList(), requestedToolCount = null, declaredToolCount = null)
        return try {
            withRetry(retryFor(params), onRetry = { events.emit(AgentEvent.Retrying(it)) }) {
                // 每次重试都从本步开始时的消息重新合并，不会把重试的响应接在已经展示的半截回复后面；
                // 各次尝试共用同一个消息 id，调用方直接覆盖即可。
                val handler = StreamChunkHandler(params.model)
                var attempt = stepStart
                var firstChunk: TimeMark? = null
                request.provider.streamText(request.providerSetting, messages, params).collect { chunk ->
                    try {
                        val mark = firstChunk ?: TimeSource.Monotonic.markNow().also { firstChunk = it }
                        attempt = handler.handle(listOf(attempt), chunk).single()
                        preview(attempt.withStepStats(base, mark.elapsedNow()), newPartsFrom = base.parts.size)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        // 合并失败或下游处理失败都不是网络故障，不能重放模型请求
                        throw StreamChunkHandlingException(e)
                    }
                }
                attempt.withStepStats(base, firstChunk?.elapsedNow() ?: Duration.ZERO)
            }
        } catch (e: StreamChunkHandlingException) {
            throw e.cause
        }
    }

    private suspend fun generate(
        messages: List<UIMessage>,
        params: TextGenerationParams,
        base: UIMessage,
    ): UIMessage {
        // 非流式拿不到首 token 时间，只能统计最后一次尝试的整个请求耗时
        var requestMark = TimeSource.Monotonic.markNow()
        val result = withRetry(retryFor(params), onRetry = { events.emit(AgentEvent.Retrying(it)) }) {
            requestMark = TimeSource.Monotonic.markNow()
            request.provider.generateText(request.providerSetting, messages, params)
        }
        val requestTime = requestMark.elapsedNow()
        // 和流式一样只追加 part，不并进之前步骤的文本或推理里，否则 newPartsFrom 之后就不全是这一步的内容了。
        // 一次请求只有一份 usage；没有返回时保持为空，累加时沿用之前步骤的统计
        val generated = base.copy(
            parts = base.parts + result.message.parts,
            annotations = result.message.annotations.ifEmpty { base.annotations },
            modelId = params.model.id,
            usage = result.usage,
            finishReason = result.finishReason ?: result.message.finishReason,
            contextTokenCount = result.message.contextTokenCount,
            contextHistoryTrimmed = result.message.contextHistoryTrimmed,
            contextCapacityTokens = result.message.contextCapacityTokens,
            unavailableToolNames = result.message.unavailableToolNames,
            requestedToolCount = result.message.requestedToolCount,
            declaredToolCount = result.message.declaredToolCount,
        ).finishReasoning().withStepStats(base, requestTime)
        preview(generated, newPartsFrom = base.parts.size)
        return generated
    }

    // 按调用顺序逐个执行，每执行完一个就更新一次，中途取消时已经执行的结果不会丢
    private suspend fun executeTools(): BatchResult {
        val tools = checkNotNull(message).getTools().filter { !it.isExecuted }
        var allBlocked = tools.isNotEmpty()
        var allReused = tools.isNotEmpty()
        var allDeniedBlocked = tools.isNotEmpty()
        var allLocallyDenied = tools.isNotEmpty()
        for (tool in tools) {
            val deniedRepeat = denialGuard.blocks(tool)
            if (!deniedRepeat) allDeniedBlocked = false
            if (tool.remoteMcpApprovalRequest != null ||
                (!deniedRepeat && tool.approvalState !is ToolApprovalState.Denied)
            ) {
                allLocallyDenied = false
            }
            val blocked = if (deniedRepeat) denialGuard.blockedOutput() else failureGuard.blockedOutput(tool)
            if (blocked == null) allBlocked = false
            val reused = if (blocked == null) reuseSuccessfulResult(tool) else null
            if (reused == null) allReused = false
            // Only real tool execution is timed. Reused/blocked calls still receive results.
            val runs = blocked == null && reused == null && tool.remoteMcpApprovalRequest == null &&
                (tool.approvalState == ToolApprovalState.Auto || tool.approvalState == ToolApprovalState.Approved)
            if (runs) updateTool(tool.toolCallId) { it.copy(startedAt = Clock.System.now(), finishedAt = null) }
            val output = blocked ?: reused ?: execute(tool)
            val state = if (deniedRepeat) ToolApprovalState.Denied(hooks.repeatedToolDenialMessage()) else tool.approvalState
            val completed = tool.copy(output = output, approvalState = state)
            denialGuard.record(completed)
            failureGuard.record(completed, output)
            completedCalls += completed
            updateTool(tool.toolCallId) {
                it.copy(output = output, approvalState = state, finishedAt = if (runs) Clock.System.now() else it.finishedAt)
            }
        }
        // Finish every distinct call in the batch before stopping. No global success
        // deduplication for other tools (repeated reads can be legitimate).
        return when {
            allDeniedBlocked -> BatchResult.RepeatedDenial
            // A denial-only local batch has no result requiring another model step.
            // Still persist every denial output for history; remote MCP decisions
            // must instead reach their original server.
            allLocallyDenied -> BatchResult.Denied
            allReused -> BatchResult.RepeatedSuccess
            allBlocked && failureGuard.shouldStop -> BatchResult.RepeatedFailure
            else -> BatchResult.Continue
        }
    }

    private fun reuseSuccessfulResult(tool: UIMessagePart.Tool): List<UIMessagePart>? {
        if (tool.remoteMcpApprovalRequest != null ||
            (tool.approvalState != ToolApprovalState.Auto && tool.approvalState != ToolApprovalState.Approved)
        ) return null
        val definition = findTool(tool.toolName) ?: return null
        val args = runCatching { json.parseToJsonElement(tool.input.ifBlank { "{}" }) }.getOrNull() ?: return null
        return hooks.reuseSuccessfulToolResult(definition, args, completedCalls).takeUnless { it.isNullOrEmpty() }
    }

    private suspend fun updateTool(toolCallId: String, transform: (UIMessagePart.Tool) -> UIMessagePart.Tool) {
        val current = checkNotNull(message)
        update(
            current.copy(
                parts = current.parts.map { part ->
                    if (part is UIMessagePart.Tool && part.toolCallId == toolCallId) transform(part) else part
                }
            )
        )
    }

    private fun retryFor(params: TextGenerationParams): RetryPolicy =
        if (request.providerSetting is ProviderSetting.LiteRtLocal ||
            params.remoteMcpTools.any { it.approvalPolicy != RemoteMcpApprovalPolicy.READ_ONLY }) RetryPolicy.NONE
        else request.retry

    private suspend fun execute(tool: UIMessagePart.Tool): List<UIMessagePart> {
        if (tool.remoteMcpApprovalRequest != null) {
            require((request.providerSetting as? ProviderSetting.OpenAI)?.useResponseApi == true) {
                "Remote MCP approval must be resumed with its original Responses API provider."
            }
            // This is a decision, not a phone-side invocation. The next Responses
            // request contains the approval response and the server performs the tool.
            return when (tool.approvalState) {
                ToolApprovalState.Approved -> listOf(UIMessagePart.Text("Approved; execution is delegated to the server."))
                is ToolApprovalState.Denied -> listOf(UIMessagePart.Text("Denied by user."))
                else -> error("Remote MCP call requires an explicit approval or denial")
            }
        }
        return when (val state = tool.approvalState) {
            is ToolApprovalState.Denied -> errorOutput(
                "Tool execution denied by user. Reason: ${state.reason.ifBlank { "No reason provided" }}. " +
                    "Do not retry this operation in this user turn. Use a different appropriate tool or reply."
            )

            is ToolApprovalState.Answered -> listOf(UIMessagePart.Text(state.answer))
            ToolApprovalState.Auto, ToolApprovalState.Approved -> runTool(tool)
            ToolApprovalState.Pending -> error("Tool ${tool.toolCallId} is still waiting for approval")
        }

    }

    private suspend fun runTool(tool: UIMessagePart.Tool): List<UIMessagePart> = try {
        val definition = findTool(tool.toolName) ?: error("Tool ${tool.toolName} not found")
        val args = runCatching { json.parseToJsonElement(tool.input.ifBlank { "{}" }) }
            .getOrElse { error("Invalid tool arguments JSON for ${tool.toolName}: ${it.message}") }
        definition.execute(args).ifEmpty { listOf(UIMessagePart.Text(EMPTY_TOOL_OUTPUT)) }
    } catch (e: CancellationException) {
        // 取消必须向上传播，否则停止生成会被误报为工具执行错误
        throw e
    } catch (e: Throwable) {
        errorOutput("[${e.javaClass.name}] ${e.message}\n${e.stackTraceToString()}")
    }

    private fun findTool(name: String) = request.tools.find { it.name == name }

    private suspend fun update(updated: UIMessage) {
        message = updated
        events.emit(AgentEvent.MessageUpdated(updated))
    }

    // 生成中途的内容只发给调用方，这一步结束前循环内部一直基于原始内容合并
    private suspend fun preview(generating: UIMessage, newPartsFrom: Int) {
        events.emit(AgentEvent.MessageUpdated(hooks.previewStep(generating, newPartsFrom)))
    }

    private suspend fun finish(reason: AgentFinishReason) {
        // Compression can leave a checkpoint as the last historical node.
        val finalMessage = message ?: history.lastOrNull { it.role == MessageRole.ASSISTANT }
            ?: UIMessage(role = MessageRole.ASSISTANT, parts = emptyList())
        events.emit(AgentEvent.Finished(finalMessage, reason))
    }
}

// Deliver a decided remote approval before context compression or background notices
// can split its trailing tool batch into a new user turn.
private fun UIMessage.hasTrailingRemoteApprovalDecision() =
    parts.asReversed().takeWhile { it is UIMessagePart.Tool }.any {
        it is UIMessagePart.Tool && it.remoteMcpApprovalRequest != null && it.isExecuted
    }

private fun UIMessagePart?.isModelsTurn() =
    (this is UIMessagePart.Tool && isExecuted) || this is UIMessagePart.Notice

private fun errorOutput(error: String): List<UIMessagePart> =
    listOf(UIMessagePart.Text(buildJsonObject { put("error", error) }.toString()))

// 把本步的 usage 和生成耗时累加到之前步骤的统计上；接收者只带本步的 usage
private fun UIMessage.withStepStats(stepBase: UIMessage, stepTime: Duration): UIMessage = copy(
    usage = stepBase.usage.sum(usage),
    generationTimeMs = (stepBase.generationTimeMs ?: 0L) + stepTime.inWholeMilliseconds,
    // 上下文占用只看最后一次请求，usage 是多步累计值；本步没返回 usage 时沿用之前步骤的
    lastUsage = usage ?: stepBase.lastUsage,
    contextHistoryTrimmed = contextHistoryTrimmed || stepBase.contextHistoryTrimmed,
    // Tool availability is a snapshot of the last generation, not cumulative usage.
    stepCount = (stepBase.stepCount ?: 0) + 1,
)

private fun now() = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault())
