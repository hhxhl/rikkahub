package me.rerere.ai.provider.providers.openai

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.util.json
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** One lane per authenticated connection. A socket and its checkpoint are never
 * shared across accounts or conversations. No automatic replay after send. */
internal class ResponseWebSocketTransport(
    client: OkHttpClient,
    private val factory: WebSocket.Factory = client.newBuilder()
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .pingInterval(30, TimeUnit.SECONDS).build(),
    private val idleMs: Long = 120_000,
    private val capacity: Int = 2,
) {
    private val cleanup = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val slots = LinkedHashMap<String, Slot>(4, 0.75f, true)

    private class Slot : WebSocketListener() {
        val history = ResponseHistory(capacity = 1, persistent = false)
        val ready = CompletableDeferred<WebSocket>()
        val bornAt = System.nanoTime()
        @Volatile var alive = true
            private set
        @Volatile var socket: WebSocket? = null
        var busy = true // owned by pool lock
        var idleJob: Job? = null // owned by pool lock
        private var inbox: Channel<String>? = null

        @Synchronized
        fun attach(): Channel<String> {
            check(inbox == null)
            return Channel<String>(1024).also { inbox = it }
        }

        @Synchronized
        fun detach() {
            inbox?.cancel()
            inbox = null
        }

        @Synchronized
        fun stop(cause: Throwable = IOException("Responses WebSocket disconnected")) {
            if (!alive) return
            alive = false
            history.clear()
            ready.completeExceptionally(cause)
            inbox?.close(cause)
            socket?.cancel()
        }

        override fun onOpen(webSocket: WebSocket, response: Response) {
            socket = webSocket
            if (alive) ready.complete(webSocket) else webSocket.cancel()
        }

        @Synchronized
        override fun onMessage(webSocket: WebSocket, text: String) {
            if (!alive) return
            if (inbox?.trySend(text)?.isSuccess != true) {
                stop(IOException("Unexpected or overflowing Responses WebSocket event stream"))
            }
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) =
            stop(IOException("Unexpected binary Responses WebSocket event"))

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(code, null)
            stop()
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = stop()
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            runCatching { response?.close() }
            stop(IOException("Responses WebSocket connection failed", t))
        }

        fun expired(): Boolean = System.nanoTime() - bornAt >= TimeUnit.MINUTES.toNanos(55)
    }

    @Synchronized
    private fun acquire(key: String): Slot? {
        slots.entries.removeAll { (_, slot) ->
            if (!slot.alive || (!slot.busy && slot.expired())) {
                slot.idleJob?.cancel()
                slot.stop()
                true
            } else false
        }
        slots[key]?.let { slot ->
            if (slot.busy) return null
            slot.idleJob?.cancel()
            slot.idleJob = null
            slot.busy = true
            return slot
        }
        if (slots.size >= capacity.coerceAtLeast(1)) {
            val victim = slots.entries.firstOrNull { !it.value.busy } ?: return null
            victim.value.idleJob?.cancel()
            victim.value.stop()
            slots.remove(victim.key)
        }
        return Slot().also { slots[key] = it }
    }

    @Synchronized
    private fun release(key: String, slot: Slot, reusable: Boolean) {
        slot.detach()
        if (!reusable || !slot.alive || slot.expired()) {
            slot.stop()
            if (slots[key] === slot) slots.remove(key)
            return
        }
        slot.busy = false
        slot.idleJob = cleanup.launch {
            delay(idleMs)
            synchronized(this@ResponseWebSocketTransport) {
                if (slots[key] === slot && !slot.busy) {
                    slots.remove(key)
                    slot.stop()
                }
            }
        }
    }

    /** True: received a terminal event. False: safe full HTTP retry.
     * Any ambiguous failure after sending response.create is surfaced, never replayed. */
    suspend fun generate(
        scope: String,
        request: Request,
        fullBody: JsonObject,
        historyOutput: (JsonObject) -> List<JsonElement>?,
        emit: suspend (StreamChunk) -> Unit,
    ): Boolean {
        require(request.url.isHttps && request.url.host == "api.openai.com" &&
            request.url.port == 443 && request.url.encodedPath == "/v1/responses" &&
            request.url.username.isEmpty() && request.url.password.isEmpty()) {
            "WebSocket requires the official OpenAI Responses endpoint"
        }
        val key = socketScope(scope, request)
        val slot = acquire(key) ?: return false
        var reusable = false
        var sent = false
        var accepted = false
        try {
            val inbox = slot.attach()
            if (slot.socket == null) {
                try {
                    val socket = factory.newWebSocket(request, slot)
                    slot.socket = socket
                    if (!slot.alive) socket.cancel()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    return false
                }
            }
            val socket = try {
                withTimeoutOrNull(10_000) { slot.ready.await() } ?: return false
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return false
            }
            if (!slot.alive) return false
            val attempt = slot.history.prepare("lane", fullBody)
            val frame = responseCreateEvent(attempt.body).toString()
            // A thrown send is ambiguous. Only OkHttp's explicit false is a
            // documented rejection without enqueuing the message.
            sent = true
            if (!socket.send(frame)) {
                sent = false
                return false
            }
            val decoder = ResponseApiStreamDecoder()
            while (true) {
                val raw = withTimeoutOrNull(180_000) { inbox.receive() }
                    ?: throw IOException("Responses WebSocket timed out after sending a request")
                val event = json.parseToJsonElement(raw).jsonObject
                val type = event["type"]?.jsonPrimitive?.contentOrNull
                // Only a request-scoped explicit rejection before any other event is safe.
                if (!accepted && attempt.continued && type == "error" && missingWebSocketParent(event)) {
                    return false
                }
                accepted = true
                val result = decoder.accept(SseEvent(event = type, data = raw))
                result.chunks.forEach { emit(it) }
                if (result.completed) {
                    val response = event["response"] as? JsonObject
                    if (type == "response.completed" && response != null &&
                        response["status"]?.jsonPrimitive?.contentOrNull == "completed") {
                        val id = response["id"]?.jsonPrimitive?.contentOrNull
                        val output = runCatching { historyOutput(response) }.getOrNull()
                        if (!id.isNullOrBlank() && !output.isNullOrEmpty()) {
                            slot.history.remember(attempt, id, output)
                            reusable = true
                        }
                        return true
                    }
                    throw IOException("Responses WebSocket generation did not complete")
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!sent) return false
            throw e
        } finally {
            release(key, slot, reusable)
        }
    }
}

internal fun responseCreateEvent(body: JsonObject): JsonObject =
    JsonObject(body.filterKeys { it !in setOf("stream", "background", "type", "stream_id", "generate") } +
        mapOf("type" to JsonPrimitive("response.create"), "store" to JsonPrimitive(false)))

internal fun missingWebSocketParent(event: JsonObject): Boolean {
    val error = event["error"] as? JsonObject ?: return false
    return error["code"]?.jsonPrimitive?.contentOrNull == "previous_response_not_found"
}

internal fun socketScope(scope: String, request: Request): String {
    val identity = buildString {
        append(scope).append('\u0000').append(request.url).append('\u0000')
        request.headers.names().sorted().forEach { name ->
            append(name.lowercase()).append('\u0000')
            request.headers.values(name).forEach { append(it).append('\u0000') }
        }
    }
    return MessageDigest.getInstance("SHA-256").digest(identity.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
