package me.rerere.locallm.litert

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.agent.AgentFinishReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-decision-function tests for [LiteRtRuntime] — the two companion-object helpers
 * are load-bearing on every model load but were untested in 22A. Closes that gap.
 *
 * `planTurns`: governs whether the warm Conversation's KV cache can be reused for the
 * next turn (Warm) or whether we must rebuild it cold. A wrong answer can never produce
 * incorrect output (the cold path is always correct), but it can either cost a missed
 * optimisation OR cost a correctness bug if the warm path is taken when it shouldn't.
 *
 * `isVisionExecutorError`: governs the vision-encoder text-only fallback path. A false
 * negative means the user sees a hard "engine could not load" instead of a working
 * text-only Gemma 4; a false positive would mis-route an unrelated load failure into
 * the text-only retry and waste an init attempt. Both cost user-visible failures.
 */
class LiteRtRuntimeTest {
    @Test
    fun `speculative config preserves OFF ON and makes adaptive explicit`() {
        assertEquals(com.google.ai.edge.litertlm.SpeculativeDecodingMode.OFF, me.rerere.locallm.nativeSpeculativeConfig(false, true).mode)
        assertEquals(com.google.ai.edge.litertlm.SpeculativeDecodingMode.ON, me.rerere.locallm.nativeSpeculativeConfig(true, false).mode)
        assertEquals(com.google.ai.edge.litertlm.SpeculativeDecodingMode.ADAPTIVE, me.rerere.locallm.nativeSpeculativeConfig(true, true).mode)
        assertFalse(me.rerere.locallm.LiteRtRuntimeSettings().adaptiveSpeculativeDecoding)
    }


    @Test
    fun `independent SDK tool chunks preserve all calls and unique ordered IDs`() {
        val first = runtimeToolChunk("turn", 0, listOf(com.google.ai.edge.litertlm.ToolCall("weather", mapOf("city" to "A"))))
        val second = runtimeToolChunk("turn", first.size, listOf(
            com.google.ai.edge.litertlm.ToolCall("weather", mapOf("city" to "B")),
            com.google.ai.edge.litertlm.ToolCall("calendar", emptyMap()),
        ))
        assertEquals(listOf("weather", "weather", "calendar"), (first + second).map { it.name })
        assertEquals(listOf("litert-turn-tool-0", "litert-turn-tool-1", "litert-turn-tool-2"), (first + second).map { it.id })
        assertEquals("B", Json.parseToJsonElement(second.first().argumentsJson).jsonObject["city"]?.jsonPrimitive?.content)
    }

    @Test
    fun `idle release waits for the newest activity or reserved request`() {
        assertEquals(1000L, idleReleaseWaitMs(0L, 60_000L, 60_000L, true))
        assertEquals(0L, idleReleaseWaitMs(0L, 61_000L, 60_000L, false))
        assertEquals(55_000L, idleReleaseWaitMs(55_000L, 60_000L, 60_000L, false))
        assertEquals(0L, idleReleaseWaitMs(55_000L, 115_000L, 60_000L, false))
    }

    @Test
    fun `hidden process releases idle model before cached app freeze`() {
        assertEquals(2_000L, idleReleaseWaitMs(0L, 1_000L, 30_000L, false, 1_000L))
        assertEquals(0L, idleReleaseWaitMs(0L, 3_000L, 30_000L, false, 1_000L))
        // Background grace must not extend the normal idle deadline.
        assertEquals(500L, idleReleaseWaitMs(0L, 29_500L, 30_000L, false, 29_500L))
        // A quick foreground return restores the original deadline.
        assertEquals(27_000L, idleReleaseWaitMs(0L, 3_000L, 30_000L, false))
    }

    @Test
    fun `background release preserves native reservation and disabled timer`() {
        assertEquals(1_000L, idleReleaseWaitMs(0L, 10_000L, 30_000L, true, 1_000L))
        // Once generation finishes, an already expired background grace allows release.
        assertEquals(0L, idleReleaseWaitMs(10_000L, 10_000L, 30_000L, false, 1_000L))
        assertEquals(Long.MAX_VALUE, idleReleaseWaitMs(0L, 30_000L, 0L, false, 1_000L))
    }

    @Test
    fun `only the active session with a pending tool batch can defer background release`() {
        assertTrue(shouldRetainToolContinuation("chat", true, setOf("chat")))
        assertFalse(shouldRetainToolContinuation("chat", true, emptySet()))
        assertFalse(shouldRetainToolContinuation("chat", true, setOf("other")))
        assertFalse(shouldRetainToolContinuation("chat", false, setOf("chat")))
        assertFalse(shouldRetainToolContinuation(null, true, setOf("chat")))
    }

    @Test
    fun `only a terminal exit of the last owning agent discards a pending batch`() {
        // A locally denied tool ends with Completed, with no follow-up SDK send.
        assertTrue(shouldDiscardToolBatch("chat", "chat", 0, AgentFinishReason.Completed))
        assertTrue(shouldDiscardToolBatch("chat", "chat", 0, AgentFinishReason.RepeatedToolFailure))
        assertTrue(shouldDiscardToolBatch("chat", "chat", 0, null))
        assertFalse(shouldDiscardToolBatch("chat", "chat", 0, AgentFinishReason.AwaitingApproval(setOf("call"))))
        assertFalse(shouldDiscardToolBatch("chat", "chat", 0, AgentFinishReason.Paused))
        assertFalse(shouldDiscardToolBatch("chat", "other", 0, AgentFinishReason.Completed))
        assertFalse(shouldDiscardToolBatch("chat", "chat", 1, AgentFinishReason.Completed))
    }

