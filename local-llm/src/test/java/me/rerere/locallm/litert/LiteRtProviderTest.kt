package me.rerere.locallm.litert

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-decision-function tests for [LiteRtProvider]'s image-forwarding gate.
 *
 * [decideImageForwarding] guards against a hard native crash. When a vision-capable model is
 * loaded but the device's GPU vision executor fails to initialise, [LiteRtRuntime.ensureLoaded]
 * falls back to a TEXT-ONLY engine (see [LiteRtRuntime.LoadOutcome.visionEnabled] /
 * [LiteRtRuntime.LoadOutcome.visionFellBackToTextOnly]). Forwarding image bytes to an engine
 * that has no vision executor null-derefs inside `liblitertlm_jni.so` -> SIGSEGV. The gate
 * MUST therefore key off the ACTUAL post-load vision state, never the pre-load estimate (which
 * is still `true` at the moment of the doomed first load).
 */
class LiteRtProviderTest {
    @Test
    fun `LiteRT folds only the generated reminder into the adjacent real user turn`() {
        val tag = "<time_reminder>Current time: Monday, 10:00</time_reminder>"
        val reminder = UIMessage.user(tag).copy(isSynthetic = true)
        val question = UIMessage.user("问题").copy(knowledgeContext = "资料")
        val answer = UIMessage.assistant("回答")
        val next = UIMessage.user("继续")
        val later = reminder.copy(parts = listOf(UIMessagePart.Text(tag.replace("10:00", "12:00"))))
        val first = listOf(reminder, question).mergeLiteRtTimeReminders().single()
        assertEquals(question.copy(parts = listOf(UIMessagePart.Text(tag + "\n\n")) + question.parts), first)
        val history = listOf(reminder, question, answer)
        val prefix = history.mergeLiteRtTimeReminders()
        val appended = (history + later + next).mergeLiteRtTimeReminders()
        assertEquals(listOf(first, answer), prefix)
        assertEquals(prefix, appended.dropLast(1))
        assertEquals(next.id, appended.last().id)
        assertEquals(2, appended.last().parts.size)
        assertEquals(1, question.parts.size)

        for (unchanged in listOf(
            listOf(UIMessage.user(tag), question),
            listOf(reminder, answer, question),
            listOf(reminder, question.copy(isContextCheckpoint = true)),
            listOf(reminder, question.copy(isSynthetic = true)),
            listOf(UIMessage.user("notice").copy(isSynthetic = true), question),
        )) assertEquals(unchanged, unchanged.mergeLiteRtTimeReminders())
    }

