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

    @Test fun defaultExecutionModeIsClient() {
        assertEquals(McpExecutionMode.CLIENT, McpCommonOptions().executionMode)
    }
}