    @Test
    fun `active tool continuation defers background grace but not user idle timeout`() {
        // A background search completes within the configured retention window.
        assertEquals(25_000L, idleReleaseWaitMs(0L, 5_000L, 30_000L, false, 1_000L, true))
        // Foreground and background both honor the normal timeout.
        assertEquals(25_000L, idleReleaseWaitMs(0L, 5_000L, 30_000L, false, null, true))
        assertEquals(0L, idleReleaseWaitMs(0L, 30_000L, 30_000L, false, 1_000L, true))
        // Approval, completion, or cancellation ends the active agent scope.
        assertEquals(0L, idleReleaseWaitMs(0L, 5_000L, 30_000L, false, 1_000L, false))
        assertEquals(Long.MAX_VALUE, idleReleaseWaitMs(0L, 30_000L, 0L, false, 1_000L, true))
    }

    @Test
    fun `GPU IrModel defaults off and is gated by accelerator`() {
        assertFalse(me.rerere.locallm.LiteRtRuntimeSettings().gpuUseIrModel)
        assertFalse(LiteRtRuntime.effectiveGpuIrModel(false, "GPU"))
        assertTrue(LiteRtRuntime.effectiveGpuIrModel(true, "GPU"))
        assertFalse(LiteRtRuntime.effectiveGpuIrModel(true, "CPU"))
        assertFalse(LiteRtRuntime.effectiveGpuIrModel(true, "NPU"))
    }

    @Test
    fun `prewarm replays the whole completed history without a dummy user turn`() {
        val history = listOf(Turn(ROLE_USER, "question"), Turn(ROLE_ASSISTANT, "answer"))
        val restored = nativePrewarmHistory(history)!!
        assertEquals(2, restored.size)
        assertEquals(com.google.ai.edge.litertlm.Role.MODEL, restored.last().role)
        assertEquals(emptyList<com.google.ai.edge.litertlm.Message>(), nativePrewarmHistory(emptyList()))
        assertEquals(null, nativePrewarmHistory(history + Turn(ROLE_USER, "unfinished")))
    }

    @Test
    fun `a prewarmed text prefix accepts text but falls back for either media type`() {
        val history = listOf(Turn(ROLE_USER, "question"), Turn(ROLE_ASSISTANT, "answer"))
        val prefix = history.map { it.signature }
        val text = Turn(ROLE_USER, "next")
        val image = text.copy(images = listOf(me.rerere.ai.ui.UIMessagePart.Image("file:///one.png")))
        val audio = text.copy(audio = listOf(me.rerere.ai.ui.UIMessagePart.Audio("file:///one.wav")))
        fun append(turn: Turn) = LiteRtRuntime.reusablePrewarmedInputTokens(true, prefix, history + turn, emptyList())

        assertEquals(2, nativePrewarmHistory(history)?.size)
        assertTrue(append(text) != null)
        for (media in listOf(image, audio)) {
            assertEquals(null, append(media))
            assertEquals(null, nativePrewarmHistory(listOf(media, history.last())))
        }
    }

    @Test
    fun `prewarm skips media and incomplete tools`() {
        val user = Turn(ROLE_USER, "question")
        val attachment = user.copy(images = listOf(me.rerere.ai.ui.UIMessagePart.Image("file:///one.png")))
        val tool = NativeReplayPart.Tool("search", "{}", "result", batchId = "batch")
        assertEquals(null, nativePrewarmHistory(listOf(attachment, Turn(ROLE_ASSISTANT, "answer"))))
        assertEquals(null, nativePrewarmHistory(listOf(user, Turn(ROLE_ASSISTANT, "tool", listOf(tool)))))
        val complete = Turn(ROLE_ASSISTANT, "tool + answer", listOf(tool, NativeReplayPart.Text("answer")))
        assertEquals(com.google.ai.edge.litertlm.Role.MODEL, nativePrewarmHistory(listOf(user, complete))!!.last().role)
    }

    @Test
    fun `attachment identity is part of warm prefix and cold replay receives original attachment`() {
        val first = Turn(ROLE_USER, "picture", images = listOf(me.rerere.ai.ui.UIMessagePart.Image("file:///one.png")))
        val edited = first.copy(images = listOf(me.rerere.ai.ui.UIMessagePart.Image("file:///two.png")))
        assertTrue(first.signature != edited.signature)
        val seen = mutableListOf<Turn>()
        val history = LiteRtRuntime.nativeInitialHistory(listOf(first, Turn(ROLE_USER, "follow up"))) { turn ->
            seen += turn
            com.google.ai.edge.litertlm.Message.user(turn.rawText)
        }
        assertEquals(listOf(first), seen)
        assertEquals(1, history?.size)
    }

