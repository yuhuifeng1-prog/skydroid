package com.skyphone.overlay.net

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsIntent
import com.skyphone.overlay.OverlayLog
import com.skyphone.overlay.service.SignInService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.IOException
import kotlin.coroutines.resume

class SignIn private constructor(private val context: Context) {
    companion object {
        const val ACTION_RETURN = "com.skyphone.overlay.SIGN_IN_RETURN"
        const val CALLBACK_SCHEME = "skydroid"
        const val CALLBACK_HOST = "auth"

        private var instance: SignIn? = null
        fun get(context: Context): SignIn = instance ?: SignIn(context.applicationContext).also { instance = it }
        fun peek(): SignIn? = instance

        fun isAuthReturn(intent: Intent?): Boolean {
            if (intent == null) return false
            if (intent.action == ACTION_RETURN) return true
            val data = intent.data
            return intent.action == Intent.ACTION_VIEW && data != null &&
                data.scheme == CALLBACK_SCHEME && data.host == CALLBACK_HOST
        }
    }

    private val store = TokenStore.create(context)
    private val prefs = context.getSharedPreferences("skyphone_prefs", Context.MODE_PRIVATE)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val refresher = SessionRefresher()
    private var pending: OAuthAttempt? = store.loadPending()
    private var loopback: LoopbackServer? = null
    private var exchangeJob: Job? = null
    private var refreshJob: Job? = null
    private val refreshWaiters = mutableListOf<(RefreshOutcome) -> Unit>()
    private var completed: Boolean = false
    private var completedValue: Boolean = false

    val waiting: Boolean get() = pending != null
    val exchanging: Boolean get() = exchangeJob?.isActive == true
    val refreshing: Boolean get() = refreshJob?.isActive == true
    val loopbackActive: Boolean get() = loopback?.let { !it.isClosed } == true

    var message: String = ""
        private set

    var onResult: ((Boolean) -> Unit)? = null
        set(value) {
            field = value
            if (completed && value != null) {
                val result = completedValue
                completed = false
                value(result)
            }
        }

    var onStateChanged: (() -> Unit)? = null

    private fun notifyState() {
        onStateChanged?.invoke()
    }

    private fun currentProxy(): String = prefs.getString("http_proxy", "").orEmpty()

