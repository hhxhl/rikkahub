package me.rerere.rikkahub.data.ai.mcp

import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.RemoteMcpApprovalPolicy
import me.rerere.ai.provider.RemoteMcpTool
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.security.MessageDigest
import kotlin.uuid.Uuid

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

    val isOpenAiResponses = provider is ProviderSetting.OpenAI && provider.useResponseApi
    val isGoogleInteractions = provider is ProviderSetting.Google &&
        provider.useInteractionsApi &&
        (!provider.vertexAI || (provider.useServiceAccount && provider.location in setOf("global", "us", "eu")))
    require(isOpenAiResponses || isGoogleInteractions) {
        "Server MCP requires OpenAI Responses API or Google Interactions API with remote MCP support."
    }

    val providerBaseUrl = when (provider) {
        is ProviderSetting.OpenAI -> provider.baseUrl
        is ProviderSetting.Google -> provider.baseUrl
        else -> error("Unsupported hosted MCP provider")
    }
    val providerApiKey = when (provider) {
        is ProviderSetting.OpenAI -> provider.apiKey
        is ProviderSetting.Google -> provider.apiKey
        else -> ""
    }
    require(providerBaseUrl.toHttpUrlOrNull()?.let {
        it.isHttps && it.username.isEmpty() && it.password.isEmpty()
    } == true) {
        "Server MCP requires an HTTPS API endpoint without embedded credentials."
    }

    if (isOpenAiResponses) {
        val openAi = provider as ProviderSetting.OpenAI
        require(enabled.none { it.commonOptions.remoteApprovalPolicy != RemoteMcpApprovalPolicy.READ_ONLY } ||
            openAi.apiKey.trim().let { it.isNotBlank() && !it.contains(Regex("[\\s,]")) }) {
            "Remote MCP writes require a single API key."
        }
    }

    val names = enabled.map { it.commonOptions.name }
    if (isGoogleInteractions) {
        require(names.all { it.matches(Regex("[a-z0-9_]{1,64}")) } && names.distinct().size == names.size) {
            "Google Interactions MCP server names must be unique lowercase letters, digits or underscores (snake_case)."
        }
    } else {
        require(names.all { it.matches(Regex("[A-Za-z0-9_-]{1,64}")) } && names.distinct().size == names.size) {
            "Server MCP requires unique labels (letters, digits, underscores or hyphens)."
        }
    }

    return enabled.map { server ->
        require(server is McpServerConfig.StreamableHTTPServer) {
            if (isGoogleInteractions) {
                "Google Interactions Hosted MCP only supports Streamable HTTP servers; SSE is not supported."
            } else {
                "Hosted MCP requires a Streamable HTTP server."
            }
        }
        val url = server.serverUrl.toHttpUrlOrNull()
        require(url != null && url.isHttps && url.username.isEmpty() && url.password.isEmpty()) {
            "Server MCP requires an HTTPS server URL without embedded credentials."
        }
        require(server.commonOptions.oauth?.enabled != true) {
            "Server MCP OAuth is not supported yet. Configure a token in request headers."
        }

        val headers = linkedMapOf<String, String>()
        var authorization: String? = null
        for ((name, value) in server.commonOptions.headers) {
            if (name.isBlank()) continue
            if (name.equals("Authorization", ignoreCase = true) && value.startsWith("Bearer ", ignoreCase = true)) {
                authorization = value.substringAfter(' ').trim().takeIf { it.isNotEmpty() }
            } else {
                headers[name] = value
            }
        }

        val policy = server.commonOptions.remoteApprovalPolicy
        val allowedTools = if (isGoogleInteractions) {
            when (policy) {
                RemoteMcpApprovalPolicy.READ_ONLY -> {
                    val readOnly = server.commonOptions.tools
                        .filter { it.enable && !it.needsApproval }
                        .map { it.name }
                        .filter { it.isNotBlank() }
                        .distinct()
                    require(readOnly.isNotEmpty()) {
                        "Google Hosted MCP READ_ONLY requires a discovered tool list. Connect this server in CLIENT mode first, then switch it to SERVER mode."
                    }
                    readOnly
                }
                RemoteMcpApprovalPolicy.WRITE_APPROVAL -> error(
                    "Google Interactions Hosted MCP does not support per-call approval. Use READ_ONLY or NO_APPROVAL."
                )
                RemoteMcpApprovalPolicy.NO_APPROVAL -> server.commonOptions.tools
                    .filter { it.enable }
                    .map { it.name }
                    .filter { it.isNotBlank() }
                    .distinct()
            }
        } else {
            emptyList()
        }

        // Bind an outstanding OpenAI approval to its exact server, credential, model and policy.
        val binding = MessageDigest.getInstance("SHA-256").digest(
            listOf(
                provider.id.toString(), providerBaseUrl,
                (provider as? ProviderSetting.OpenAI)?.responsesPath.orEmpty(),
                providerApiKey, modelId, server.id.toString(), server.commonOptions.name,
                url.toString(), authorization.orEmpty(), headers.toSortedMap().toString(),
                policy.name, allowedTools.sorted().joinToString(","),
            ).joinToString("\u0000").toByteArray()
        ).joinToString("") { "%02x".format(it.toInt() and 0xff) }

        RemoteMcpTool(
            label = server.commonOptions.name,
            url = url.toString(),
            authorization = authorization,
            headers = headers,
            allowedTools = allowedTools,
            approvalPolicy = policy,
            approvalBinding = binding,
        )
    }
}
