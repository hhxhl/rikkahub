package me.rerere.ai.provider.providers.google

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.util.json
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.common.http.stringOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.security.MessageDigest

/** Bounded, process-local checkpoints. Never store plaintext history or credentials here. */
internal class InteractionHistory(private val capacity: Int = 32) {
    private data class Checkpoint(
        val id: String,
        val signature: String,
        val prefix: List<String>,
        val pendingCalls: Set<String>,
    )
    private val checkpoints = LinkedHashMap<String, Checkpoint>(16, 0.75f, true)

    data class Attempt(
        val scope: String?,
        val fullBody: JsonObject,
        val body: JsonObject,
        val previousId: String? = null,
    ) {
        val continued: Boolean get() = previousId != null
    }

    @Synchronized
    fun prepare(scope: String?, body: JsonObject): Attempt {
        val input = body["input"] as? JsonArray ?: return Attempt(null, body, body)
        if (scope == null || input.isEmpty()) return Attempt(null, body, body)
        val full = JsonObject(body + ("store" to JsonPrimitive(true)))
        val previous = checkpoints[scope]
        val hashes = input.map(::interactionFingerprint)
        if (previous != null && previous.signature == signature(full) &&
            hashes.size > previous.prefix.size && hashes.take(previous.prefix.size) == previous.prefix
        ) {
            val delta = input.drop(previous.prefix.size)
            val steps = delta.mapNotNull { it.jsonObjectOrNull }
            // Pending function calls must be answered exactly once; a completed
            // response may be followed by a new user turn, never an orphan result.
            val valid = if (previous.pendingCalls.isEmpty()) {
                steps.size == delta.size && steps.firstOrNull()?.stringOrNull("type") == "user_input"
            } else {
                val results = steps.mapNotNull { step ->
                    if (step.stringOrNull("type") == "function_result") step.stringOrNull("call_id") else null
                }
                results.size == delta.size && results.size == previous.pendingCalls.size &&
                    results.toSet() == previous.pendingCalls
            }
            if (valid) {
                return Attempt(scope, full, JsonObject(full + mapOf(
                    "previous_interaction_id" to JsonPrimitive(previous.id),
                    "input" to JsonArray(delta),
                )), previous.id)
            }
        }
        return Attempt(scope, full, full)
    }

    @Synchronized
    fun remember(attempt: Attempt, id: String, status: String?, output: List<JsonElement>) {
        val scope = attempt.scope ?: return
        if (id.isBlank() || output.isEmpty() || status !in setOf("completed", "requires_action")) return
        val input = attempt.fullBody["input"] as? JsonArray ?: return
        val calls = output.mapNotNull { step ->
            step.jsonObjectOrNull?.takeIf { it.stringOrNull("type") == "function_call" }
        }
        val pending = calls.mapNotNull { it.stringOrNull("id") }.toSet()
        if (status == "requires_action" && (pending.isEmpty() || pending.size != calls.size)) return
        if (status == "completed" && calls.isNotEmpty()) return
        checkpoints[scope] = Checkpoint(
            id, signature(attempt.fullBody), (input + output).map(::interactionFingerprint), pending,
        )
        while (checkpoints.size > capacity.coerceAtLeast(1)) checkpoints.remove(checkpoints.keys.first())
    }

    @Synchronized
    fun invalidate(attempt: Attempt) {
        val scope = attempt.scope ?: return
        if (checkpoints[scope]?.id == attempt.previousId) checkpoints.remove(scope)
    }

    private fun signature(body: JsonObject): String = interactionFingerprint(
        JsonObject(body.filterKeys { it !in setOf("input", "stream", "store", "previous_interaction_id") })
    )
}

internal fun interactionHistoryScope(provider: ProviderSetting.Google, params: TextGenerationParams): String? {
    if (!provider.useInteractionsApi || !provider.serverManagedHistory) return null
    val session = params.sessionId?.takeIf { it.isNotBlank() } ?: return null
    if (params.customBody.any { it.key in setOf("input", "store", "previous_interaction_id", "model", "agent", "background", "continuation_token") }) return null
    val endpoint = provider.interactionsUrl().toHttpUrlOrNull()
    if (endpoint == null || !endpoint.isHttps || endpoint.username.isNotEmpty() || endpoint.password.isNotEmpty()) return null
    val credential = if (provider.vertexAI) {
        if (!provider.useServiceAccount || provider.location !in VERTEX_INTERACTIONS_LOCATIONS ||
            provider.projectId.isBlank() || provider.serviceAccountEmail.isBlank() || provider.privateKey.isBlank()) return null
        listOf(provider.projectId, provider.location, provider.serviceAccountEmail.trim(), provider.privateKey.trim())
    } else {
        val key = provider.apiKey.trim()
        if (key.isBlank() || key.contains(Regex("[\\s,]"))) return null
        listOf(key)
    }
    return hashInteraction(listOf(
        provider.id.toString(), endpoint.toString(), session, params.model.id.toString(),
        provider.customHeaders.toString(), params.customHeaders.toString(),
    ).plus(credential).joinToString("\u0000"))
}

// Object field ordering is not semantic; array order and scalar values are.
private fun canonicalInteraction(value: JsonElement): JsonElement = when (value) {
    is JsonObject -> JsonObject(value.toSortedMap().mapValues { canonicalInteraction(it.value) })
    is JsonArray -> JsonArray(value.map(::canonicalInteraction))
    else -> value
}
private fun interactionFingerprint(value: JsonElement): String = hashInteraction(canonicalInteraction(value).toString())
private fun hashInteraction(value: String): String =
    MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }

internal class PreviousInteractionMissing : IllegalStateException("Previous interaction is unavailable")

/** Only explicit missing/expired parent errors justify replay. Never retry a generic 4xx or a network failure. */
internal fun isPreviousInteractionMissing(status: Int?, raw: String?): Boolean {
    if (status !in setOf(400, 404) || raw.isNullOrBlank()) return false
    return runCatching {
        val error = json.parseToJsonElement(raw).jsonObjectOrNull?.get("error")?.jsonObjectOrNull ?: return false
        val code = error.stringOrNull("code")?.lowercase().orEmpty()
        val param = error.stringOrNull("param").orEmpty()
        val message = error.stringOrNull("message").orEmpty().lowercase()
        val missing = listOf("not found", "expired", "does not exist", "no longer available").any { it in message }
        code in setOf("previous_interaction_not_found", "previous_interaction_expired") ||
            (missing && (param == "previous_interaction_id" || "previous interaction" in message ||
                "previous_interaction_id" in message || (status == 404 && "interaction" in message)))
    }.getOrDefault(false)
}