    @Test
    fun `Cold replay retains successive tool-only batch boundaries`() {
        val first = NativeReplayPart.Tool("first", "{}", "one", batchId = "batch-1")
        val second = NativeReplayPart.Tool("second", "{}", "two", batchId = "batch-2")
        val messages = nativeReplayHistory(listOf(Turn(ROLE_ASSISTANT, "tools", listOf(first, second))))!!
        assertEquals(4, messages.size)
        assertEquals("first", messages[0].toolCalls.single().name)
        assertEquals("second", messages[2].toolCalls.single().name)
        assertEquals(com.google.ai.edge.litertlm.Role.TOOL, messages[1].role)
        assertEquals(com.google.ai.edge.litertlm.Role.TOOL, messages[3].role)
    }

    @Test
    fun `bounded attachment reads reject oversized streams`() {
        assertEquals(4, java.io.ByteArrayInputStream(ByteArray(4)).readLiteRtBounded(4).size)
        assertTrue(runCatching {
            java.io.ByteArrayInputStream(ByteArray(5)).readLiteRtBounded(4)
        }.isFailure)
    }

    @Test
    fun `warm budgeting uses live KV and only the appended input`() {
        val history = listOf(Turn(ROLE_USER, "a".repeat(8000)), Turn(ROLE_ASSISTANT, "reply"),
            Turn(ROLE_USER, "你好"))
        val added = LiteRtRuntime.reusableInputTokens(history.dropLast(1).map { it.signature },
            null, null, history, emptyList())
        assertEquals(3, added)
        assertEquals(3497, LiteRtRuntime.remainingWarmTokens(4096, 500, added!!))
        assertEquals(null, LiteRtRuntime.remainingWarmTokens(4096, 0, added))
        assertEquals(null, LiteRtRuntime.remainingWarmTokens(4096, null, added))
        assertTrue(LiteRtRuntime.remainingWarmTokens(4096, 3900, added)!! < 1024)
    }

    @Test
    fun `verified prefilled prefix budgets only the newest user input`() {
        val history = listOf(Turn(ROLE_USER, "old"), Turn(ROLE_ASSISTANT, "reply"), Turn(ROLE_USER, "你好"))
        val prefix = history.dropLast(1).map { it.signature }
        assertEquals(3, LiteRtRuntime.reusablePrewarmedInputTokens(true, prefix, history, emptyList()))
        assertEquals(3, LiteRtRuntime.reusablePrewarmedInputTokens(true, emptyList(), history.takeLast(1), emptyList()))
        assertEquals(null, LiteRtRuntime.reusablePrewarmedInputTokens(false, prefix, history, emptyList()))
        assertEquals(null, LiteRtRuntime.reusablePrewarmedInputTokens(true, prefix,
            listOf(Turn(ROLE_USER, "edited"), history[1], history[2]), emptyList()))
        assertEquals(null, LiteRtRuntime.reusablePrewarmedInputTokens(true, prefix, history.dropLast(1), emptyList()))
        assertEquals(null, LiteRtRuntime.reusablePrewarmedInputTokens(true, prefix,
            history.dropLast(1) + history.last().copy(images = listOf(me.rerere.ai.ui.UIMessagePart.Image("file:///a.png"))), emptyList()))
        assertEquals(null, LiteRtRuntime.reusablePrewarmedInputTokens(true, prefix, history,
            listOf(RuntimeToolResult("id", "search_web", "{}", "result"))))
    }

    @Test
    fun `changed or unverified history cannot bypass cold budgeting`() {
        val history = listOf(Turn(ROLE_USER, "old"), Turn(ROLE_ASSISTANT, "reply"), Turn(ROLE_USER, "new"))
        val changed = listOf(Turn(ROLE_USER, "edited"), history[1], history[2])
        val prefix = history.dropLast(1).map { it.signature }
        assertEquals(null, LiteRtRuntime.reusableInputTokens(prefix, null, null, changed, emptyList()))
        assertEquals(null, LiteRtRuntime.reusableInputTokens(emptyList(), null, null, history, emptyList()))
        assertEquals(null, LiteRtRuntime.reusableInputTokens(prefix, null, null,
            history.dropLast(1) + history.last().copy(images = listOf(me.rerere.ai.ui.UIMessagePart.Image("file:///a.png"))),
            emptyList()))
    }

    @Test
    fun `exact native tool continuation budgets only its matched results`() {
        val user = Turn(ROLE_USER, "search")
        val assistant = Turn(ROLE_ASSISTANT, "tool result")
        val result = RuntimeToolResult("id", "search_web", "{}", "你好")
        val pending = PendingToolBatch(listOf(user.signature), listOf(RuntimeToolCall("id", "search_web", "{}")))
        assertEquals(LiteRtTokenEstimator.incrementalInputTokens("", listOf(result)),
            LiteRtRuntime.reusableInputTokens(emptyList(), null, pending, listOf(user, assistant), listOf(result)))
        assertEquals(null, LiteRtRuntime.reusableInputTokens(emptyList(), null, pending,
            listOf(user, assistant), listOf(result.copy(id = "other"))))
    }

    // ---- planTurns -----------------------------------------------------------------

    private val u1 = turnSignature(ROLE_USER, "hello")
    private val a1 = turnSignature(ROLE_ASSISTANT, "hi there")
    private val u2 = turnSignature(ROLE_USER, "what's up")
    private val a2 = turnSignature(ROLE_ASSISTANT, "not much")
    private val u3 = turnSignature(ROLE_USER, "tell me a joke")

