package me.rerere.rikkahub.data.ai.mcp

import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.RemoteMcpApprovalPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class RemoteMcpToolsTest {
    private val server = McpServerConfig.StreamableHTTPServer(
        url = "https://example.com/mcp",
        commonOptions = McpCommonOptions(
            name = "github",
            executionMode = McpExecutionMode.SERVER,
            remoteApprovalPolicy = RemoteMcpApprovalPolicy.WRITE_APPROVAL,
            headers = listOf("Authorization" to "Bearer test-token"),
        ),
    )

    private val provider = ProviderSetting.OpenAI(
        baseUrl = "https://gateway.example.com/v1",
        apiKey = "test-key",
        useResponseApi = true,
    )

    private fun tools(provider: ProviderSetting) =
        remoteMcpTools(listOf(server), setOf(server.id), provider, "test-model")

    @Test fun compatibleThirdPartyEndpointIsAllowed() {
        val tool = tools(provider).single()
        assertEquals("test-token", tool.authorization)
        assertEquals(RemoteMcpApprovalPolicy.WRITE_APPROVAL, tool.approvalPolicy)
        assertNotEquals(tool.approvalBinding, tools(provider.copy(responsesPath = "/custom/responses")).single().approvalBinding)
    }

    @Test fun chatCompletionsAndInsecureEndpointsAreRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            tools(provider.copy(useResponseApi = false))
        }
        assertThrows(IllegalArgumentException::class.java) {
            tools(provider.copy(baseUrl = "http://gateway.example.com/v1"))
        }
    }

    @Test fun geminiInteractionsRequiresExplicitNoApprovalAndStreamableHttp() {
        val google = ProviderSetting.Google(apiKey = "test-key", useInteractionsApi = true)
        assertThrows(IllegalArgumentException::class.java) { tools(google) }
        val allowed = server.copy(commonOptions = server.commonOptions.copy(
            remoteApprovalPolicy = RemoteMcpApprovalPolicy.NO_APPROVAL,
        ))
        fun select(config: McpServerConfig, setting: ProviderSetting = google) =
            remoteMcpTools(listOf(config), setOf(config.id), setting, "gemini-4-hydrogen")
        assertEquals("test-token", select(allowed).single().authorization)
        assertThrows(IllegalArgumentException::class.java) {
            select(allowed, google.copy(useInteractionsApi = false))
        }
        assertThrows(IllegalArgumentException::class.java) {
            select(allowed, google.copy(vertexAI = true))
        }
        assertThrows(IllegalArgumentException::class.java) {
            select(McpServerConfig.SseTransportServer(url = allowed.url, commonOptions = allowed.commonOptions))
        }
        assertThrows(IllegalArgumentException::class.java) {
            select(allowed.copy(commonOptions = allowed.commonOptions.copy(name = "my-server")))
        }
    }

    private fun oauthServer(token: String? = "oauth-token", expiry: Long = 0L) = server.copy(
        commonOptions = server.commonOptions.copy(
            headers = listOf("X-MCP-Toolsets" to "repos"),
            oauth = McpOAuthState(
                enabled = true, accessToken = token, refreshToken = "refresh-secret",
                clientSecret = "client-secret", expiresAt = expiry,
                resourceUrl = McpOAuthDiscoveryClient.canonicalResource(server.url),
            ),
        ),
    )

    @Test fun hostedOAuthPassesOnlyAccessTokenAndKeepsApprovalBinding() {
        fun select(config: McpServerConfig) =
            remoteMcpTools(listOf(config), setOf(config.id), provider, "test-model").single()
        val tool = select(oauthServer())
        assertEquals("oauth-token", tool.authorization)
        assertEquals(mapOf("X-MCP-Toolsets" to "repos"), tool.headers)
        assertEquals(RemoteMcpApprovalPolicy.WRITE_APPROVAL, tool.approvalPolicy)
        assertNotEquals(tool.approvalBinding, select(oauthServer("rotated")).approvalBinding)
    }

    @Test fun hostedOAuthRejectsExpiredMissingUnboundAndConflictingCredentials() {
        val valid = oauthServer()
        val invalid = listOf(
            oauthServer(null),
            oauthServer("expired", 1L),
            valid.copy(url = "https://other.example/mcp"),
            valid.copy(commonOptions = valid.commonOptions.copy(
                oauth = valid.commonOptions.oauth?.copy(resourceUrl = null),
            )),
            valid.copy(commonOptions = valid.commonOptions.copy(
                headers = listOf("authorization" to "Bearer manual-token"),
            )),
        )
        invalid.forEach { config ->
            assertThrows(IllegalArgumentException::class.java) {
                remoteMcpTools(listOf(config), setOf(config.id), provider, "test-model")
            }
        }
    }

    @Test fun geminiHostedOAuthPreservesNoApprovalRequirement() {
        val google = ProviderSetting.Google(apiKey = "test-key", useInteractionsApi = true)
        val config = oauthServer()
        assertThrows(IllegalArgumentException::class.java) {
            remoteMcpTools(listOf(config), setOf(config.id), google, "gemini-test")
        }
        val permitted = config.copy(commonOptions = config.commonOptions.copy(
            remoteApprovalPolicy = RemoteMcpApprovalPolicy.NO_APPROVAL,
        ))
        assertEquals("oauth-token", remoteMcpTools(
            listOf(permitted), setOf(permitted.id), google, "gemini-test",
        ).single().authorization)
    }

    @Test fun defaultExecutionModeIsClient() {
        assertEquals(McpExecutionMode.CLIENT, McpCommonOptions().executionMode)
    }
}
