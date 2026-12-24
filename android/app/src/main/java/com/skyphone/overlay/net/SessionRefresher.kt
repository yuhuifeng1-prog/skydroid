package com.skyphone.overlay.net

import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

sealed interface RefreshOutcome {
    data class Fresh(val creds: Credentials) : RefreshOutcome
    data class Refreshed(val creds: Credentials) : RefreshOutcome
    data class ReauthRequired(val message: String) : RefreshOutcome
    data class TransientFailure(val message: String) : RefreshOutcome
}

class SessionRefresher(
    private val tokenEndpoint: String = ChatGptOAuth.TOKEN_URL,
    private val nowSec: () -> Long = { System.currentTimeMillis() / 1000 },
    private val clientFactory: (String?) -> OkHttpClient = { proxy -> authHttpClient(proxy) },
) {
    fun ensureFresh(load: () -> Credentials?, save: (Credentials) -> Unit, proxy: String?): RefreshOutcome {
        val initial = load() ?: return RefreshOutcome.ReauthRequired("请重新登录")
        if (!initial.isExpired(nowSec())) return RefreshOutcome.Fresh(initial)
        synchronized(REFRESH_LOCK) {
            val creds = load() ?: return RefreshOutcome.ReauthRequired("请重新登录")
            if (!creds.isExpired(nowSec())) return RefreshOutcome.Fresh(creds)
            if (creds.refreshToken.isNullOrBlank()) {
                return RefreshOutcome.ReauthRequired("登录已过期，请重新登录")
            }
            val client = try {
                clientFactory(proxy)
            } catch (_: IllegalArgumentException) {
                return RefreshOutcome.TransientFailure("代理地址无效，请检查网络设置")
            }
            return try {
                val updated = ChatGptOAuth.refresh(client, creds, tokenEndpoint = tokenEndpoint, nowSec = nowSec())
                val current = load()
                if (current != null && current.accountId == creds.accountId) {
                    save(updated)
                }
                RefreshOutcome.Refreshed(updated)
            } catch (e: OAuthException) {
                if (e.failure == OAuthFailure.REAUTH_REQUIRED) {
                    RefreshOutcome.ReauthRequired("登录已失效，请重新登录")
                } else {
                    RefreshOutcome.TransientFailure(e.message ?: "刷新登录失败，请稍后重试")
                }
            }
        }
    }

    companion object {
        private val REFRESH_LOCK = Any()

        fun authHttpClient(proxy: String?): OkHttpClient = SkydiveApi.buildClient(proxy).newBuilder()
            .retryOnConnectionFailure(false)
            .callTimeout(20, TimeUnit.SECONDS)
            .build()
    }
}