    @Test
    fun `planTurns returns Cold when processed is empty (first turn ever)`() {
        val plan = LiteRtRuntime.planTurns(
            processed = emptyList(),
            historySignatures = listOf(u1),
            hasMedia = false,
        )
        assertEquals(TurnPlan.Cold, plan)
    }

    @Test
    fun `planTurns returns Cold when caller has media inputs`() {
        // Media kills the warm path because there's no way to attach per-call images onto
        // a prior turn in the KV cache.
        val plan = LiteRtRuntime.planTurns(
            processed = listOf(u1, a1),
            historySignatures = listOf(u1, a1, u2),
            hasMedia = true,
        )
        assertEquals(TurnPlan.Cold, plan)
    }

    @Test
    fun `planTurns returns Warm for a clean single-turn append on top of prior history`() {
        // The prior turn finished, the runtime recorded [u1, assistant_reply]; the caller
        // now wants to send [u1, assistant_reply, u2] — exactly one new turn appended.
        val plan = LiteRtRuntime.planTurns(
            processed = listOf(u1, a1),
            historySignatures = listOf(u1, a1, u2),
            hasMedia = false,
        )
        assertTrue("expected Warm got $plan", plan is TurnPlan.Warm)
        assertEquals(2, (plan as TurnPlan.Warm).sendFromIndex)
    }

    @Test
    fun `planTurns returns Cold when more than one turn was appended`() {
        // Two new turns at once (e.g. resumed conversation, batched input) — can't reuse.
        val plan = LiteRtRuntime.planTurns(
            processed = listOf(u1, a1),
            historySignatures = listOf(u1, a1, u2, a2, u3),
            hasMedia = false,
        )
        assertEquals(TurnPlan.Cold, plan)
    }

    @Test
    fun `planTurns returns Cold when an earlier turn was rewritten`() {
        // User edited turn u1 to u1'. The prefix no longer matches.
        val u1Edited = turnSignature(ROLE_USER, "hello there (edited)")
        val plan = LiteRtRuntime.planTurns(
            processed = listOf(u1, a1),
            historySignatures = listOf(u1Edited, a1, u2),
            hasMedia = false,
        )
        assertEquals(TurnPlan.Cold, plan)
    }

    @Test
    fun `planTurns returns Cold when caller history is shorter than processed (regenerate)`() {
        // User hit "regenerate" — history rolled back. Same prefix but fewer turns than
        // the runtime has consumed. Force cold so the new turn is generated from scratch.
        val plan = LiteRtRuntime.planTurns(
            processed = listOf(u1, a1, u2, a2),
            historySignatures = listOf(u1, a1, u2),
            hasMedia = false,
        )
        assertEquals(TurnPlan.Cold, plan)
    }

    @Test
    fun `planTurns returns Cold when caller history exactly equals processed (no new turn)`() {
        // Defensive: a caller that sends the same history without appending should not
        // trigger a "warm" path with sendFromIndex == processed.size, which would IndexError.
        val plan = LiteRtRuntime.planTurns(
            processed = listOf(u1, a1),
            historySignatures = listOf(u1, a1),
            hasMedia = false,
        )
        assertEquals(TurnPlan.Cold, plan)
    }

    @Test
    fun `turnSignature is stable for identical role and content`() {
        assertEquals(
            turnSignature(ROLE_USER, "hello"),
            turnSignature(ROLE_USER, "hello"),
        )
    }

    @Test
    fun `turnSignature differs when role differs`() {
        assertFalse(turnSignature(ROLE_USER, "hi") == turnSignature(ROLE_ASSISTANT, "hi"))
    }

    @Test
    fun `turnSignature rejects equal length Java hash collisions`() {
        assertEquals("Aa".hashCode(), "BB".hashCode())
        assertFalse(turnSignature(ROLE_USER, "Aa") == turnSignature(ROLE_USER, "BB"))
    }

    @Test
    fun `turnSignature differs when content differs`() {
        assertFalse(turnSignature(ROLE_USER, "a") == turnSignature(ROLE_USER, "b"))
    }

    @Test
    fun `first Cold turn can keep a pristine Conversation`() {
        assertFalse(LiteRtRuntime.shouldRecreateForCold(pristineConversation = true))
    }

    @Test
    fun `cancelled or previously used Conversation must be rebuilt on Cold`() {
        assertTrue(LiteRtRuntime.shouldRecreateForCold(pristineConversation = false))
    }

    @Test
    fun `a model switch must wait when ensureLoaded has not started streaming`() {
        assertTrue(LiteRtRuntime.shouldDeferModelSwitch(pendingStream = true, activeToolContinuation = false))
        assertFalse(LiteRtRuntime.shouldDeferModelSwitch(pendingStream = false, activeToolContinuation = false))
    }

    @Test
    fun `speculative model switch waits only for the matching live tool continuation`() {
        fun defer(pending: Boolean, active: Set<String>) = LiteRtRuntime.shouldDeferModelSwitch(
            pendingStream = false,
            activeToolContinuation = shouldRetainToolContinuation("chat", pending, active),
        )
        assertTrue(defer(true, setOf("chat")))
        assertFalse(defer(true, setOf("other")))
        assertFalse(defer(true, emptySet()))
        assertFalse(defer(false, setOf("chat")))
    }

