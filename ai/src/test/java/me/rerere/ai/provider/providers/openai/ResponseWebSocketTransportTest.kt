package me.rerere.ai.provider.providers.openai

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.util.json
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class ResponseWebSocketTransportTest {
    private fun request(token: String = "test") = Request.Builder()
        .url("https://api.openai.com/v1/responses").header("Authorization", "Bearer $token").build()
    private fun item(role: String, value: String) = buildJsonObject {
        put("role", role)
        put("content", value)
    }
    private fun body(vararg items: JsonObject) = buildJsonObject {
        put("model", "test-model")
        put("stream", true)
        put("store", false)
        put("input", JsonArray(items.toList()))
    }

    private class FakeFactory : WebSocket.Factory {
        val frames = mutableListOf<JsonObject>()
        var connections = 0
        var rejectedParent = false
        var failHandshake = false
        var failAfterSend = false
        var sequence = 0
        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
            connections++
            val socket = object : WebSocket {
                override fun request(): Request = request
                override fun queueSize(): Long = 0L
                override fun send(bytes: ByteString): Boolean = false
                override fun close(code: Int, reason: String?): Boolean = true
                override fun cancel() = Unit
                override fun send(text: String): Boolean {
                    frames.add(json.parseToJsonElement(text).jsonObject)
                    if (failAfterSend) {
                        listener.onFailure(this, IOException("connection lost"), null)
                    } else if (rejectedParent) {
                        listener.onMessage(this, """{"type":"error","error":{"code":"previous_response_not_found"}}""")
                    } else {
                        sequence++
                        listener.onMessage(this, """{"type":"response.completed","response":{"id":"resp_$sequence","status":"completed","model":"test-model","output":[]}}""")
                    }
                    return true
                }
            }
            if (failHandshake) listener.onFailure(socket, IOException("upgrade failed"), null)
            else listener.onOpen(socket, Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(101).message("Switching Protocols").build())
            return socket
        }
    }

    @Test fun connectionLocalContinuationAndAuthIsolation() = runBlocking {
        val factory = FakeFactory()
        val transport = ResponseWebSocketTransport(OkHttpClient(), factory)
        val a = item("user", "a")
        val b = item("assistant", "b")
        val c = item("user", "c")
        assertTrue(transport.generate("conversation", request(), body(a), { listOf(b) }, {}))
        assertTrue(transport.generate("conversation", request(), body(a, b, c), { listOf(b) }, {}))
        assertEquals(1, factory.connections)
        assertEquals(JsonPrimitive("response.create"), factory.frames[0]["type"])
        assertEquals(JsonPrimitive(false), factory.frames[0]["store"])
        assertFalse("stream" in factory.frames[0])
        assertFalse("previous_response_id" in factory.frames[0])
        assertEquals(JsonPrimitive("resp_1"), factory.frames[1]["previous_response_id"])
        assertEquals(JsonArray(listOf(c)), factory.frames[1]["input"])
        assertTrue(transport.generate("conversation", request("different"), body(a, b, c), { listOf(b) }, {}))
        assertEquals(2, factory.connections)
        assertFalse("previous_response_id" in factory.frames[2])
        assertEquals(JsonArray(listOf(a, b, c)), factory.frames[2]["input"])
    }

    @Test fun fallbackOnlyBeforeSendOrExplicitMissingParent() = runBlocking {
        val factory = FakeFactory()
        val transport = ResponseWebSocketTransport(OkHttpClient(), factory)
        val a = item("user", "a")
        val b = item("assistant", "b")
        val c = item("user", "c")
        factory.failHandshake = true
        assertFalse(transport.generate("conversation", request(), body(a), { listOf(b) }, {}))
        assertTrue(factory.frames.isEmpty())
        factory.failHandshake = false
        assertTrue(transport.generate("conversation", request(), body(a), { listOf(b) }, {}))
        factory.rejectedParent = true
        assertFalse(transport.generate("conversation", request(), body(a, b, c), { listOf(b) }, {}))
        factory.rejectedParent = false
        factory.failAfterSend = true
        var failed = false
        try {
            transport.generate("conversation", request(), body(a, b, c), { listOf(b) }, {})
        } catch (_: IOException) {
            failed = true
        }
        assertTrue("A request sent before disconnection must not be silently retried", failed)
        assertFalse("previous_response_id" in factory.frames.last())
    }

    @Test fun changedInstructionsAndEditedHistoryResetLocalCheckpoint() {
        val history = ResponseHistory(capacity = 1, persistent = false)
        val a = item("user", "a")
        val b = item("assistant", "b")
        val c = item("user", "c")
        val initial = JsonObject(body(a) + ("instructions" to JsonPrimitive("first")))
        val next = JsonObject(body(a, b, c) + ("instructions" to JsonPrimitive("first")))
        history.remember(history.prepare("lane", initial), "resp", listOf(b))
        assertEquals(JsonPrimitive(false), history.prepare("lane", next).body["store"])
        assertTrue(history.prepare("lane", next).continued)
        assertFalse(history.prepare("lane", JsonObject(next + ("instructions" to JsonPrimitive("changed")))).continued)
        assertFalse(history.prepare("lane", body(item("user", "edited"), b, c)).continued)
        history.clear()
        assertFalse(history.prepare("lane", next).continued)
    }
}