    @Test
    fun `time reminder preserves a single warm append and counts toward input tokens`() {
        val tag = "<time_reminder>Current time: Monday, 12:00 (2 h since last message)</time_reminder>"
        val messages = listOf(UIMessage.user(tag).copy(isSynthetic = true), UIMessage.user("继续"))
        for (history in listOf(emptyList(), listOf(Turn(ROLE_USER, "问题"), Turn(ROLE_ASSISTANT, "回答")))) {
            fun warmCost(input: List<UIMessage>) = LiteRtRuntime.reusablePrewarmedInputTokens(
                true, history.map { it.signature },
                history + input.map { msg ->
                    Turn(ROLE_USER, msg.parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text })
                }, emptyList(),
            )
            assertNull(warmCost(messages))
            assertEquals(
                LiteRtTokenEstimator.incrementalInputTokens(tag + "\n\n继续"),
                warmCost(messages.mergeLiteRtTimeReminders()),
            )
        }
    }

    @Test
    fun `provider allows text prewarm with any combination of media backends`() {
        val messages = listOf(UIMessage.user("question"), UIMessage.assistant("answer"))
        val turns = listOf(Turn(ROLE_USER, "question"), Turn(ROLE_ASSISTANT, "answer"))
        for (vision in listOf(false, true)) for (audio in listOf(false, true)) {
            assertTrue(acceptsLiteRtInput(true, emptyList(), emptyList(), vision, audio))
            assertTrue(acceptsLiteRtInput(true, messages, turns, vision, audio))
            assertFalse(acceptsLiteRtInput(true, messages, emptyList(), vision, audio))
            assertFalse(acceptsLiteRtInput(true, messages.take(1), turns.take(1), vision, audio))
            for (part in listOf(UIMessagePart.Image("file:///one.png"), UIMessagePart.Audio("file:///one.wav"))) {
                val mixed = listOf(messages.first().copy(parts = listOf(part)), messages.last())
                assertFalse(acceptsLiteRtInput(true, mixed, turns, vision, audio))
            }
        }
    }

    @Test
    fun `native context exhaustion is not lost when tools are present`() {
        assertEquals("max_tokens", liteRtFinishReason("max_tokens", 0))
        assertEquals("max_tokens", liteRtFinishReason("max_tokens", 2))
        assertEquals("tool_calls", liteRtFinishReason("stop", 2))
        assertEquals("stop", liteRtFinishReason(null, 0))
        assertEquals("future_reason", liteRtFinishReason("future_reason", 0))
    }


    @Test
    fun `OFF disables native thinking without modifying tool availability`() {
        val config = liteRtThinkingConfig(ReasoningLevel.OFF)!!
        assertFalse(config.enableThinking)
        assertEquals(0, config.thinkingTokenBudget)
    }

    @Test
    fun `AUTO inherits model thinking defaults`() {
        assertNull(liteRtThinkingConfig(ReasoningLevel.AUTO))
    }

    @Test
    fun `explicit reasoning levels use RikkaHub native token budgets`() {
        for (level in listOf(ReasoningLevel.LOW, ReasoningLevel.MEDIUM,
            ReasoningLevel.HIGH, ReasoningLevel.XHIGH, ReasoningLevel.MAX)) {
            val config = liteRtThinkingConfig(level)!!
            assertTrue(config.enableThinking)
            assertEquals(level.budgetTokens, config.thinkingTokenBudget)
        }
    }

    @Test
    fun `forwards images when vision is live post-load`() {
        val d = decideImageForwarding(
            modelImageCapable = true,
            visionEnabledPostLoad = true,
            userSentImages = true,
        )
        assertTrue("vision live -> forward", d.forwardImages)
        assertFalse("nothing dropped when we forward", d.noteImagesDropped)
    }

    @Test
    fun `does NOT forward images when vision fell back to text-only (the crash case)`() {
        // Vision-capable model, but the GPU vision executor failed and the engine loaded
        // text-only. Forwarding here is the SIGSEGV. Drop the images, and flag a user note.
        val d = decideImageForwarding(
            modelImageCapable = true,
            visionEnabledPostLoad = false,
            userSentImages = true,
        )
        assertFalse("vision not live -> never forward", d.forwardImages)
        assertTrue("user attached images that were dropped -> note them", d.noteImagesDropped)
    }

    @Test
    fun `no note when vision fell back but the user attached no images`() {
        val d = decideImageForwarding(
            modelImageCapable = true,
            visionEnabledPostLoad = false,
            userSentImages = false,
        )
        assertFalse(d.forwardImages)
        assertFalse("nothing to note when no images were attached", d.noteImagesDropped)
    }

    @Test
    fun `text-only model with a stray image attachment drops silently (no note)`() {
        // The user picked a model that never supported vision. Preserve the prior silent-drop
        // behaviour: no "vision unavailable on this device" note, because the device's vision
        // capability was never the issue here.
        val d = decideImageForwarding(
            modelImageCapable = false,
            visionEnabledPostLoad = false,
            userSentImages = true,
        )
        assertFalse(d.forwardImages)
        assertFalse("text-only model is not a device-vision failure", d.noteImagesDropped)
    }

    @Test
    fun `no images with vision live is a no-op`() {
        val d = decideImageForwarding(
            modelImageCapable = true,
            visionEnabledPostLoad = true,
            userSentImages = false,
        )
        assertTrue(d.forwardImages)
        assertFalse(d.noteImagesDropped)
    }
}

