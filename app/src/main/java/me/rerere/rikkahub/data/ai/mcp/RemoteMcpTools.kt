package me.rerere.rikkahub.data.ai.mcp

import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.RemoteMcpTool
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import kotlin.uuid.Uuid
import java.security.MessageDigest
import me.rerere.ai.provider.RemoteMcpApprovalPolicy

internal fun remoteMcpTools(
    servers: List<McpServerConfig>,
    selected: Set<Uuid>,
    provider: ProviderSetting,
    modelId: String,
): List<RemoteMcpTool> {
    val enabled = servers.filter {
        it.id in selected && it.commonOptions.enable &&
            it.commonOptions.executionMode == McpExecutionMode.SERVER
    }
    if (enabled.isEmpty()) return emptyList()
    // The selected model endpoint receives MCP credentials; never silently downgrade approval.
    val openAI = provider as? ProviderSetting.OpenAI
    val google = provider as? ProviderSetting.Google
    val useGoogleMcp = google?.let { it.useInteractionsApi && !it.vertexAI } == true
    require(openAI?.useResponseApi == true || useGoogleMcp) {
        "Server MCP requires a compatible Responses API or Gemini Interactions API."
    }
    val api = provider as ProviderSetting.ApiKey
    if (useGoogleMcp) {
        require(enabled.all { it is McpServerConfig.StreamableHTTPServer }) {
            "Gemini remote MCP requires Streamable HTTP, not SSE."
        }
        require(enabled.all { it.commonOptions.remoteApprovalPolicy == RemoteMcpApprovalPolicy.NO_APPROVAL }) {
            "Gemini remote MCP does not support read-only annotation filtering or write approval. Select No approval explicitly with a restricted token, or use client execution."
        }
    }
    require(api.baseUrl.toHttpUrlOrNull()?.let {
        it.isHttps && it.username.isEmpty() && it.password.isEmpty()
    } == true) {
        "Server MCP requires an HTTPS API endpoint without embedded credentials."
    }
    require(enabled.none { it.commonOptions.remoteApprovalPolicy != RemoteMcpApprovalPolicy.READ_ONLY } ||
        api.apiKey.trim().let { it.isNotBlank() && !it.contains(Regex("[\\s,]")) }) {
        "Remote MCP writes require a single API key."
    }
    val names = enabled.map { it.commonOptions.name }
    val labelPattern = if (useGoogleMcp) Regex("[A-Za-z0-9_]{1,64}") else Regex("[A-Za-z0-9_-]{1,64}")
    require(names.all { it.matches(labelPattern) } && names.distinct().size == names.size) {
        if (useGoogleMcp) "Gemini remote MCP requires unique labels without hyphens."
        else "Server MCP requires unique labels (letters, digits, underscores or hyphens)."
    }
    return enabled.map { server ->
        val url = server.serverUrl.toHttpUrlOrNull()
        require(url != null && url.isHttps && url.username.isEmpty() && url.password.isEmpty()) {
            "Server MCP requires an HTTPS server URL without embedded credentials."
        }
        val oauth = server.commonOptions.oauth?.takeIf { it.enabled }
        val headers = linkedMapOf<String, String>()
        var authorization: String? = null
        if (oauth != null) {
            require(server.commonOptions.headers.none { it.first.equals("Authorization", ignoreCase = true) }) {
                "MCP OAuth cannot be combined with a manual Authorization header."
            }
            authorization = requireHostedOAuthToken(server)
        }
        for ((name, value) in server.commonOptions.headers) {
            if (name.isBlank()) continue
            if (name.equals("Authorization", ignoreCase = true) && value.startsWith("Bearer ", ignoreCase = true)) {
                authorization = value.substringAfter(' ').trim().takeIf { it.isNotEmpty() }
            } else {
                headers[name] = value
            }
        }
        // Bind an outstanding approval to its exact server, credential, model and policy.
        val binding = MessageDigest.getInstance("SHA-256").digest(
            listOf(provider.id.toString(), api.baseUrl, openAI?.responsesPath ?: "/interactions", api.apiKey, modelId,
                server.id.toString(), server.commonOptions.name, url.toString(),
                authorization.orEmpty(), headers.toSortedMap().toString(),
                server.commonOptions.remoteApprovalPolicy.name).joinToString("\u0000").toByteArray()
        ).joinToString("") { "%02x".format(it.toInt() and 0xff) }
        RemoteMcpTool(server.commonOptions.name, url.toString(), authorization, headers,
            server.commonOptions.remoteApprovalPolicy, binding)
    }
}

/** Hosted execution must never fall back to a manual or expired credential. */
internal fun requireHostedOAuthToken(server: McpServerConfig, now: Long = System.currentTimeMillis()): String {
    val oauth = requireNotNull(server.commonOptions.oauth?.takeIf { it.enabled }) {
        "MCP OAuth is not enabled."
    }
    require(oauth.resourceUrl == McpOAuthDiscoveryClient.canonicalResource(server.serverUrl)) {
        "MCP OAuth resource is not verified; authorize again."
    }
    require(oauth.expiresAt == 0L || oauth.expiresAt > now) { "MCP OAuth token expired; authorize again." }
    val token = oauth.accessToken
    require(!token.isNullOrBlank() && token.none { it.isWhitespace() }) { "MCP OAuth authorization required." }
    return token
}
