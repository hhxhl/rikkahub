package me.rerere.ai.agent

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.remoteMcpApprovalRequest

/**
 * Explicit user denial is an authorization decision, not an execution failure.
 * Scope is one real user turn. A multiplexed tool's action distinguishes reads
 * and other operations; changing the remaining arguments does not evade denial.
 * Already explicitly approved calls and remote MCP decisions keep their own
 * approval semantics.
 */
internal class DeniedToolCallGuard {
    private data class Operation(val name: String, val action: String?)
    private val denied = mutableSetOf<Operation>()

    private fun operation(tool: UIMessagePart.Tool): Operation {
        val action = ((tool.inputAsJson() as? JsonObject)?.get("action") as? JsonPrimitive)
            ?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
        return Operation(tool.toolName, action)
    }

    fun record(tool: UIMessagePart.Tool) {
        if (tool.remoteMcpApprovalRequest == null && tool.approvalState is ToolApprovalState.Denied &&
            tool.output != blockedOutput()
        ) {
            // A client-blocked retry is displayed as denied but is not a new
            // user decision. In particular, a malformed retry must not widen
            // a denial of one action to every action of the same tool.
            denied += operation(tool)
        }
    }

    fun blocks(tool: UIMessagePart.Tool): Boolean {
        if (tool.remoteMcpApprovalRequest != null || tool.approvalState != ToolApprovalState.Auto) return false
        val current = operation(tool)
        return denied.any { previous ->
            previous.name == current.name &&
                (previous.action == null || current.action == null || previous.action == current.action)
        }
    }

    fun blockedOutput(): List<UIMessagePart> = listOf(UIMessagePart.Text(buildJsonObject {
        put("error", "Tool execution denied by user.")
        put("client_denial_blocked", true)
        put("retry_instruction", "Do not retry this operation in this user turn. Use a different appropriate tool or reply.")
    }.toString()))
}