/**
 * Budget tests for the native tool declarations.
 *
 * Tool declarations are prompt text: the chat template renders each one ahead of the
 * conversation. They were the one part of the prefill with no cap, so an assistant with a
 * large enabled tool set pushed tens of thousands of characters of JSON schema into a model
 * whose whole context is a few thousand tokens. The engine does not bounds-check that: it
 * faults inside the native executor rather than returning a context-overflow error.
 */
class LiteRtToolDeclarationBudgetTest {

    @Test
    fun `input budget grows with actual Engine context`() {
        assertTrue(LiteRtProvider.promptTokenBudget(8192) > LiteRtProvider.promptTokenBudget(4096))
        assertTrue(LiteRtProvider.promptTokenBudget(16384) > LiteRtProvider.promptTokenBudget(8192))
    }

    @Test
    fun `small 1280-token models reserve space for dialogue rather than tool schemas`() {
        assertEquals(0, LiteRtProvider.toolDeclarationTokenBudget(1280, 250))
        assertTrue(LiteRtProvider.historyTokenBudget(1280, 250, 0) > 0)
    }

    @Test
    fun `default threshold still blocks native tools at 1280 tokens`() {
        assertEquals(0, LiteRtProvider.toolDeclarationTokenBudget(1280, 250, 25, 1280))
        assertTrue(LiteRtProvider.toolDeclarationTokenBudget(1281, 250, 25, 1280) > 0)
    }

    @Test
    fun `zero threshold allows tools when declaration budget has space`() {
        val budget = LiteRtProvider.toolDeclarationTokenBudget(1280, 250, 25, 0)
        assertEquals(307, budget)
        assertEquals(0, LiteRtProvider.toolDeclarationTokenBudget(1280, 1000, 25, 0))
    }

    @Test
    fun `custom threshold suppresses tools even above former 1280 cutoff`() {
        assertEquals(0, LiteRtProvider.toolDeclarationTokenBudget(2048, 250, 25, 2048))
        assertTrue(LiteRtProvider.toolDeclarationTokenBudget(2049, 250, 25, 2048) > 0)
    }

    @Test
    fun `text estimation rounds up without overflowing`() {
        assertEquals(0, LiteRtTokenEstimator.estimateTextTokens(0))
        assertEquals(1, LiteRtTokenEstimator.estimateTextTokens(1))
        assertEquals(2, LiteRtTokenEstimator.estimateTextTokens(3))
        assertEquals(82, LiteRtTokenEstimator.estimateTextTokens(164))
        assertEquals(Int.MAX_VALUE, LiteRtTokenEstimator.estimateTextTokens(Long.MAX_VALUE))
    }

    @Test
    fun `compact ASCII built-in tools use a 3 byte estimate with unchanged framing`() {
        val json = "a".repeat(100)
        for (name in listOf("search_web", "scrape_web", "get_time_info", "eval_javascript",
            "ask_user", "chart_display", "calendar", "task")) {
            assertEquals(58, LiteRtTokenEstimator.estimateToolTokens(name, json))
        }
        assertEquals(26, LiteRtTokenEstimator.estimateToolTokens("task", "abcdef"))
        assertEquals(25, LiteRtTokenEstimator.estimateToolTokens("task", "a"))
    }

    @Test
    fun `unknown tools remain conservative and mixed built in declarations round once`() {
        assertEquals(74, LiteRtTokenEstimator.estimateToolTokens("custom_mcp", "a".repeat(100)))
        assertEquals(26, LiteRtTokenEstimator.estimateToolTokens("task", "a中"))
        assertEquals(26, LiteRtTokenEstimator.estimateToolTokens("task", "😀"))
        assertEquals(27, LiteRtTokenEstimator.estimateToolTokens("task", "abc中"))
        assertEquals(59, LiteRtTokenEstimator.estimateToolTokens("task", "a".repeat(100) + "中"))
        assertEquals(76, LiteRtTokenEstimator.estimateToolTokens("custom_mcp", "a".repeat(100) + "中"))
    }