    @Test
    fun `native Cold recovery preserves roles and excludes newest USER`() {
        val history = listOf(
            Turn(ROLE_USER, "hello"),
            Turn(ROLE_ASSISTANT, "hi"),
            Turn(ROLE_USER, "current question"),
        )
        val native = LiteRtRuntime.nativeInitialHistory(history)!!
        assertEquals(2, native.size)
        assertEquals(com.google.ai.edge.litertlm.Role.USER, native[0].role)
        assertEquals(com.google.ai.edge.litertlm.Role.MODEL, native[1].role)
        assertEquals("hello", native[0].toString())
        assertEquals("hi", native[1].toString())
    }

    @Test
    fun `tool continuation does not masquerade as a new USER`() {
        assertEquals(
            null,
            LiteRtRuntime.nativeInitialHistory(
                listOf(Turn(ROLE_USER, "find news"), Turn(ROLE_ASSISTANT, "<tool_result>ok</tool_result>")),
            ),
        )
    }

    // ---- Role-correct Cold replay ------------------------------------------------

    @Test
    fun `Cold user turn replays historical tool calls with MODEL and TOOL roles`() {
        val prior = Turn(
            ROLE_ASSISTANT,
            "<tool_call>...</tool_call><tool_result>...</tool_result>现在是14点。",
            listOf(
                NativeReplayPart.Tool("get_time_info", "{}", "14:00"),
                NativeReplayPart.Text("现在是14点。"),
            ),
        )
        val restored = LiteRtRuntime.nativeInitialHistory(
            listOf(Turn(ROLE_USER, "现在几点"), prior, Turn(ROLE_USER, "再查一次")),
        )!!
        assertEquals(4, restored.size)
        assertEquals(com.google.ai.edge.litertlm.Role.USER, restored[0].role)
        assertEquals(com.google.ai.edge.litertlm.Role.MODEL, restored[1].role)
        assertEquals("get_time_info", restored[1].toolCalls.single().name)
        assertEquals(com.google.ai.edge.litertlm.Role.TOOL, restored[2].role)
        assertEquals(com.google.ai.edge.litertlm.Role.MODEL, restored[3].role)
        assertEquals("现在是14点。", restored[3].toString())
    }

    @Test
    fun `Cold tool continuation rebuilds tool response without User text fallback`() {
        val pendingAssistant = Turn(
            ROLE_ASSISTANT,
            "<tool_call>...</tool_call><tool_result>...</tool_result>",
            listOf(
                NativeReplayPart.Tool(
                    "search_web", """{"query":"android","limit":2}""", "official page",
                ),
            ),
        )
        val (initial, input) = nativeColdToolContinuation(
            listOf(Turn(ROLE_USER, "查询 Android 版本"), pendingAssistant),
        )!!
        assertEquals(2, initial.size)
        assertEquals(com.google.ai.edge.litertlm.Role.USER, initial[0].role)
        assertEquals(com.google.ai.edge.litertlm.Role.MODEL, initial[1].role)
        val call = initial[1].toolCalls.single()
        assertEquals("search_web", call.name)
        assertEquals("android", call.arguments["query"])
        assertEquals(2L, call.arguments["limit"])
        assertEquals(com.google.ai.edge.litertlm.Role.TOOL, input.role)
        val tool = input.contents.contents.single() as com.google.ai.edge.litertlm.Content.ToolResponse
        assertEquals("search_web", tool.name)
        assertEquals("official page", tool.response)
    }

    @Test
    fun `prepared Cold TOOL prefix ends at the last MODEL batch and sends final TOOL separately`() {
        val history = listOf(
            Turn(ROLE_USER, "query"),
            Turn(ROLE_ASSISTANT, "tools", listOf(
                NativeReplayPart.Tool("search_web", """{"q":"android"}""", "first result", "batch1"),
                NativeReplayPart.Tool("calendar", "{}", "second result", "batch2"),
                NativeReplayPart.Tool("get_time_info", "{}", "third result", "batch2"),
            )),
        )
        val (initial, input) = prepareNativeColdToolReplay(history)!!
        assertEquals(listOf(
            com.google.ai.edge.litertlm.Role.USER,
            com.google.ai.edge.litertlm.Role.MODEL,
            com.google.ai.edge.litertlm.Role.TOOL,
            com.google.ai.edge.litertlm.Role.MODEL,
        ), initial.map { it.role })
        assertEquals(listOf("calendar", "get_time_info"), initial.last().toolCalls.map { it.name })
        assertEquals(com.google.ai.edge.litertlm.Role.TOOL, input.role)
        assertEquals(listOf("second result", "third result"), input.contents.contents.map {
            (it as com.google.ai.edge.litertlm.Content.ToolResponse).response
        })
    }

