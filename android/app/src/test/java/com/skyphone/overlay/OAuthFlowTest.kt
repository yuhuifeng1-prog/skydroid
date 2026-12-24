package com.skyphone.overlay.net

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec

class OAuthFlowTest {
    private fun b64url(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private fun jwt(
        accountId: String? = "acct-test-123",
        plan: String? = "promax",
        exp: Long? = 1_900_000_000L,
        email: String? = "dev@example.com",
    ): String {
        val header = b64url("""{"alg":"RS256","typ":"JWT"}""".toByteArray())
        val payloadJson = JSONObject()
        exp?.let { payloadJson.put("exp", it) }
        email?.let { payloadJson.put("email", it) }
        if (accountId != null || plan != null) {
            val auth = JSONObject()
            accountId?.let { auth.put("chatgpt_account_id", it) }
            plan?.let { auth.put("chatgpt_plan_type", it) }
            payloadJson.put("https://api.openai.com/auth", auth)
        }
        return "$header.${b64url(payloadJson.toString().toByteArray())}.sig"
    }

    @Test fun pkceRfc7636VectorAndFreshAttempt() {
        assertEquals(
            "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM",
            ChatGptOAuth.pkceChallenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"),
        )
        val now = 1_700_000_000_000L
        val first = ChatGptOAuth.newAttempt(now)
        val second = ChatGptOAuth.newAttempt(now)
        assertNotEquals(first.state, second.state)
        assertNotEquals(first.verifier, second.verifier)
        assertTrue(first.verifier.length >= 43)
        assertTrue(first.state.length >= 32)
        assertTrue(first.isValid(now))
        assertTrue(first.isValid(now + ChatGptOAuth.ATTEMPT_TTL_MS - 1))
        assertFalse(first.isValid(now + ChatGptOAuth.ATTEMPT_TTL_MS))
        assertFalse(first.isValid(now - 1))
        assertFalse(first.toString().contains(first.verifier))
        assertFalse(first.toString().contains(first.state))
    }

    @Test fun authorizeUrlAlignsWithDesktopAndSupportsAccountSelection() {
        val attempt = OAuthAttempt(
            startedAtMs = 1000L,
            state = "state-xyz",
            verifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk",
        )
        val url = ChatGptOAuth.buildAuthorizeUrl(attempt).toHttpUrl()
        assertEquals("https", url.scheme)
        assertEquals("auth.openai.com", url.host)
        assertEquals("/oauth/authorize", url.encodedPath)
        assertEquals("code", url.queryParameter("response_type"))
        assertEquals("app_EMoamEEZ73f0CkXaXp7hrann", url.queryParameter("client_id"))
        assertEquals("http://localhost:1455/auth/callback", url.queryParameter("redirect_uri"))
        assertEquals("openid profile email offline_access", url.queryParameter("scope"))
        assertEquals("S256", url.queryParameter("code_challenge_method"))
        val expectedHash = MessageDigest.getInstance("SHA-256").digest(attempt.verifier.toByteArray(StandardCharsets.US_ASCII))
        assertEquals(b64url(expectedHash), url.queryParameter("code_challenge"))
        assertEquals("true", url.queryParameter("id_token_add_issuer"))
        assertEquals("true", url.queryParameter("id_token_add_organizations"))
        assertEquals("true", url.queryParameter("codex_cli_simplified_flow"))
        assertEquals("codex_cli_rs", url.queryParameter("originator"))
        assertEquals("state-xyz", url.queryParameter("state"))
        assertNull(url.queryParameter("prompt"))
        assertFalse(url.toString().contains(attempt.verifier))

        val switchUrl = ChatGptOAuth.buildAuthorizeUrl(attempt.copy(selectAccount = true)).toHttpUrl()
        assertEquals("select_account", switchUrl.queryParameter("prompt"))
    }

    @Test fun callbackQueryValidatesStateDuplicatesAndErrors() {
        val state = "expected-state"
        val ok = ChatGptOAuth.parseCallbackQuery("code=abc&state=$state&iss=https%3A%2F%2Fauth.openai.com", state)
        assertTrue(ok is CallbackResult.Code)
        assertEquals("abc", (ok as CallbackResult.Code).value)
        assertFalse(ok.toString().contains("abc"))

        assertTrue(ChatGptOAuth.parseCallbackQuery("code=abc&state=wrong", state) is CallbackResult.StateMismatch)
        assertTrue(ChatGptOAuth.parseCallbackQuery("code=abc", state) is CallbackResult.Invalid)
        assertTrue(ChatGptOAuth.parseCallbackQuery("state=$state", state) is CallbackResult.Invalid)
        assertTrue(ChatGptOAuth.parseCallbackQuery("code=&state=$state", state) is CallbackResult.Invalid)
        assertTrue(ChatGptOAuth.parseCallbackQuery("code=a+b&state=$state", state) is CallbackResult.Invalid)
        assertTrue(ChatGptOAuth.parseCallbackQuery("code=a&code=b&state=$state", state) is CallbackResult.Invalid)
        assertTrue(ChatGptOAuth.parseCallbackQuery("code=a&state=$state&state=$state", state) is CallbackResult.Invalid)
        assertTrue(ChatGptOAuth.parseCallbackQuery("code=a&state=$state&iss=https://evil.invalid", state) is CallbackResult.Invalid)
        assertTrue(ChatGptOAuth.parseCallbackQuery("code=a&state=$state&error=server_error", state) is CallbackResult.Invalid)

        val denied = ChatGptOAuth.parseCallbackQuery("error=access_denied&state=$state", state)
        assertEquals(CallbackResult.Error("access_denied", null), denied)
        val failed = ChatGptOAuth.parseCallbackQuery("error=server_error&error_description=Try+again&state=$state", state)
        assertEquals(CallbackResult.Error("server_error", "Try again"), failed)
        assertTrue(
            ChatGptOAuth.parseCallbackQuery("error=access_denied&state=wrong", state) is CallbackResult.StateMismatch,
        )
    }

    @Test fun manualCallbackMatchesDesktopRulesAndValidatesState() {
        val expected = "state-123"
        val validInputs = listOf(
            "http://localhost:1455/auth/callback?code=code-abc&state=state-123",
            "  http://localhost:1455/auth/callback?state=state-123&code=code-abc  \n",
            "http://127.0.0.1:1455/auth/callback?code=code-abc&state=state-123",
            "https://localhost:1455/auth/callback?code=code-abc&state=state-123",
            "localhost:1455/auth/callback?code=code-abc&state=state-123",
            "127.0.0.1:1455/auth/callback?code=code-abc&state=state-123",
            "[::1]:1455/auth/callback?code=code-abc&state=state-123",
            "/auth/callback?code=code-abc&state=state-123",
            "?code=code-abc&state=state-123",
            "code=code-abc&state=state-123",
            "http://localhost:1455/auth/callback?code=code-abc&state=state-123#fragment",
        )
        for (input in validInputs) {
            val parsed = ChatGptOAuth.parseManualCallback(input, expected)
            assertTrue("expected Code for $input, got $parsed", parsed is CallbackResult.Code)
            assertEquals("code-abc", (parsed as CallbackResult.Code).value)
        }
        val encoded = ChatGptOAuth.parseManualCallback(
            "http://localhost:1455/auth/callback?code=a%2Bb%3D&state=state-123",
            expected,
        )
        assertEquals("a+b=", (encoded as CallbackResult.Code).value)

        assertTrue(ChatGptOAuth.parseManualCallback("code=code-abc&state=wrong", expected) is CallbackResult.StateMismatch)
        assertTrue(
            ChatGptOAuth.parseManualCallback("http://localhost:1455/auth/callback?code=code-abc&state=wrong", expected)
                is CallbackResult.StateMismatch,
        )
        for (invalid in listOf(
            "",
            "   ",
            "http://localhost:1455/auth/callback?code=only",
            "state=state-123",
            "http://localhost:1455/other?code=x&state=state-123",
            "http://localhost:1455/auth/callback/extra?code=x&state=state-123",
            "ftp://localhost:1455/auth/callback?code=x&state=state-123",
            "code=has space&state=state-123",
            "code=x&state=state-123\ncode=y",
            "code=%ZZ&state=state-123",
        )) {
            assertTrue("expected Invalid for <$invalid>", ChatGptOAuth.parseManualCallback(invalid, expected) is CallbackResult.Invalid)
        }
        assertEquals(
            CallbackResult.Error("access_denied", "User cancelled"),
            ChatGptOAuth.parseManualCallback(
                "http://localhost:1455/auth/callback?error=access_denied&error_description=User+cancelled&state=state-123",
                expected,
            ),
        )
    }

    @Test fun jwtProfileAndCredentialParsingRedactsSecrets() {
        val token = jwt()
        val profile = parseJwtProfile(token)
        assertEquals("acct-test-123", profile?.accountId)
        assertEquals("promax", profile?.planType)
        assertEquals(1_900_000_000L, profile?.exp)
        assertEquals("dev@example.com", profile?.email)
        assertNull(parseJwtProfile("not-a-jwt"))
        assertNull(parseJwtProfile(""))

        val flat = AuthManager.parse("""{"access_token":"$token","refresh_token":"rt-secret","id_token":"$token"}""")
        assertEquals("acct-test-123", flat.accountId)
        assertEquals("promax", flat.planType)
        assertEquals("dev@example.com", flat.email)
        assertEquals(1_900_000_000L, flat.expiresAt)
        assertEquals(token, flat.idToken)

        val nested = AuthManager.parse(
            """{"tokens":{"access_token":"$token","account_id":"acct-override","plan_type":"pro"},"last_refresh":"2026-01-01T00:00:00Z"}""",
        )
        assertEquals("acct-override", nested.accountId)
        assertEquals("pro", nested.planType)

        val creds = flat.copy(accessToken = token, refreshToken = "rt-super-secret", idToken = token)
        val rendered = creds.toString()
        assertFalse(rendered.contains(token))
        assertFalse(rendered.contains("rt-super-secret"))
        assertTrue(rendered.contains("acct-test-123"))
    }

    @Test fun expiryUsesSixtySecondSkew() {
        val creds = Credentials("at", "rt", "acct", expiresAt = 1000L, planType = "plus", proxy = null)
        assertFalse(creds.isExpired(939L))
        assertTrue(creds.isExpired(940L))
        assertTrue(creds.isExpired(1200L))
        assertFalse(creds.copy(expiresAt = 0L).isExpired(99999L))
    }

    @Test fun tokenExchangeWithMockWebServerSendsPkceAndParsesCredentials() {
        MockWebServer().use { server ->
            val access = jwt(accountId = "acct-web", plan = "plus", email = null)
            val id = jwt(accountId = "acct-web", plan = "plus", email = "user@example.com")
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    JSONObject()
                        .put("access_token", access)
                        .put("refresh_token", "refresh-1")
                        .put("id_token", id)
                        .put("expires_in", 3600)
                        .toString(),
                ),
            )
            server.start()
            val attempt = OAuthAttempt(1000L, "s", "v")
            val creds = ChatGptOAuth.exchangeCode(
                OkHttpClient(), attempt, "auth-code-1",
                tokenEndpoint = server.url("/oauth/token").toString(),
                nowSec = 5000L,
            )
            val recorded = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("POST", recorded.method)
            val fields = recorded.body.readUtf8().split('&').associate {
                val (k, v) = it.split('=', limit = 2)
                k to ChatGptOAuth.formDecode(v)
            }
            assertEquals("authorization_code", fields["grant_type"])
            assertEquals(ChatGptOAuth.CLIENT_ID, fields["client_id"])
            assertEquals("auth-code-1", fields["code"])
            assertEquals(ChatGptOAuth.DEFAULT_REDIRECT_URI, fields["redirect_uri"])
            assertEquals("v", fields["code_verifier"])
            assertFalse(fields.containsKey("client_secret"))

            assertEquals("acct-web", creds.accountId)
            assertEquals("plus", creds.planType)
            assertEquals("user@example.com", creds.email)
            assertEquals("refresh-1", creds.refreshToken)
            assertEquals(id, creds.idToken)
            assertEquals(8600L, creds.expiresAt)
        }
    }

    @Test fun tokenExchangeFailuresNeverLeakCodesOrBodies() {
        MockWebServer().use { server ->
            server.start()
            val endpoint = server.url("/oauth/token").toString()
            val attempt = OAuthAttempt(1000L, "s", "v")
            for ((status, body, expected) in listOf(
                Triple(400, """{"error":"invalid_grant","error_description":"secret-detail"}""", OAuthFailure.REAUTH_REQUIRED),
                Triple(401, "secret-body", OAuthFailure.REAUTH_REQUIRED),
                Triple(500, "secret-server", OAuthFailure.TRANSIENT),
                Triple(200, """{"refresh_token":"only-refresh"}""", OAuthFailure.TRANSIENT),
                Triple(200, """{"access_token":"opaque-without-claims"}""", OAuthFailure.TRANSIENT),
            )) {
                server.enqueue(MockResponse().setResponseCode(status).setBody(body))
                val thrown = assertThrows(OAuthException::class.java) {
                    ChatGptOAuth.exchangeCode(OkHttpClient(), attempt, "secret-code", tokenEndpoint = endpoint)
                }
                assertEquals(expected, thrown.failure)
                val msg = thrown.message.orEmpty()
                assertFalse(msg.contains("secret-code"))
                assertFalse(msg.contains("secret-detail"))
                assertFalse(msg.contains("secret-body"))
                assertFalse(msg.contains("only-refresh"))
            }
        }
    }

    @Test fun sessionRefresherSkipsFreshAndRotatesExpiringTokens() {
        MockWebServer().use { server ->
            val now = 10_000L
            val newAccess = jwt(accountId = "acct-1", plan = "promax", exp = now + 7200, email = "a@example.com")
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    JSONObject().put("access_token", newAccess).put("expires_in", 7200).toString(),
                ),
            )
            server.start()
            var stored: Credentials? = Credentials(
                accessToken = jwt(accountId = "acct-1", plan = "promax", exp = now + 3600),
                refreshToken = "rt-old",
                accountId = "acct-1",
                expiresAt = now + 3600,
                planType = "promax",
                proxy = null,
                idToken = "id-old",
                email = "a@example.com",
            )
            val refresher = SessionRefresher(
                tokenEndpoint = server.url("/oauth/token").toString(),
                nowSec = { now },
            )
            val fresh = refresher.ensureFresh({ stored }, { stored = it }, null)
            assertTrue(fresh is RefreshOutcome.Fresh)
            assertEquals(0, server.requestCount)

            stored = stored!!.copy(expiresAt = now + 30)
            val rotated = refresher.ensureFresh({ stored }, { stored = it }, null)
            assertTrue(rotated is RefreshOutcome.Refreshed)
            assertEquals(1, server.requestCount)
            val request = server.takeRequest(2, TimeUnit.SECONDS)!!
            val body = request.body.readUtf8()
            assertTrue(body.contains("grant_type=refresh_token"))
            assertTrue(body.contains("refresh_token=rt-old"))
            assertTrue(body.contains("client_id=${ChatGptOAuth.CLIENT_ID}"))
            assertEquals(newAccess, stored!!.accessToken)
            assertEquals("rt-old", stored!!.refreshToken)
            assertEquals("id-old", stored!!.idToken)
            assertEquals(now + 7200, stored!!.expiresAt)
        }
    }

    @Test fun sessionRefresherStopsOnInvalidGrantAndPreservesSessionOnTransientErrors() {
        MockWebServer().use { server ->
            server.start()
            val now = 20_000L
            val expired = Credentials("old-at", "bad-rt", "acct-1", now - 10, "plus", null)
            var stored: Credentials? = expired
            val refresher = SessionRefresher(
                tokenEndpoint = server.url("/oauth/token").toString(),
                nowSec = { now },
            )

            val noRefresh = refresher.ensureFresh({ expired.copy(refreshToken = null) }, { stored = it }, null)
            assertTrue(noRefresh is RefreshOutcome.ReauthRequired)
            assertEquals(0, server.requestCount)

            server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":"invalid_grant"}"""))
            val rejected = refresher.ensureFresh({ stored }, { stored = it }, null)
            assertTrue(rejected is RefreshOutcome.ReauthRequired)
            assertEquals(1, server.requestCount)
            assertEquals("old-at", stored!!.accessToken)

            server.enqueue(MockResponse().setResponseCode(503).setBody("unavailable"))
            val unavailable = refresher.ensureFresh({ stored }, { stored = it }, null)
            assertTrue(unavailable is RefreshOutcome.TransientFailure)
            assertEquals("old-at", stored!!.accessToken)

            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
            val offline = refresher.ensureFresh({ stored }, { stored = it }, null)
            assertTrue(offline is RefreshOutcome.TransientFailure)
            assertEquals("old-at", stored!!.accessToken)

            val badProxy = refresher.ensureFresh({ stored }, { stored = it }, "http://user@bad")
            assertTrue(badProxy is RefreshOutcome.TransientFailure)
        }
    }

    @Test fun sessionRefresherSerializesConcurrentRefreshToAvoidRotatedTokenRace() {
        MockWebServer().use { server ->
            val now = 25_000L
            val newAccess = jwt(accountId = "acct-1", plan = "pro", exp = now + 3600)
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    JSONObject().put("access_token", newAccess).put("refresh_token", "rt-rotated").toString(),
                ),
            )
            server.start()
            var stored: Credentials? = Credentials("old-at", "rt-initial", "acct-1", now - 1, "pro", null)
            val lock = Any()
            val refresher = SessionRefresher(
                tokenEndpoint = server.url("/oauth/token").toString(),
                nowSec = { now },
            )
            val startGate = java.util.concurrent.CountDownLatch(1)
            val outcomes = java.util.Collections.synchronizedList(mutableListOf<RefreshOutcome>())
            val threads = (1..4).map {
                Thread {
                    startGate.await()
                    val result = refresher.ensureFresh(
                        load = { synchronized(lock) { stored } },
                        save = { updated -> synchronized(lock) { stored = updated } },
                        proxy = null,
                    )
                    outcomes.add(result)
                }.apply { start() }
            }
            startGate.countDown()
            threads.forEach { it.join(5000) }
            assertEquals(4, outcomes.size)
            assertEquals(1, server.requestCount)
            assertEquals("rt-rotated", synchronized(lock) { stored!!.refreshToken })
            assertTrue(outcomes.all { it is RefreshOutcome.Fresh || it is RefreshOutcome.Refreshed })
        }
    }

    @Test fun sessionRefresherDoesNotOverwriteConcurrentAccountSwitch() {
        MockWebServer().use { server ->
            val now = 30_000L
            val refreshedOld = jwt(accountId = "acct-old", plan = "plus", exp = now + 3600)
            server.enqueue(MockResponse().setResponseCode(200).setBody(
                JSONObject().put("access_token", refreshedOld).put("refresh_token", "rt-old-new").toString(),
            ))
            server.start()
            var stored: Credentials? = Credentials("old-at", "rt-old", "acct-old", now - 1, "plus", null)
            val refresher = SessionRefresher(
                tokenEndpoint = server.url("/oauth/token").toString(),
                nowSec = { now },
                clientFactory = {
                    OkHttpClient.Builder().addInterceptor { chain ->
                        stored = Credentials("new-at", "rt-new", "acct-new", now + 3600, "promax", null)
                        chain.proceed(chain.request())
                    }.build()
                },
            )
            val outcome = refresher.ensureFresh({ stored }, { stored = it }, null)
            assertTrue(outcome is RefreshOutcome.Refreshed)
            assertEquals("acct-new", stored!!.accountId)
            assertEquals("new-at", stored!!.accessToken)
        }
    }

    private class JvmAesGcmCipher : TokenCipher {
        private var key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        var cleared = false

        override fun encrypt(plaintext: ByteArray, aad: ByteArray): ByteArray {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            cipher.updateAAD(aad)
            return cipher.iv + cipher.doFinal(plaintext)
        }

        override fun decrypt(ciphertext: ByteArray, aad: ByteArray): ByteArray {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, ciphertext, 0, 12))
            cipher.updateAAD(aad)
            return cipher.doFinal(ciphertext, 12, ciphertext.size - 12)
        }

        override fun clear() {
            cleared = true
            key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        }
    }

    private class MemoryStorage : TokenStore.Storage {
        val map = mutableMapOf<String, String>()
        override fun get(key: String): String? = map[key]
        override fun put(key: String, value: String?): Boolean {
            if (value == null) map.remove(key) else map[key] = value
            return true
        }
    }

    @Test fun tokenStoreEncryptsSessionAndPendingAttemptWithAesGcm() {
        val storage = MemoryStorage()
        val cipher = JvmAesGcmCipher()
        val store = TokenStore(storage, cipher)
        val access = jwt(accountId = "acct-enc", plan = "pro", email = "enc@example.com")
        val creds = Credentials(
            accessToken = access,
            refreshToken = "refresh-secret",
            accountId = "acct-enc",
            expiresAt = 1_800_000_000L,
            planType = "pro",
            proxy = null,
            idToken = access,
            email = "enc@example.com",
        )
        store.saveSession(creds)
        val raw = storage.map["session"]!!
        assertFalse(raw.contains(access))
        assertFalse(raw.contains("refresh-secret"))
        assertFalse(raw.contains("acct-enc"))

        val loaded = store.loadSession()!!
        assertEquals(creds.accessToken, loaded.accessToken)
        assertEquals(creds.refreshToken, loaded.refreshToken)
        assertEquals(creds.idToken, loaded.idToken)
        assertEquals(creds.accountId, loaded.accountId)
        assertEquals(creds.expiresAt, loaded.expiresAt)
        assertEquals(creds.planType, loaded.planType)
        assertEquals(creds.email, loaded.email)

        val wrongNamespace = TokenStore(storage, cipher, namespace = "other")
        assertNull(wrongNamespace.loadSession())

        val tampered = Base64.getDecoder().decode(raw)
        tampered[tampered.lastIndex] = (tampered.last().toInt() xor 0x01).toByte()
        storage.map["session"] = Base64.getEncoder().encodeToString(tampered)
        assertNull(store.loadSession())

        val attempt = ChatGptOAuth.newAttempt(1234L, selectAccount = true)
        store.savePending(attempt)
        assertFalse(storage.map["pending"]!!.contains(attempt.verifier))
        val restored = store.loadPending()!!
        assertEquals(attempt.state, restored.state)
        assertEquals(attempt.verifier, restored.verifier)
        assertEquals(attempt.redirectUri, restored.redirectUri)
        assertTrue(restored.selectAccount)
        assertTrue(store.clearPending())
        assertNull(store.loadPending())

        assertArrayEquals(
            cipher.decrypt(cipher.encrypt("hello".toByteArray(), "aad".toByteArray()), "aad".toByteArray()),
            "hello".toByteArray(),
        )
        assertTrue(store.clear())
        assertTrue(cipher.cleared)
        assertTrue(storage.map.isEmpty())
    }
}
