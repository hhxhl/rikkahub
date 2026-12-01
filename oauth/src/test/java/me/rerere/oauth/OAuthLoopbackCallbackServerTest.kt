package me.rerere.oauth

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.SocketException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

class OAuthLoopbackCallbackServerTest {
    private val httpClient = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .build()

    @Test
    fun `callback is delivered only to matching state`() = runBlocking {
        val server = OAuthLoopbackCallbackServer()
        val session = server.openSession("expected-state")
        try {
            assertTrue(session.redirectUri.startsWith("http://localhost:"))
            val url = session.redirectUri.replace("localhost", "127.0.0.1")
            withContext(Dispatchers.IO) {
                execute("$url?code=wrong-code&state=wrong-state").use { response ->
                    assertEquals(400, response.code)
                }
                execute("$url?code=auth-code&state=expected-state").use { response ->
                    assertEquals(200, response.code)
                    assertTrue(response.body.string().contains("Authorization complete"))
                }
            }

            val callback = session.awaitCallback(10.seconds)
            assertEquals("auth-code", callback?.code)
            assertEquals("expected-state", callback?.state)
            assertFalse(callback?.error != null)
        } finally {
            session.close()
        }
    }

    @Test
    fun `IPv4 and IPv6 share port and route to the same sessions`() = runBlocking {
        val ipv6Available = try {
            ServerSocket().use {
                it.bind(InetSocketAddress(InetAddress.getByName("::1"), 0))
            }
            true
        } catch (_: SocketException) {
            false
        }
        assumeTrue("IPv6 loopback is unavailable on this test host", ipv6Available)
        val server = OAuthLoopbackCallbackServer()
        val ipv4Session = server.openSession("ipv4-state")
        try {
            val ipv6Session = server.openSession("ipv6-state")
            try {
                assertEquals(ipv4Session.redirectUri, ipv6Session.redirectUri)
                val ipv4Url = ipv4Session.redirectUri.replace("localhost", "127.0.0.1")
                val ipv6Url = ipv6Session.redirectUri.replace("localhost", "[::1]")
                withContext(Dispatchers.IO) {
                    execute("$ipv6Url?code=wrong&state=unknown").use {
                        assertEquals(400, it.code)
                    }
                    execute("$ipv4Url?code=v4&state=ipv4-state").use {
                        assertEquals(200, it.code)
                    }
                }
                assertEquals("v4", ipv4Session.awaitCallback(10.seconds)?.code)
                ipv4Session.close()
                // Closing one session must not stop either listener while another is active.
                withContext(Dispatchers.IO) {
                    execute("$ipv6Url?code=v6&state=ipv6-state").use {
                        assertEquals(200, it.code)
                        assertTrue(it.body.string().contains("Authorization complete"))
                    }
                }
                assertEquals("v6", ipv6Session.awaitCallback(10.seconds)?.code)
            } finally {
                ipv6Session.close()
            }
        } finally {
            ipv4Session.close()
        }
    }

    private fun execute(url: String) = httpClient.newCall(
        Request.Builder()
            .url(url)
            .build()
    ).execute()
}