    @Test
    fun `tool estimate uses same accounting for selection history and output`() {
        val tools = LiteRtTokenEstimator.estimateToolTokens("calendar", "a".repeat(1000)) +
            LiteRtTokenEstimator.estimateToolTokens("task", "a".repeat(800))
        assertEquals(649, tools)
        val system = 82
        val input = LiteRtProvider.promptTokenBudget(4096, 25)
        val history = LiteRtProvider.historyTokenBudget(4096, system, tools, 25)
        assertEquals(input, system + tools + history)
        assertTrue(tools <= LiteRtProvider.toolDeclarationTokenBudget(4096, system, 25, 1024, 50))
        assertEquals(3269, LiteRtProvider.outputTokenLimit(4096, system + tools, 4096))
    }

    @Test
    fun `tool budget share defaults to half and can be adjusted`() {
        val input = LiteRtProvider.promptTokenBudget(4096, 25)
        val system = 82
        assertEquals(2976, input)
        assertEquals(1447, LiteRtProvider.toolDeclarationTokenBudget(4096, system, 25, 1024))
        for ((percent, expected) in listOf(10 to 289, 50 to 1447, 70 to 2025, 90 to 2604)) {
            val tools = LiteRtProvider.toolDeclarationTokenBudget(4096, system, 25, 1024, percent)
            assertEquals(expected, tools)
            val history = LiteRtProvider.historyTokenBudget(4096, system, tools, 25)
            assertEquals(input, system + tools + history)
            assertTrue(history >= (input - system) / 10)
        }
        assertEquals(0, LiteRtProvider.toolDeclarationTokenBudget(1024, system, 25, 1024, 90))
        assertEquals(0, LiteRtProvider.toolDeclarationTokenBudget(4096, input, 25, 1024, 90))
    }

