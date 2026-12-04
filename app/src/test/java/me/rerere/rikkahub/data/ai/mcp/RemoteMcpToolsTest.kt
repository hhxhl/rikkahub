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

    private fun tools(provider: ProviderSetting, config: McpServerConfig = server) =
        remoteMcpTools(listOf(config), setOf(config.id), provider, "test-model")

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

    @Test fun googleInteractionsAcceptsExplicitNoApprovalAndBuildsAllowlist() {
        val config = server.clone(commonOptions = server.commonOptions.copy(
            name = "github",
            remoteApprovalPolicy = RemoteMcpApprovalPolicy.NO_APPROVAL,
            tools = listOf(
                McpTool(name = "search_repositories", enable = true),
                McpTool(name = "delete_repository", enable = true, needsApproval = true),
                McpTool(name = "disabled_tool", enable = false),
            ),
        ))
        val tool = tools(ProviderSetting.Google(useInteractionsApi = true), config).single()
        assertEquals(listOf("search_repositories", "delete_repository"), tool.allowedTools)
        assertEquals("test-token", tool.authorization)
        assertEquals("github", tool.label)
    }

    @Test fun googleInteractionsRejectsUnsupportedApprovalPoliciesAndSse() {
        val google = ProviderSetting.Google(useInteractionsApi = true)
        assertThrows(IllegalStateException::class.java) {
            tools(google)
        }
        val readOnly = server.clone(commonOptions = server.commonOptions.copy(
            remoteApprovalPolicy = RemoteMcpApprovalPolicy.READ_ONLY,
            tools = listOf(McpTool(name = "search_repositories")),
        ))
        assertThrows(IllegalStateException::class.java) {
            tools(google, readOnly)
        }
        val noApproval = readOnly.clone(commonOptions = readOnly.commonOptions.copy(
            remoteApprovalPolicy = RemoteMcpApprovalPolicy.NO_APPROVAL,
        ))
        val sse = McpServerConfig.SseTransportServer(
            id = noApproval.id,
            url = "https://example.com/sse",
            commonOptions = noApproval.commonOptions,
        )
        assertThrows(IllegalArgumentException::class.java) {
            tools(google, sse)
        }
    }

    @Test fun googleInteractionsRequiresInteractionsApi() {
        assertThrows(IllegalArgumentException::class.java) {
            tools(ProviderSetting.Google(useInteractionsApi = false))
        }
    }

    @Test fun defaultExecutionModeIsClient() {
        assertEquals(McpExecutionMode.CLIENT, McpCommonOptions().executionMode)
    }
}