    @Test
    fun `prepared Cold TOOL replay matches only an unchanged pristine structured history`() {
        val first = Turn(ROLE_USER, "query")
        val call = NativeReplayPart.Tool("search_web", """{"q":"android"}""", "result", "batch")
        val last = Turn(ROLE_ASSISTANT, "tool", listOf(call))
        val history = listOf(first, last)
        val signatures = history.map { it.signature }
        fun matches(candidate: List<Turn>) = matchesPreparedColdToolReplay(
            signatures, candidate.map { it.signature }, true, false,
        )
        assertTrue(matches(history))
        assertFalse(matches(listOf(first.copy(rawText = "changed"), last)))
        for (changed in listOf(
            call.copy(name = "calendar"), call.copy(argumentsJson = "{}"),
            call.copy(output = "new result"), call.copy(batchId = "other"),
        )) {
            assertFalse(matches(listOf(first, last.copy(nativeParts = listOf(changed)))))
        }
        assertFalse(matchesPreparedColdToolReplay(signatures, signatures, false, false))
        assertFalse(matchesPreparedColdToolReplay(signatures, signatures, true, true))
        assertFalse(matchesPreparedColdToolReplay(null, signatures, true, false))
    }

    @Test
    fun `Cold TOOL preparation rejects missing results and historical media`() {
        val first = Turn(ROLE_USER, "query")
        val call = NativeReplayPart.Tool("search_web", "{}", "result")
        val last = Turn(ROLE_ASSISTANT, "tool", listOf(call))
        assertEquals(null, prepareNativeColdToolReplay(listOf(
            first.copy(images = listOf(me.rerere.ai.ui.UIMessagePart.Image("file:///one.png"))), last,
        )))
        assertEquals(null, prepareNativeColdToolReplay(listOf(first, last.copy(nativeParts = listOf(call.copy(output = null))))))
        assertEquals(null, prepareNativeColdToolReplay(listOf(first, last, Turn(ROLE_USER, "next"))))
    }

    @Test
    fun `Cold tool continuation never parses model's literal tool tags as executable tools`() {
        val raw = Turn(ROLE_ASSISTANT, "<tool_call>{\"name\":\"search_web\"}</tool_call>")
        assertEquals(null, nativeColdToolContinuation(listOf(Turn(ROLE_USER, "查询"), raw)))
    }

    @Test
    fun `Cold tool continuation rejects unfinished or missing tool output`() {
        val incomplete = Turn(
            ROLE_ASSISTANT,
            "tool pending",
            listOf(NativeReplayPart.Tool("search_web", "{}", null)),
        )
        assertEquals(null, nativeColdToolContinuation(listOf(Turn(ROLE_USER, "查询"), incomplete)))
    }

    @Test
    fun `tool match diagnostics do not log user content`() {
        val pending = PendingToolBatch(
            listOf(Turn(ROLE_USER, "secret").signature),
            listOf(RuntimeToolCall("call-1", "search_web", "{}")),
        )
        val history = listOf(Turn(ROLE_USER, "changed"), Turn(ROLE_ASSISTANT, "tool"))
        assertEquals(
            "history-prefix-changed-or-trimmed",
            nativeToolMatchFailureReason(pending, history, emptyList()),
        )
    }

    // ---- Native TOOL response continuation ---------------------------------------

    private val searchCall = RuntimeToolCall(
        id = "sdk-tool-search",
        name = "search_web",
        argumentsJson = """{"query":"Android 17"}""",
    )
    private val timeCall = RuntimeToolCall(
        id = "sdk-tool-time",
        name = "get_time_info",
        argumentsJson = "{}",
    )

    private val toolAnchor = listOf(Turn(ROLE_USER, "search and check the time"))
    private val toolStep = toolAnchor + Turn(ROLE_ASSISTANT, "<tool_call>...<tool_result>...")

    @Test
    fun `native results require exact pending ids but allow earlier completed tool steps`() {
        val batch = PendingToolBatch(toolAnchor.map { it.signature }, listOf(searchCall, timeCall))
        val earlier = RuntimeToolResult("previous-id", "search_web", "{}", "previous output")
        val time = RuntimeToolResult(timeCall.id, timeCall.name, "{}", "2026-11-16 05:02")
        val search = RuntimeToolResult(searchCall.id, searchCall.name, """{ "query" : "Android 17" }""", "official URL")
        assertEquals(listOf(search, time), matchNativeToolResults(batch, toolStep, listOf(earlier, time, search)))
    }

    @Test
    fun `native tool response uses SDK TOOL role and preserves output text`() {
        val results = listOf(RuntimeToolResult(searchCall.id, searchCall.name, searchCall.argumentsJson, "actual result"))
        val message = nativeToolResponseMessage(results)
        assertEquals(com.google.ai.edge.litertlm.Role.TOOL, message.role)
        val content = message.contents.contents.single() as com.google.ai.edge.litertlm.Content.ToolResponse
        assertEquals("search_web", content.name)
        assertEquals("actual result", content.response)
    }

    @Test
    fun `native results reject missing duplicate mismatched calls and changed history`() {
        val batch = PendingToolBatch(toolAnchor.map { it.signature }, listOf(searchCall, timeCall))
        val search = RuntimeToolResult(searchCall.id, searchCall.name, searchCall.argumentsJson, "search result")
        val time = RuntimeToolResult(timeCall.id, timeCall.name, "{}", "time result")
        assertEquals(null, matchNativeToolResults(batch, toolStep, listOf(search)))
        assertEquals(null, matchNativeToolResults(batch, toolStep, listOf(search, search, time)))
        assertEquals(null, matchNativeToolResults(batch, toolStep, listOf(search.copy(name = "scrape_web"), time)))
        assertEquals(null, matchNativeToolResults(batch, toolStep, listOf(search.copy(argumentsJson = "{}"), time)))
        assertEquals(null, matchNativeToolResults(batch, toolStep, listOf(search.copy(output = ""), time)))
        assertEquals(null, matchNativeToolResults(batch, listOf(Turn(ROLE_USER, "edited"), toolStep.last()), listOf(search, time)))
        assertEquals(null, matchNativeToolResults(batch, toolAnchor, listOf(search, time)))
        assertEquals(null, matchNativeToolResults(null, toolStep, listOf(search, time)))
    }

