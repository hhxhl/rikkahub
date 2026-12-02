package me.rerere.ai.agent

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.remoteMcpApprovalRequest
import me.rerere.ai.util.json

/** Per-user-turn circuit breaker. Never infer failure from free-form tool output. */
internal class FailedToolCallGuard {
    private data class Key(val name: String, val args: JsonElement?, val invalidArgs: String?)
    private val failed = mutableMapOf<Key, JsonObject>()
    private var consecutiveBlocked = 0
    val shouldStop: Boolean get() = consecutiveBlocked >= 2

    private fun key(tool: UIMessagePart.Tool): Key {
        val raw = tool.input.ifBlank { "{}" }.trim()
        val parsed = runCatching { json.parseToJsonElement(raw) }.getOrNull()
        // JsonObject equality is structural, independent of key ordering or whitespace.
        return Key(tool.toolName, parsed, if (parsed == null) raw else null)
    }

    private fun eligible(tool: UIMessagePart.Tool) =
        tool.remoteMcpApprovalRequest == null &&
            (tool.approvalState == ToolApprovalState.Auto || tool.approvalState == ToolApprovalState.Approved)

    private fun explicitError(output: List<UIMessagePart>): JsonObject? {
        val text = (output.singleOrNull() as? UIMessagePart.Text)?.text ?: return null
        val value = runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return null
        if ((value["success"] as? JsonPrimitive)?.booleanOrNull == true) return null
        val error = value["error"] as? JsonPrimitive ?: return null
        return value.takeIf { error.isString && error.content.isNotBlank() }
    }

    fun blockedOutput(tool: UIMessagePart.Tool): List<UIMessagePart>? {
        if (!eligible(tool)) return null
        val original = failed[key(tool)] ?: return null
        return listOf(UIMessagePart.Text(buildJsonObject {
            original.forEach { (name, value) -> put(name, value) }
            put("client_repeat_blocked", true)
            put("retry_instruction", "Identical call already failed in this user turn. Do not repeat it; change arguments using valid candidates or ask the user.")
        }.toString()))
    }

    fun record(tool: UIMessagePart.Tool, output: List<UIMessagePart>) {
        val error = if (eligible(tool)) explicitError(output) else null
        if (error == null) {
            consecutiveBlocked = 0
            return
        }
        val k = key(tool)
        if ((error["client_repeat_blocked"] as? JsonPrimitive)?.booleanOrNull == true) {
            // The marker is produced by this client. Preserve the original structured error
            // across approval/compression resume without nesting or growing the result.
            failed.putIfAbsent(k, JsonObject(error.filterKeys { it != "client_repeat_blocked" && it != "retry_instruction" }))
            consecutiveBlocked++
        } else {
            failed.putIfAbsent(k, error)
            consecutiveBlocked = 0
        }
    }
}
