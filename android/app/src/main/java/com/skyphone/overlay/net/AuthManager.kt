package com.skyphone.overlay.net

import android.content.Context
import com.skyphone.overlay.OverlayLog
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.Base64

data class Credentials(
    val accessToken: String,
    val refreshToken: String?,
    val accountId: String,
    val expiresAt: Long,
    val planType: String?,
    val proxy: String?,
    val idToken: String? = null,
    val email: String? = null,
) {
    fun isExpired(nowSec: Long = System.currentTimeMillis() / 1000): Boolean =
        expiresAt > 0 && nowSec >= expiresAt - REFRESH_SKEW_SEC

    override fun toString(): String =
        "Credentials(accessToken=[REDACTED], refreshToken=${refreshToken?.let { "[REDACTED]" }}, " +
            "idToken=${idToken?.let { "[REDACTED]" }}, accountId=$accountId, expiresAt=$expiresAt, " +
            "planType=$planType, email=$email, proxy=$proxy)"

    companion object {
        const val REFRESH_SKEW_SEC = 60L
    }
}

object AuthManager {
    private const val AUTH_FILE = "auth.json"
    private const val DEBUG_AUTH_FILE = "debug_auth.json"
    private fun files(dir: File) = listOf(File(dir, AUTH_FILE), File(dir, DEBUG_AUTH_FILE))

    private fun vault(context: Context): TokenStore = TokenStore.create(context)

    internal fun clearSession(dir: File): Boolean {
        val removed = files(dir).map { !it.exists() || it.delete() }.all { it }
        if (removed) OverlayLog.lastRedactedSecret = null
        return removed
    }

    fun saveSession(context: Context, creds: Credentials): Boolean {
        return runCatching {
            vault(context).saveSession(creds)
            clearSession(context.filesDir)
            OverlayLog.lastRedactedSecret = creds.accessToken
            true
        }.onFailure {
            OverlayLog.e("保存加密登录凭据失败")
        }.getOrDefault(false)
    }

    fun clearSession(context: Context): Boolean {
        val vaultCleared = runCatching { vault(context).clear() }.getOrDefault(false)
        val legacyCleared = clearSession(context.filesDir)
        OverlayLog.lastRedactedSecret = null
        return vaultCleared && legacyCleared
    }

    internal fun migratedProxy(hasCustomEndpoint: Boolean, currentProxy: String?, legacyProxy: String?): String? =
        when {
            !hasCustomEndpoint && currentProxy != null -> null
            currentProxy != null -> currentProxy
            else -> legacyProxy.orEmpty().takeIf(SkydiveApi::validProxy).orEmpty()
        }

    fun migrateNetwork(context: Context) {
        val prefs = context.getSharedPreferences("skyphone_prefs", Context.MODE_PRIVATE)
        val migrated = migratedProxy(
            hasCustomEndpoint = prefs.contains("sd_url"),
            currentProxy = prefs.getString("http_proxy", null),
            legacyProxy = load(context)?.proxy,
        ) ?: return
        prefs.edit().remove("sd_url").putString("http_proxy", migrated).apply()
    }

    fun load(context: Context): Credentials? {
        val encrypted = runCatching { vault(context).loadSession() }.getOrNull()
        if (encrypted != null) {
            OverlayLog.lastRedactedSecret = encrypted.accessToken
            return encrypted
        }
        val internal = files(context.filesDir).firstOrNull { it.isFile } ?: return null
        return runCatching { parse(internal.readText()) }
            .onSuccess { creds ->
                OverlayLog.lastRedactedSecret = creds.accessToken
            }
            .onFailure { OverlayLog.e("解析凭证失败") }
            .getOrNull()
    }

    fun parse(raw: String): Credentials {
        val root = JSONObject(raw)
        val tokens = root.optJSONObject("tokens") ?: root
        val accessToken = tokens.optString("access_token").trim()
        require(accessToken.isNotEmpty() && !tokens.isNull("access_token")) { "missing access_token" }
        val refreshToken = tokens.optString("refresh_token").trim().ifEmpty { null }
        val idToken = tokens.optString("id_token").trim().ifEmpty { null }
        val accessClaims = parseJwtProfile(accessToken)
        val idClaims = idToken?.let(::parseJwtProfile)
        val accountId = tokens.optString("account_id").trim().ifEmpty { null }
            ?: accessClaims?.accountId
            ?: idClaims?.accountId
            ?: root.optString("account_ref").trim().ifEmpty { null }
            ?: error("missing account_id")
        val planType = tokens.optString("plan_type").trim().ifEmpty { null }
            ?: accessClaims?.planType
            ?: idClaims?.planType
        val expiresAt = if (tokens.has("expires_at")) tokens.optLong("expires_at", 0L)
            .takeIf { it > 0 }
            ?: accessClaims?.exp ?: idClaims?.exp ?: 0L
        else accessClaims?.exp ?: idClaims?.exp ?: 0L
        val email = tokens.optString("email").trim().ifEmpty { null }
            ?: root.optString("email").trim().ifEmpty { null }
            ?: idClaims?.email
            ?: accessClaims?.email
        val proxy = root.optString("proxy").trim().ifEmpty { null }
        return Credentials(
            accessToken = accessToken,
            refreshToken = refreshToken,
            accountId = accountId,
            expiresAt = expiresAt,
            planType = planType,
            proxy = proxy,
            idToken = idToken,
            email = email,
        )
    }
}

internal data class JwtProfile(
    val accountId: String?,
    val planType: String?,
    val exp: Long?,
    val email: String?,
)

internal fun parseJwtProfile(token: String): JwtProfile? {
    if (token.isBlank()) return null
    val parts = token.split('.')
    if (parts.size < 2) return null
    return runCatching {
        var encoded = parts[1]
        val remainder = encoded.length % 4
        if (remainder > 0) encoded += "=".repeat(4 - remainder)
        val payload = String(Base64.getUrlDecoder().decode(encoded), StandardCharsets.UTF_8)
        val json = JSONObject(payload)
        val auth = json.optJSONObject("https://api.openai.com/auth")
        JwtProfile(
            accountId = auth?.optString("chatgpt_account_id")?.trim()?.takeIf { it.isNotEmpty() },
            planType = auth?.optString("chatgpt_plan_type")?.trim()?.takeIf { it.isNotEmpty() },
            exp = json.optLong("exp").takeIf { it > 0 },
            email = json.optString("email").trim().takeIf { it.isNotEmpty() },
        )
    }.getOrNull()
}
