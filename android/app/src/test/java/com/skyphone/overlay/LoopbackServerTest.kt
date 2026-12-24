package com.skyphone.overlay.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class LoopbackServerTest {
    private fun httpRequest(port: Int, method: String, target: String, host: String = "localhost:$port"): String {
        Socket(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), port).use { socket ->
            socket.soTimeout = 3000
            val request = "$method $target HTTP/1.1\r\nHost: $host\r\nConnection: close\r\n\r\n"
            socket.getOutputStream().write(request.toByteArray(StandardCharsets.US_ASCII))
            socket.getOutputStream().flush()
            return socket.getInputStream().readBytes().toString(StandardCharsets.UTF_8)
        }
    }

    @Test fun validCallbackReturnsFriendlyRedirectAndClosesListenerBeforeDeliveringCode() {
        lateinit var active: LoopbackServer
        val delivered = LinkedBlockingQueue<Pair<CallbackResult, Boolean>>()
        active = LoopbackServer(
            expectedState = "good-state",
            port = 0,
            onResult = { result -> delivered.add(result to active.isClosed) },
        )
        active.start()
        try {
            val response = httpRequest(active.localPort, "GET", "/auth/callback?code=secret-code&state=good-state")
            assertTrue(response.startsWith("HTTP/1.1 302 Found"))
            assertTrue(response.contains("Location: skydroid://auth/done"))
            assertTrue(response.contains("Cache-Control: no-store"))
            assertTrue(response.contains("授权成功"))
            assertFalse(response.contains("secret-code"))

            val (result, closedAtCallback) = delivered.poll(3, TimeUnit.SECONDS)!!
            assertTrue("listener must close before token exchange starts", closedAtCallback)
            assertTrue(active.isClosed)
            assertEquals("secret-code", (result as CallbackResult.Code).value)
            assertThrows(IOException::class.java) {
                httpRequest(active.localPort, "GET", "/auth/callback?code=secret-code&state=good-state")
            }
        } finally {
            active.close()
        }
    }

    @Test fun rejectsFaviconWrongMethodPathHostAndBadStateWhileStayingAlive() {
        val delivered = LinkedBlockingQueue<CallbackResult>()
        val server = LoopbackServer(expectedState = "expected", port = 0, onResult = { delivered.add(it) })
        server.start()
        try {
            val port = server.localPort
            assertTrue(httpRequest(port, "GET", "/favicon.ico").startsWith("HTTP/1.1 204"))
            assertTrue(httpRequest(port, "POST", "/auth/callback?code=x&state=expected").startsWith("HTTP/1.1 405"))
            assertTrue(httpRequest(port, "GET", "/auth/callback/extra?code=x&state=expected").startsWith("HTTP/1.1 404"))
            assertTrue(httpRequest(port, "GET", "/other?code=x&state=expected").startsWith("HTTP/1.1 404"))
            assertTrue(
                httpRequest(port, "GET", "/auth/callback?code=x&state=expected", host = "evil.example.com")
                    .startsWith("HTTP/1.1 403"),
            )
            val badState = httpRequest(port, "GET", "/auth/callback?code=x&state=wrong")
            assertTrue(badState.startsWith("HTTP/1.1 400"))
            assertTrue(badState.contains("state") || badState.contains("登录状态校验失败"))
            assertFalse(server.isClosed)
            assertTrue(delivered.isEmpty())

            val ok = httpRequest(port, "GET", "/auth/callback?code=real&state=expected", host = "127.0.0.1:$port")
            assertTrue(ok.startsWith("HTTP/1.1 302"))
            val result = delivered.poll(3, TimeUnit.SECONDS)!!
            assertEquals("real", (result as CallbackResult.Code).value)
        } finally {
            server.close()
        }
    }

    @Test fun errorCallbackEscapesHtmlAndTerminatesAttempt() {
        val delivered = LinkedBlockingQueue<CallbackResult>()
        val server = LoopbackServer(expectedState = "expected", port = 0, onResult = { delivered.add(it) })
        server.start()
        try {
            val response = httpRequest(
                server.localPort,
                "GET",
                "/auth/callback?error=access_denied&error_description=User+cancelled+%3Cscript%3E&state=expected",
            )
            assertTrue(response.startsWith("HTTP/1.1 302 Found"))
            assertTrue(response.contains("User cancelled &lt;script&gt;"))
            assertFalse(response.contains("<script>"))
            val result = delivered.poll(3, TimeUnit.SECONDS)!!
            assertEquals(CallbackResult.Error("access_denied", "User cancelled <script>"), result)
            assertTrue(server.isClosed)
        } finally {
            server.close()
        }
    }

    @Test fun occupiedPortThrowsClearlyAndTimeoutStopsListener() {
        ServerSocket(0, 1, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))).use { occupied ->
            assertThrows(IOException::class.java) {
                LoopbackServer(expectedState = "s", port = occupied.localPort, onResult = {})
            }
        }
        val timedOut = CountDownLatch(1)
        val server = LoopbackServer(
            expectedState = "s",
            port = 0,
            lifetimeMs = 60,
            onResult = {},
            onTimeout = { timedOut.countDown() },
        )
        server.start()
        assertTrue(timedOut.await(3, TimeUnit.SECONDS))
        assertTrue(server.isClosed)
    }
}