    fun start(activity: Activity, selectAccount: Boolean = false) {
        if (exchanging) return
        closeLoopback()
        SignInService.stop(context)
        completed = false
        val attempt = ChatGptOAuth.newAttempt(selectAccount = selectAccount)
        val persisted = runCatching {
            store.clearPending()
            store.savePending(attempt)
        }.onFailure {
            OverlayLog.e("保存待处理登录请求失败")
        }.isSuccess
        if (!persisted) {
            message = "无法访问系统安全存储，请检查设备锁屏设置后重试"
            notifyState()
            return
        }
        pending = attempt
        message = ""
        runCatching { SignInService.start(context) }.onFailure {
            OverlayLog.w("登录前台服务未能启动，继续使用回环与手动粘贴")
        }
        try {
            val server = LoopbackServer(
                expectedState = attempt.state,
                onResult = { result -> mainHandler.post { onLoopbackResult(result) } },
                onTimeout = { mainHandler.post { expirePending() } },
            )
            loopback = server
            server.start()
        } catch (_: IOException) {
            loopback = null
            message = "本机 ${ChatGptOAuth.DEFAULT_PORT} 端口被占用，已切换为手动粘贴：完成浏览器授权后，复制地址栏完整链接到下方提交。"
        }
        notifyState()
        runCatching {
            val uri = Uri.parse(ChatGptOAuth.buildAuthorizeUrl(attempt))
            val browser = CustomTabsClient.getPackageName(activity, emptyList())
            if (browser != null) {
                runCatching {
                    val tab = CustomTabsIntent.Builder().build()
                    tab.intent.setPackage(browser)
                    tab.launchUrl(activity, uri)
                }.onFailure {
                    activity.startActivity(Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE))
                }
            } else {
                activity.startActivity(Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE))
            }
        }.onFailure {
            cancel("无法打开浏览器，请确认已安装可用浏览器后重试")
        }
    }

    fun submitManual(raw: String) {
        if (exchanging) return
        val attempt = pending
        if (attempt == null) {
            message = "请先点击「使用 ChatGPT 登录」发起授权"
            notifyState()
            return
        }
        if (!attempt.isValid(System.currentTimeMillis())) {
            expirePending()
            return
        }
        when (val result = ChatGptOAuth.parseManualCallback(raw, attempt.state)) {
            is CallbackResult.Code -> beginExchange(attempt, result.value)
            is CallbackResult.Error -> finishAttempt(describeError(result))
            is CallbackResult.StateMismatch -> {
                message = "回调校验失败：${result.reason}"
                notifyState()
            }
            is CallbackResult.Invalid -> {
                message = result.reason
                notifyState()
            }
        }
    }

    private fun onLoopbackResult(result: CallbackResult) {
        closeLoopback()
        val attempt = pending ?: return
        if (!attempt.isValid(System.currentTimeMillis())) {
            expirePending()
            return
        }
        when (result) {
            is CallbackResult.Code -> beginExchange(attempt, result.value)
            is CallbackResult.Error -> finishAttempt(describeError(result))
            else -> Unit
        }
    }

    private fun beginExchange(attempt: OAuthAttempt, code: String) {
        closeLoopback()
        pending = null
        runCatching { store.clearPending() }
        message = "正在完成登录…"
        notifyState()
        val proxy = currentProxy()
        exchangeJob = scope.launch {
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        val client = SessionRefresher.authHttpClient(proxy)
                        ChatGptOAuth.exchangeCode(client, attempt, code)
                    }
                }
                ensureActive()
                exchangeJob = null
                SignInService.stop(context)
                val creds = result.getOrNull()
                val saved = creds != null && AuthManager.saveSession(context, creds)
                message = when {
                    saved -> "已登录 ChatGPT"
                    creds != null -> "无法加密保存登录凭据，请检查设备锁屏设置后重试"
                    else -> describeExchangeFailure(result.exceptionOrNull())
                }
                deliverResult(saved)
        }
    }

    private fun describeExchangeFailure(error: Throwable?): String {
        OverlayLog.e("浏览器登录兑换失败 (${error?.javaClass?.simpleName ?: "unknown"})")
        return when (error) {
            is OAuthException -> when (error.failure) {
                OAuthFailure.REAUTH_REQUIRED -> "授权已失效，请重新登录"
                else -> error.message ?: "登录失败，请检查网络后重试"
            }
            is IllegalArgumentException -> "代理地址无效，请检查网络设置"
            else -> "登录失败，请检查网络后重试"
        }
    }

    private fun describeError(result: CallbackResult.Error): String {
        if (result.error == "access_denied") return "已取消授权"
        val detail = result.description
            ?.replace(Regex("[\\p{Cntrl}]"), " ")
            ?.trim()
            ?.take(200)
        val safeError = result.error.take(100)
        return if (detail.isNullOrEmpty()) "授权失败：$safeError" else "授权失败：$safeError（$detail）"
    }

    private fun deliverResult(success: Boolean) {
        val callback = onResult
        if (callback != null) {
            completed = false
            callback(success)
        } else {
            completedValue = success
            completed = true
        }
        notifyState()
    }

    fun cancel(reason: String = "已取消登录") {
        completed = false
        exchangeJob?.cancel()
        exchangeJob = null
        closeLoopback()
        SignInService.stop(context)
        pending = null
        runCatching { store.clearPending() }
        message = reason
        notifyState()
    }

    private fun finishAttempt(reason: String) {
        completed = false
        closeLoopback()
        SignInService.stop(context)
        pending = null
        runCatching { store.clearPending() }
        message = reason
        notifyState()
    }

    private fun closeLoopback() {
        loopback?.close()
        loopback = null
    }

    fun expirePending() {
        val attempt = pending
        if (attempt != null && !exchanging && !attempt.isValid(System.currentTimeMillis())) {
            finishAttempt("登录请求已过期，请重新点击「使用 ChatGPT 登录」")
        }
    }

    fun onServiceTimeout() {
        expirePending()
    }

    fun onServiceDestroyed() {
        if (pending != null && !exchanging && loopback != null) {
            closeLoopback()
            message = "后台回调监听已停止。若已完成授权，请复制浏览器地址栏完整链接在下方手动粘贴。"
            notifyState()
        }
    }

    fun logout(): Boolean {
        cancel("")
        message = ""
        return AuthManager.clearSession(context)
    }

    suspend fun awaitFreshSession(): RefreshOutcome = suspendCancellableCoroutine { continuation ->
        ensureFreshSession { outcome ->
            if (continuation.isActive) continuation.resume(outcome)
        }
    }

    fun ensureFreshSession(onComplete: (RefreshOutcome) -> Unit) {
        refreshWaiters.add(onComplete)
        if (refreshJob?.isActive == true) return
        val proxy = currentProxy()
        refreshJob = scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCatching {
                    refresher.ensureFresh(
                        load = { AuthManager.load(context) },
                        save = { AuthManager.saveSession(context, it) },
                        proxy = proxy,
                    )
                }.getOrElse { error ->
                    if (error is CancellationException) throw error
                    RefreshOutcome.TransientFailure("刷新登录状态失败，请稍后重试")
                }
            }
            ensureActive()
            refreshJob = null
            val waiters = refreshWaiters.toList()
            refreshWaiters.clear()
            for (waiter in waiters) waiter(outcome)
            notifyState()
        }
    }
}