    // ---- Warm reuse after a native TOOL turn --------------------------------------

    private val toolPrefix = listOf(
        Turn(ROLE_USER, "你好"),
        Turn(ROLE_ASSISTANT, "你好！"),
        Turn(ROLE_USER, "现在几点？"),
    )
    private val assistantToolText =
        """<tool_call>{"name":"get_time_info","arguments":{}}</tool_call>""" +
        "\n<tool_result>{\"time\":\"06:16:00\"}</tool_result>"
    private val timePart = NativeReplayPart.Tool("get_time_info", "{}", """{"time":"06:16:00"}""", "batch")
    private val completedTimeTurn = CompletedNativeToolTurn(
        precedingTurns = toolPrefix,
        assistantBeforeFinalReply = Turn(ROLE_ASSISTANT, assistantToolText, listOf(timePart)),
        finalReply = "现在是 06:16。",
    )

    private val finalTimeAssistant = Turn(
        ROLE_ASSISTANT, assistantToolText + completedTimeTurn.finalReply,
        listOf(timePart, NativeReplayPart.Text("现在是 "), NativeReplayPart.Text("06:16。")),
    )

    @Test
    fun `identical rendered tool text cannot hide changed native parts`() {
        val reply = NativeReplayPart.Text(completedTimeTurn.finalReply)
        for (parts in listOf(
            listOf(NativeReplayPart.Text(finalTimeAssistant.rawText)),
            listOf(timePart.copy(batchId = "other"), reply),
            listOf(timePart.copy(argumentsJson = """{"extra":1}"""), reply),
            listOf(timePart.copy(output = "different"), reply),
            listOf(timePart.copy(name = "other"), reply),
            listOf(timePart, timePart, reply),
            listOf(timePart, NativeReplayPart.Text("edited")),
        )) {
            val changed = finalTimeAssistant.copy(nativeParts = parts)
            val history = toolPrefix + changed + Turn(ROLE_USER, "继续")
            assertEquals(null, reconciledToolTurnSignatures(completedTimeTurn, history))
            // Never fall back to an old processed list after failed reconciliation.
            assertEquals(null, LiteRtRuntime.reusableInputTokens(
                history.dropLast(1).map { it.signature }, completedTimeTurn, null, history, emptyList(),
            ))
        }
    }

    @Test
    fun `native TOOL completion can warm append when finalized host history matches exactly`() {
        val history = toolPrefix + listOf(
            finalTimeAssistant,
            Turn(ROLE_USER, "刚才聊了什么？"),
        )
        val processed = reconciledToolTurnSignatures(completedTimeTurn, history)
        assertEquals(history.dropLast(1).map { it.signature }, processed)
        val plan = LiteRtRuntime.planTurns(processed!!, history.map { it.signature }, hasMedia = false)
        assertTrue(plan is TurnPlan.Warm)
        assertEquals(history.lastIndex, (plan as TurnPlan.Warm).sendFromIndex)
    }

    @Test
    fun `native TOOL completion fails closed on edited or missing results and reply`() {
        val valid = toolPrefix + listOf(
            finalTimeAssistant,
            Turn(ROLE_USER, "继续"),
        )
        assertEquals(null, reconciledToolTurnSignatures(null, valid))
        assertEquals(null, reconciledToolTurnSignatures(completedTimeTurn, valid.dropLast(1)))
        assertEquals(null, reconciledToolTurnSignatures(completedTimeTurn, valid.dropLast(2) + Turn(ROLE_USER, "继续")))
        assertEquals(null, reconciledToolTurnSignatures(completedTimeTurn, valid.dropLast(2) + listOf(Turn(ROLE_ASSISTANT, "旧结果"), valid.last())))
        assertEquals(null, reconciledToolTurnSignatures(completedTimeTurn, valid.dropLast(2) + listOf(Turn(ROLE_ASSISTANT, assistantToolText), valid.last())))
        assertEquals(null, reconciledToolTurnSignatures(completedTimeTurn, valid.dropLast(2) + listOf(Turn(ROLE_ASSISTANT, assistantToolText + "已修改"), valid.last())))
        assertEquals(null, reconciledToolTurnSignatures(completedTimeTurn, listOf(Turn(ROLE_USER, "改过的问题")) + valid.drop(1)))
        assertEquals(null, reconciledToolTurnSignatures(completedTimeTurn, valid.dropLast(1) + Turn(ROLE_ASSISTANT, "多了一轮")))
        assertEquals(null, reconciledToolTurnSignatures(completedTimeTurn, valid.dropLast(1) + listOf(Turn(ROLE_ASSISTANT, "多了一轮"), valid.last())))
    }

