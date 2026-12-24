package com.skyphone.overlay.net

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

interface TokenCipher {
    fun encrypt(plaintext: ByteArray, aad: ByteArray): ByteArray
    fun decrypt(ciphertext: ByteArray, aad: ByteArray): ByteArray
    fun clear()
}

class KeyStoreTokenCipher(
    private val alias: String = KEY_ALIAS,
    private val keyStoreProvider: () -> KeyStore = {
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    },
) : TokenCipher {
    private fun secretKey(create: Boolean): SecretKey {
        val store = keyStoreProvider()
        val existing = store.getKey(alias, null) as? SecretKey
        if (existing != null || !create) {
            return existing ?: throw IllegalStateException("Missing token encryption key")
        }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setUserAuthenticationRequired(false)
                .build(),
        )
        return generator.generateKey()
    }

    override fun encrypt(plaintext: ByteArray, aad: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey(create = true))
        cipher.updateAAD(aad)
        return cipher.iv + cipher.doFinal(plaintext)
    }

    override fun decrypt(ciphertext: ByteArray, aad: ByteArray): ByteArray {
        require(ciphertext.size > IV_BYTES + TAG_BYTES) { "Ciphertext too short" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secretKey(create = false), GCMParameterSpec(128, ciphertext, 0, IV_BYTES))
        cipher.updateAAD(aad)
        return cipher.doFinal(ciphertext, IV_BYTES, ciphertext.size - IV_BYTES)
    }

    override fun clear() {
        val store = keyStoreProvider()
        if (store.containsAlias(alias)) store.deleteEntry(alias)
    }

    companion object {
        const val KEY_ALIAS = "skyphone.chatgpt.oauth"
        private const val IV_BYTES = 12
        private const val TAG_BYTES = 16
    }
}

class TokenStore(
    private val storage: Storage,
    private val cipher: TokenCipher,
    private val namespace: String = "${ChatGptOAuth.CLIENT_ID}|${ChatGptOAuth.DEFAULT_REDIRECT_URI}",
) {
    interface Storage {
        fun get(key: String): String?
        fun put(key: String, value: String?): Boolean
    }

    class SharedPrefsStorage(private val prefs: SharedPreferences) : Storage {
        override fun get(key: String): String? = prefs.getString(key, null)
        override fun put(key: String, value: String?): Boolean =
            if (value == null) prefs.edit().remove(key).commit() else prefs.edit().putString(key, value).commit()
    }

    private fun aad(key: String) = "$namespace:$key".toByteArray(StandardCharsets.UTF_8)

    private fun writeJson(key: String, json: JSONObject) {
        val encrypted = cipher.encrypt(json.toString().toByteArray(StandardCharsets.UTF_8), aad(key))
        check(storage.put(key, Base64.getEncoder().encodeToString(encrypted)))
    }

    private fun readJson(key: String): JSONObject? {
        val raw = storage.get(key) ?: return null
        return runCatching {
            val bytes = Base64.getDecoder().decode(raw)
            JSONObject(String(cipher.decrypt(bytes, aad(key)), StandardCharsets.UTF_8))
        }.getOrNull()
    }

    fun saveSession(creds: Credentials) {
        val json = JSONObject()
            .put("access_token", creds.accessToken)
            .put("account_id", creds.accountId)
            .put("expires_at", creds.expiresAt)
        creds.refreshToken?.let { json.put("refresh_token", it) }
        creds.idToken?.let { json.put("id_token", it) }
        creds.planType?.let { json.put("plan_type", it) }
        creds.email?.let { json.put("email", it) }
        writeJson(SESSION_KEY, json)
    }

    fun loadSession(): Credentials? = readJson(SESSION_KEY)?.let { json ->
        runCatching { AuthManager.parse(json.toString()) }.getOrNull()
    }

    fun savePending(attempt: OAuthAttempt) {
        val json = JSONObject()
            .put("started_at", attempt.startedAtMs)
            .put("state", attempt.state)
            .put("verifier", attempt.verifier)
            .put("redirect_uri", attempt.redirectUri)
            .put("select_account", attempt.selectAccount)
        writeJson(PENDING_KEY, json)
    }

    fun loadPending(): OAuthAttempt? = readJson(PENDING_KEY)?.let { json ->
        runCatching {
            OAuthAttempt(
                startedAtMs = json.getLong("started_at"),
                state = json.getString("state"),
                verifier = json.getString("verifier"),
                redirectUri = json.optString("redirect_uri").ifEmpty { ChatGptOAuth.DEFAULT_REDIRECT_URI },
                selectAccount = json.optBoolean("select_account", false),
            )
        }.getOrNull()
    }

    fun clearPending(): Boolean = storage.put(PENDING_KEY, null)

    fun clear(): Boolean {
        val removed = storage.put(SESSION_KEY, null) && storage.put(PENDING_KEY, null)
        runCatching { cipher.clear() }
        return removed
    }

    companion object {
        const val PREFS_NAME = "skyphone.chatgpt.vault"
        private const val SESSION_KEY = "session"
        private const val PENDING_KEY = "pending"

        fun create(context: Context): TokenStore = TokenStore(
            storage = SharedPrefsStorage(context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)),
            cipher = KeyStoreTokenCipher(),
        )
    }
}