    @Test
    fun `unused tool allocation is available for dialogue`() {
        val actualTools = 1136
        assertEquals(1758, LiteRtProvider.historyTokenBudget(4096, 82, actualTools, 25))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `tool budget share above safe range is rejected`() {
        LiteRtProvider.toolDeclarationTokenBudget(4096, 82, toolBudgetPercent = 91)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `tool budget share below safe range is rejected`() {
        LiteRtProvider.toolDeclarationTokenBudget(4096, 82, toolBudgetPercent = 9)
    }

    @Test
    fun `tool and history budgets stay within current Engine allocation`() {
        val budget = LiteRtProvider.promptTokenBudget(8192)
        val system = 390
        val tool = LiteRtProvider.toolDeclarationTokenBudget(8192, system)
        val history = LiteRtProvider.historyTokenBudget(8192, system, tool)
        assertEquals(budget, system + tool + history)
        assertTrue(history > 1500)
    }

    @Test
    fun `enabled tools reduce allowed history without a fixed 3000-character cap`() {
        val freeHistory = LiteRtProvider.historyTokenBudget(16384, 250, 0)
        val withTools = LiteRtProvider.historyTokenBudget(16384, 250, 2000)
        assertTrue(freeHistory > 3000)
        assertEquals(freeHistory - 2000, withTools)
    }
}

/**
 * The prompt has to be budgeted against the context the ENGINE was configured with, never
 * against the ceiling the model file could theoretically hold. Those are different numbers
 * whenever the catalog allocates less than the file supports, and budgeting against the
 * ceiling let a 32768-token budget build a prompt for an engine holding 4096: on
 * gemma-4-E2B the whole enabled tool set was declared, 31067 chars of it, and the engine
 * rejected the prefill at 7868 tokens.
 */
class LiteRtEngineContextTokensTest {

    @Test
    fun `automatic capacity uses known ceiling but unknown capacity stays conservative`() {
        val config = LiteRtModelDefaults.forModelFile("unknown.litertlm")
        assertEquals(8192, LiteRtProvider.configuredContextTokens(config, 8192, null))
        assertEquals(2048, LiteRtProvider.configuredContextTokens(config, 8192, 2048))
        assertEquals(4096, LiteRtProvider.configuredContextTokens(config, null, 32768))
        assertEquals(32768, LiteRtProvider.configuredContextTokens(config, 65536, null))
    }

    @Test
    fun `dynamic allocation honors explicit override and otherwise uses SDK default`() {
        val config = LiteRtModelDefaults.forModelFile("gemma-4-E2B-it.litertlm")
        val ceiling = LiteRtModelFile.selectContextCeiling(4096, true, null, null, config.maxContextLength)
        val defaultTokens = LiteRtModelFile.selectDefaultContextTokens(4096, true, ceiling)
        assertEquals(4096, LiteRtProvider.configuredContextTokens(config, ceiling, null, defaultTokens))
        assertEquals(8192, LiteRtProvider.configuredContextTokens(config, ceiling, 8192, defaultTokens))
        assertEquals(2048, LiteRtProvider.configuredContextTokens(config, ceiling, 2048, defaultTokens))
        assertEquals(32768, LiteRtProvider.configuredContextTokens(config, ceiling, 65536, defaultTokens))
        val staticCeiling = LiteRtModelFile.selectContextCeiling(4096, false, null, null, 32768)
        assertEquals(4096, LiteRtProvider.configuredContextTokens(config, staticCeiling, 8192, 4096))
    }

    @Test
    fun `the allocation wins when the file ceiling is higher`() {
        // gemma-4-E2B: catalog allocates 4096, the file could hold 32768.
        assertEquals(4096, LiteRtProvider.engineContextTokens(4096, 32768))
    }

    @Test
    fun `the ceiling wins when the request is higher`() {
        // qwen3_0_6b_mixed_int4 declares 2048; asking for more faults the native executor.
        assertEquals(2048, LiteRtProvider.engineContextTokens(32000, 2048))
    }

    @Test
    fun `an unknown ceiling leaves the request untouched`() {
        assertEquals(4096, LiteRtProvider.engineContextTokens(4096, null))
    }

    @Test
    fun `the tool budget derived from the engine size never exceeds the engine`() {
        // The regression this guards: budget(ceiling) was handed to an engine sized at the
        // allocation, so the committed prefill could run past what the engine can hold.
        val engine = LiteRtProvider.engineContextTokens(4096, 32768)
        val systemTokens = 250
        val toolTokens = LiteRtProvider.toolDeclarationTokenBudget(engine, systemTokens)
        val historyTokens = LiteRtProvider.historyTokenBudget(engine, systemTokens, toolTokens)
        assertEquals(LiteRtProvider.promptTokenBudget(engine),
            systemTokens + toolTokens + historyTokens)
    }
}

/** The message cap is user-configurable, rather than always hard-coded to 500. */
class LiteRtSystemMessageLimitTest {
    @Test
    fun `500-character default truncates a longer system message`() {
        val text = "a".repeat(700)
        val result = truncateLocalSystemText(text, 500)
        assertTrue(result.startsWith("a".repeat(500)))
        assertTrue(result.contains("truncated for local model context"))
    }

    @Test
    fun `larger user limit retains the same system message intact`() {
        val text = "a".repeat(700)
        assertEquals(text, truncateLocalSystemText(text, 1000))
    }

    @Test
    fun `short system message is unchanged`() {
        assertEquals("你好", truncateLocalSystemText("你好", 500))
    }
}

/** Verify the configured output reserve is applied to system, tool and history budgets. */
class LiteRtResponseReserveBudgetTest {
    @Test
    fun `explicit output maximum fits estimated remaining context`() {
        assertEquals(3000, LiteRtProvider.outputTokenLimit(4096, 1000, 4096))
        assertEquals(256, LiteRtProvider.outputTokenLimit(4096, 1000, 256))
        assertEquals(null, LiteRtProvider.outputTokenLimit(4096, 1000, null))
        assertEquals("litert-request", localToolBatchId("litert-request-tool-0"))
        assertEquals(null, localToolBatchId("external-id"))
    }


    @Test
    fun `25 percent preserves the previous 1280-token default`() {
        assertEquals(864, LiteRtProvider.promptTokenBudget(1280, 25))
        assertEquals(LiteRtProvider.promptTokenBudget(1280), LiteRtProvider.promptTokenBudget(1280, 25))
    }

    @Test
    fun `larger reserve leaves less room for input and history`() {
        val defaultBudget = LiteRtProvider.promptTokenBudget(1280, 25)
        val largerReserve = LiteRtProvider.promptTokenBudget(1280, 40)
        assertEquals(672, largerReserve)
        assertTrue(largerReserve < defaultBudget)
        assertTrue(LiteRtProvider.historyTokenBudget(1280, 150, 0, 40) <
            LiteRtProvider.historyTokenBudget(1280, 150, 0, 25))
    }

    @Test
    fun `smaller reserve still protects minimum 256 output tokens`() {
        assertEquals(928, LiteRtProvider.promptTokenBudget(1280, 10))
        assertEquals(928, LiteRtProvider.promptTokenBudget(1280, 20))
    }

    @Test
    fun `tool budgets also honor the configured reserve`() {
        assertTrue(LiteRtProvider.toolDeclarationTokenBudget(4096, 150, 40) <
            LiteRtProvider.toolDeclarationTokenBudget(4096, 150, 25))
    }
}

/** History trimming must preserve USER-led boundaries, not orphan earlier assistant turns. */
class LiteRtHistoryTrimmingTest {
    @Test
    fun `drops a full old question and answer`() {
        val entries = listOf("U:first", "A:old", "U:second", "A:new", "U:third")
        assertEquals(
            listOf("U:second", "A:new", "U:third"),
            trimOldestConversationSegment(entries) { it.startsWith("U:") },
        )
    }

    @Test
    fun `keeps latest user even when time reminder is a separate user message`() {
        val entries = listOf("U:old", "A:old", "U:time reminder", "U:question")
        val once = trimOldestConversationSegment(entries) { it.startsWith("U:") }
        assertEquals(listOf("U:time reminder", "U:question"), once)
        assertEquals(
            listOf("U:question"),
            trimOldestConversationSegment(once) { it.startsWith("U:") },
        )
    }

    @Test
    fun `will not orphan an assistant when no later user exists`() {
        val entries = listOf("U:question", "A:tool-result")
        assertEquals(entries, trimOldestConversationSegment(entries) { it.startsWith("U:") })
    }
}

class LiteRtColdHistorySelectionTest {
    private data class Entry(val role: String, val text: String, val valid: Boolean = true)

    private val checkpoint = Entry("checkpoint", "summary")
    private val oldUser = Entry("user", "old question")
    private val badResult = Entry("assistant", "oversized essential tool JSON", valid = false)
    private val currentUser = Entry("user", "current question")

    private fun select(entries: List<Entry>, preferCompression: Boolean): List<Entry> =
        selectLocalColdHistory(
            messages = entries,
            isUser = { it.role == "user" },
            isCheckpoint = { it.role == "checkpoint" },
            preferCompression = preferCompression,
            fits = { candidate -> candidate.all { it.valid } },
        )

    @Test(expected = LocalContextCompressionRequiredException::class)
    fun `old unrepresentable result requests host compression before native inference`() {
        select(listOf(checkpoint, oldUser, badResult, currentUser), true)
    }

    @Test
    fun `failed or disabled compression trims whole invalid old segment but keeps summary and current input`() {
        assertEquals(listOf(checkpoint, currentUser),
            select(listOf(checkpoint, oldUser, badResult, currentUser), false))
    }

    @Test
    fun `current tool result is never silently trimmed or replaced`() {
        val current = listOf(checkpoint, currentUser, badResult)
        assertEquals(current, select(current, false))
        assertEquals(current, select(current, true))
    }

    @Test
    fun `valid history keeps all turns even with compression enabled`() {
        val entries = listOf(checkpoint, oldUser, Entry("assistant", "answer"), currentUser)
        assertEquals(entries, select(entries, true))
    }

    @Test
    fun `only budget exceptions become deferred failures`() {
        val failure = LocalContextBudgetException("too large")
        assertEquals(failure, captureLocalBudgetFailure<String> { throw failure }.exceptionOrNull())
        assertEquals("ok", captureLocalBudgetFailure { "ok" }.getOrThrow())
    }

    @Test(expected = IllegalStateException::class)
    fun `unexpected projection failures propagate immediately`() {
        captureLocalBudgetFailure<String> { error("unexpected") }
    }
}
