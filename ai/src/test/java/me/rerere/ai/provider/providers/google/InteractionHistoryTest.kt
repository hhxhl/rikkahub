package me.rerere.ai.provider.providers.google

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.util.json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class InteractionHistoryTest {
    private val model = Model(modelId = "gemini-test")
    private val provider = ProviderSetting.Google(
        apiKey = "test-key", useInteractionsApi = true, serverManagedHistory = true,
    )
    private val params = TextGenerationParams(model = model, sessionId = "conversation")
    private fun obj(raw: String) = json.parseToJsonElement(raw).jsonObject
    private fun user(text: String) = buildJsonObject {
        put("type", "user_input")
        put("text", text)
    }
    private fun answer(text: String) = buildJsonObject {
        put("type", "model_output")
        put("text", text)
    }
    private fun body(vararg steps: JsonObject, instruction: String = "system") = buildJsonObject {
        put("model", model.modelId)
        put("system_instruction", instruction)
        put("store", false)
        put("input", JsonArray(steps.toList()))
    }

    @Test fun nextTurnSendsOnlyDeltaAndCanInvalidateParent() {
        val history = InteractionHistory()
        val a = user("first")
        val b = answer("reply")
        val c = user("next")
        val first = history.prepare("session", body(a))
        assertEquals(JsonPrimitive(true), first.body["store"])
        history.remember(first, "int_1", "completed", listOf(b))
        val next = history.prepare("session", body(a, b, c))
        assertTrue(next.continued)
        assertEquals(JsonPrimitive("int_1"), next.body["previous_interaction_id"])
        assertEquals(JsonArray(listOf(c)), next.body["input"])
        assertEquals(JsonArray(listOf(a, b, c)), next.fullBody["input"])
        history.invalidate(next)
        assertFalse(history.prepare("session", body(a, b, c)).continued)
    }

    @Test fun editsRegenerationAndChangedConfigDoNotReuseState() {
        val history = InteractionHistory()
        val a = user("first")
        val b = answer("reply")
        val c = user("next")
        history.remember(history.prepare("session", body(a)), "int_1", "completed", listOf(b))
        assertFalse(history.prepare("session", body(user("edited"), b, c)).continued)
        assertFalse(history.prepare("session", body(a, answer("edited"), c)).continued)
        assertFalse(history.prepare("session", body(a)).continued)
        assertFalse(history.prepare("session", body(a, b, c, instruction = "changed")).continued)
        assertFalse(history.prepare("other", body(a, b, c)).continued)
        assertEquals(JsonPrimitive(false), history.prepare(null, body(a)).body["store"])
    }

    @Test fun pendingParallelFunctionCallsSendOnlyMatchingResults() {
        val history = InteractionHistory()
        val a = user("search")
        val callA = obj("""{"type":"function_call","id":"a","name":"search","arguments":{"q":"a"}}""")
        val callB = obj("""{"type":"function_call","id":"b","name":"search","arguments":{"q":"b"}}""")
        val resultA = obj("""{"type":"function_result","call_id":"a","name":"search","result":[]}""")
        val resultB = obj("""{"type":"function_result","call_id":"b","name":"search","result":[]}""")
        history.remember(history.prepare("session", body(a)), "int_tools", "requires_action", listOf(callA, callB))
        val next = history.prepare("session", body(a, callA, callB, resultA, resultB))
        assertTrue(next.continued)
        assertEquals(JsonArray(listOf(resultA, resultB)), next.body["input"])
        assertFalse(history.prepare("session", body(a, callA, callB, resultA)).continued)
        assertFalse(history.prepare("session", body(a, callA, callB, resultA, resultA)).continued)
        val final = answer("done")
        history.remember(next, "int_final", "completed", listOf(final))
        assertEquals(JsonPrimitive("int_final"),
            history.prepare("session", body(a, callA, callB, resultA, resultB, final, user("next"))).body["previous_interaction_id"])
    }

    @Test fun scopesAreOptInAndBoundToCredentialsAndSession() {
        val scope = requireNotNull(interactionHistoryScope(provider, params))
        assertNull(interactionHistoryScope(provider.copy(serverManagedHistory = false), params))
        assertNull(interactionHistoryScope(provider.copy(useInteractionsApi = false), params))
        assertNull(interactionHistoryScope(provider.copy(apiKey = "one,two"), params))
        assertNull(interactionHistoryScope(provider.copy(baseUrl = "http://example.com/v1beta"), params))
        assertNull(interactionHistoryScope(provider, params.copy(sessionId = null)))
        assertNull(interactionHistoryScope(provider, params.copy(customBody = listOf(CustomBody("store", JsonPrimitive(false))))))
        assertNotEquals(scope, interactionHistoryScope(provider.copy(apiKey = "other"), params))
        assertNotEquals(scope, interactionHistoryScope(provider, params.copy(sessionId = "other")))
        val vertex = provider.copy(vertexAI = true, useServiceAccount = true, projectId = "project",
            serviceAccountEmail = "service@example.com", privateKey = "test-key", location = "global")
        assertNotNull(interactionHistoryScope(vertex, params))
        assertNull(interactionHistoryScope(vertex.copy(location = "us-central1"), params))
        assertNotNull(interactionHistoryScope(vertex.copy(location = "eu"), params))
        assertNotEquals(interactionHistoryScope(vertex, params), interactionHistoryScope(vertex.copy(projectId = "other"), params))
    }

    @Test fun incompleteStreamsAndUnrelatedErrorsDoNotCreateReusableState() {
        val decoder = InteractionsStreamDecoder()
        decoder.accept(SseEvent(data = """{"event_type":"interaction.created","interaction":{"id":"int_1","status":"in_progress"}}"""))
        decoder.onClosed()
        assertNull(decoder.completedInteraction)
        val history = InteractionHistory()
        val a = user("first")
        val b = answer("partial")
        history.remember(history.prepare("session", body(a)), "partial", "in_progress", listOf(b))
        assertFalse(history.prepare("session", body(a, b, user("next"))).continued)
        assertTrue(isPreviousInteractionMissing(404, """{"error":{"message":"Previous interaction not found"}}"""))
        assertTrue(isPreviousInteractionMissing(400, """{"error":{"code":"previous_interaction_expired"}}"""))
        assertFalse(isPreviousInteractionMissing(401, """{"error":{"code":"previous_interaction_expired"}}"""))
        assertFalse(isPreviousInteractionMissing(400, """{"error":{"message":"Invalid tool schema"}}"""))
        assertFalse(isPreviousInteractionMissing(404, """{"error":{"message":"Model not found"}}"""))
    }

    @Test fun nonStreamingRequestReplaysFullHistoryOnlyAfterExplicitMissingParent() = runBlocking {
        val requests = mutableListOf<JsonObject>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val buffer = Buffer()
            requireNotNull(request.body).writeTo(buffer)
            requests.add(obj(buffer.readUtf8()))
            val n = requests.size
            val raw = if (n == 2) """{"error":{"code":"previous_interaction_not_found"}}"""
                else """{"id":"int_$n","status":"completed","steps":[{"type":"model_output","content":[{"type":"text","text":"reply_$n"}]}]}"""
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(if (n == 2) 404 else 200).message("test")
                .body(raw.toResponseBody("application/json".toMediaType())).build()
        }.build()
        val api = InteractionsAPI(client)
        val first = listOf(UIMessage.user("first"))
        val initial = api.generateText(provider, first, params)
        val next = first + initial.message + UIMessage.user("next")
        api.generateText(provider, next, params)
        assertEquals(3, requests.size)
        assertEquals(JsonPrimitive(true), requests[0]["store"])
        assertEquals(JsonPrimitive("int_1"), requests[1]["previous_interaction_id"])
        assertEquals(api.buildInput(listOf(UIMessage.user("next"))), requests[1]["input"])
        assertFalse(requests[2].containsKey("previous_interaction_id"))
        assertEquals(api.buildInput(next), requests[2]["input"])
    }

    @Test fun streamingCompletedInteractionAlsoEstablishesCheckpoint() = runBlocking {
        val requests = java.util.Collections.synchronizedList(mutableListOf<JsonObject>())
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val buffer = Buffer()
            requireNotNull(request.body).writeTo(buffer)
            requests.add(obj(buffer.readUtf8()))
            val n = requests.size
            val events = listOf(
                """{"event_type":"interaction.created","interaction":{"id":"stream_$n","status":"in_progress"}}""",
                """{"event_type":"step.start","index":0,"step":{"type":"model_output"}}""",
                """{"event_type":"step.delta","index":0,"delta":{"type":"text","text":"reply_$n"}}""",
                """{"event_type":"step.stop","index":0}""",
                """{"event_type":"interaction.completed","interaction":{"id":"stream_$n","status":"completed"}}""",
            ).joinToString("") { "data: $it\n\n" }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(200).message("test").body(events.toResponseBody("text/event-stream".toMediaType())).build()
        }.build()
        val api = InteractionsAPI(client)
        val first = listOf(UIMessage.user("first"))
        api.streamText(provider, first, params).toList()
        val next = first + UIMessage.assistant("reply_1") + UIMessage.user("next")
        api.streamText(provider, next, params).toList()
        assertEquals(2, requests.size)
        assertEquals(JsonPrimitive("stream_1"), requests[1]["previous_interaction_id"])
        assertEquals(api.buildInput(listOf(UIMessage.user("next"))), requests[1]["input"])
    }
}