    @Test
    fun `native TOOL completion refuses empty output and changed synthetic prefix`() {
        val valid = toolPrefix + listOf(
            finalTimeAssistant,
            Turn(ROLE_USER, "继续"),
        )
        assertEquals(null, reconciledToolTurnSignatures(completedTimeTurn.copy(finalReply = ""), valid))
        assertEquals(null, reconciledToolTurnSignatures(completedTimeTurn, valid.drop(1)))
    }

    // ---- isVisionExecutorError -----------------------------------------------------

    @Test
    fun `isVisionExecutorError matches the canonical SDK file path string`() {
        // The full native error text the SDK throws on the broken-vision device.
        val msg = "Failed to create engine: INTERNAL: ERROR: " +
            "[third_party/odml/litert_lm/runtime/executor/vision_litert_compiled_model_executor.cc:273]"
        assertTrue(LiteRtRuntime.isVisionExecutorError(msg))
    }

    @Test
    fun `isVisionExecutorError matches the truncated form`() {
        // Some SDK builds truncate the file path before `_compiled_model`. Match the
        // shorter `vision_litert` prefix too.
        val msg = "vision_litert error during init"
        assertTrue(LiteRtRuntime.isVisionExecutorError(msg))
    }

    @Test
    fun `isVisionExecutorError matches CreateSharedMemoryManager UNIMPLEMENTED (upstream root cause)`() {
        // The underlying OpenGL fallback stub from upstream LiteRT-LM #2292.
        val msg = "UNIMPLEMENTED: CreateSharedMemoryManager is not implemented."
        assertTrue(LiteRtRuntime.isVisionExecutorError(msg))
    }

    @Test
    fun `isVisionExecutorError matches gpu_backend_opengl source path`() {
        val msg = "third_party/odml/litert/ml_drift/delegate/gpu_backend_opengl.cc:169"
        assertTrue(LiteRtRuntime.isVisionExecutorError(msg))
    }

    @Test
    fun `isVisionExecutorError is case-insensitive`() {
        assertTrue(LiteRtRuntime.isVisionExecutorError("Vision_LiteRT_Compiled_Model_Executor blew up"))
        assertTrue(LiteRtRuntime.isVisionExecutorError("createSHAREDmemorymanager"))
    }

    @Test
    fun `isVisionExecutorError returns false for unrelated load failures`() {
        // Common false-positive candidates.
        val unrelated = listOf(
            "Invalid magic number while reading model file",
            "No KV cache inputs found",
            "FAILED_PRECONDITION: tokenizer section missing",
            "Input token ids are too long. Exceeding the maximum: 5000 >= 4096",
            "Status Code: 3. Message: tokenizer mismatch",
            "OutOfMemoryError",
        )
        for (msg in unrelated) {
            assertFalse(
                "isVisionExecutorError should not match: $msg",
                LiteRtRuntime.isVisionExecutorError(msg),
            )
        }
    }

    @Test
    fun `isVisionExecutorError handles empty input`() {
        assertFalse(LiteRtRuntime.isVisionExecutorError(""))
    }

    // ---- argumentsToJson -------------------------------------------------------------
    //
    // The SDK hands tool-call arguments back as plain Kotlin values. This is what turns
    // them into the `input` string on UIMessagePart.Tool, so the host parses a local
    // model's arguments through exactly the same path as a cloud provider's.

    @Test
    fun `argumentsToJson preserves primitive types rather than stringifying them`() {
        val json = Json.parseToJsonElement(
            LiteRtRuntime.argumentsToJson(
                mapOf("s" to "hi", "n" to 42, "d" to 1.5, "b" to true)
            )
        ).jsonObject
        assertEquals("hi", json["s"]!!.jsonPrimitive.content)
        assertEquals("42", json["n"]!!.jsonPrimitive.content)
        assertFalse("numbers must not be quoted", json["n"]!!.jsonPrimitive.isString)
        assertEquals("1.5", json["d"]!!.jsonPrimitive.content)
        assertEquals(true, json["b"]!!.jsonPrimitive.content.toBoolean())
    }

    @Test
    fun `argumentsToJson walks nested objects and arrays`() {
        val json = Json.parseToJsonElement(
            LiteRtRuntime.argumentsToJson(
                mapOf(
                    "outer" to mapOf("inner" to listOf(1, "two", null)),
                )
            )
        ).jsonObject
        val inner = json["outer"]!!.jsonObject["inner"]!!.jsonArray
        assertEquals(3, inner.size)
        assertEquals("1", inner[0].jsonPrimitive.content)
        assertEquals("two", inner[1].jsonPrimitive.content)
        assertTrue(inner[2] is kotlinx.serialization.json.JsonNull)
    }

    @Test
    fun `argumentsToJson emits an empty object for a tool called with no arguments`() {
        assertEquals("{}", LiteRtRuntime.argumentsToJson(emptyMap()))
    }

    @Test
    fun `argumentsToJson keeps an unrecognised leaf as a string instead of dropping the key`() {
        val json = Json.parseToJsonElement(
            LiteRtRuntime.argumentsToJson(mapOf("weird" to StringBuilder("xyz")))
        ).jsonObject
        assertEquals("xyz", json["weird"]!!.jsonPrimitive.content)
    }
}
