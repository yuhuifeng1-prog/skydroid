package com.skyphone.overlay.net

import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class LoginTest {
    private fun mock(reply: (Request) -> Pair<Int, String>): OkHttpClient = SkydiveApi.buildClient(null).newBuilder()
        .addInterceptor { chain ->
            val request = chain.request()
            val (code, body) = reply(request)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("fixture")
                .body(body.toResponseBody()).build()
        }.build()

    @Test fun proxyAndFixedDestination() {
        listOf("http://user@host", "host:0", "host:", "host:65536", "host/path", "host?x", "https://host",
            "host#x", "a b").forEach { assertFalse(SkydiveApi.validProxy(it)) }
        listOf("localhost", "http://localhost:7890/", "[::1]:8080", "").forEach { assertTrue(SkydiveApi.validProxy(it)) }
        assertNull(SkydiveApi.parseProxy(""))
        val authClient = SessionRefresher.authHttpClient("127.0.0.1:7890")
        assertEquals(SkydiveApi.parseProxy("127.0.0.1:7890"), authClient.proxy)
        assertFalse(authClient.retryOnConnectionFailure)
        assertNull(SessionRefresher.authHttpClient("").proxy)

        val creds = AuthManager.parse("""{"access_token":"fixture","account_id":"local"}""")
        val client = mock {
            assertEquals("https://chatgpt.com/realtime/sd", it.url.toString())
            assertEquals("Bearer fixture", it.header("Authorization"))
            assertEquals("local", it.header("ChatGPT-Account-ID"))
            201 to """{"session":{"id":"local"},"transport":{"sdp":"answer"}}"""
        }
        assertFalse(client.followRedirects)
        assertFalse(client.followSslRedirects)
        assertEquals("answer", SkydiveApi.createSession(client, creds, "offer").answerSdp)
        val error = assertThrows(SkydiveHttpException::class.java) {
            SkydiveApi.createSession(mock { 401 to "fixture" }, creds, "offer")
        }
        assertEquals("HTTP 401", error.message)
    }

    @Test fun networkMigrationKeepsExplicitProxyAndDropsCustomEndpoint() {
        assertNull(AuthManager.migratedProxy(false, "", "http://127.0.0.1:7890"))
        assertNull(AuthManager.migratedProxy(false, "127.0.0.1:7890", null))
        assertEquals("", AuthManager.migratedProxy(true, "", "http://127.0.0.1:7890"))
        assertEquals("http://127.0.0.1:7890", AuthManager.migratedProxy(true, null, "http://127.0.0.1:7890"))
        assertEquals("", AuthManager.migratedProxy(false, null, "https://invalid-proxy"))
        assertEquals("", AuthManager.migratedProxy(false, null, null))
    }

    @Test fun logoutClearsBothLegacySessionsOnly() {
        val dir = Files.createTempDirectory("login").toFile()
        try {
            listOf("auth.json", "debug_auth.json", "unrelated").forEach { File(dir, it).writeText("fixture") }
            assertTrue(AuthManager.clearSession(dir))
            assertEquals(listOf("unrelated"), dir.list()!!.toList())
            assertTrue(AuthManager.clearSession(dir))
        } finally {
            dir.deleteRecursively()
        }
    }
}
