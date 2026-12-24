package com.skyphone.overlay.ui

import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import com.skyphone.overlay.MainActivity
import com.skyphone.overlay.OverlayLog
import com.skyphone.overlay.Page
import com.skyphone.overlay.caption.CaptionActivity
import com.skyphone.overlay.caption.FloatingCaptions
import com.skyphone.overlay.caption.WakeWord
import com.skyphone.overlay.caption.WakeWordActivity
import com.skyphone.overlay.input.ControlInput
import com.skyphone.overlay.net.AuthManager
import com.skyphone.overlay.net.SkydiveApi
import com.skyphone.overlay.service.OverlayService

private fun LinearLayout.section(title: String) {
    put(context.label(title, 15, context.muted).apply { gravity = Gravity.START }, 26)
}

private fun LinearLayout.row(title: String, value: String = "", open: () -> Unit) {
    with(context) {
        put(stack(false).apply {
            action(radius = 12, click = open)
            minimumHeight = dp(60)
            setPadding(0, dp(8), 0, dp(8))
            put(label(title, 17).apply { gravity = Gravity.START }, w = 0, weight = 1f)
            if (value.isNotBlank()) put(label(value, 15, muted).apply {
                maxWidth = dp(resources.configuration.screenWidthDp.coerceAtMost(500) / 3)
            }, w = WRAP_CONTENT)
            put(icon(Glyph.NEXT).apply { alpha = .5f }, w = dp(26), h = dp(24))
        })
        put(View(this).apply { setBackgroundColor(edge) }, h = 1)
    }
}

private fun LinearLayout.field(title: String, placeholder: String, initial: String = ""): EditText {
    section(title)
    return with(context) {
        EditText(this).apply {
            hint = placeholder
            contentDescription = title
            setText(initial)
            setTextColor(ink)
            setHintTextColor(muted)
            textSize = 16f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            isSaveEnabled = false
            setSingleLine()
            minimumHeight = dp(56)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = shape(soft, 16)
        }.also { put(it, 10) }
    }
}

fun MainActivity.settingsPage(page: Page) = stack().apply {
    gravity = Gravity.TOP
    val title = when (page) {
        Page.ACCOUNT -> "账号"
        Page.NETWORK -> "网络"
        Page.TOOLS -> "诊断与测试"
        Page.LOG -> "最近日志"
        else -> "设置"
    }
    put(stack(false).apply {
        put(icon(Glyph.BACK, "返回") { back() }, w = dp(48), h = dp(48))
        put(label(title, 20, bold = true).apply { isAccessibilityHeading = true }, w = 0, weight = 1f)
        put(View(context), w = dp(48), h = dp(48))
    })
    val accountLabel = when (account) {
        Account.MISSING -> "未登录"
        Account.EXPIRED -> "已过期"
        Account.READY -> "已登录"
    }
    when (page) {
        Page.SETTINGS -> {
            section("使用偏好")
            row("账号", accountLabel) { show(Page.ACCOUNT) }
            row("语音控制", if (OverlayService.status.active) "返回会话" else "开启") {
                show(Page.HOME)
                if (!OverlayService.status.active) beginVoice()
            }

            row("默认控制方式", ControlInput.mode.title) {
                if (!OverlayService.status.active) open(Intent(context, PairActivity::class.java))
                else toast("请先结束会话")
            }
            row("实时字幕与圆环", if (FloatingCaptions.enabled(context)) "已开启" else "已关闭") {
                if (OverlayService.status.active) toast("请先结束语音会话")
                else open(Intent(context, CaptionActivity::class.java))
            }
            row("语音唤醒词", if (WakeWord.enabled(context)) WakeWord.current(context) else "已关闭") {
                open(Intent(context, WakeWordActivity::class.java))
            }
            row("重看新手引导") { startGuide() }
            section("系统权限")
            row("麦克风", if (hasMic()) "已允许" else "未允许") {
                open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            }
            row("通知", if (OverlayService.notificationsVisible(context)) "已开启" else "已关闭") {
                open(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
            }
            section("高级")
            row("网络") { show(Page.NETWORK) }
            row("诊断与测试") { show(Page.TOOLS) }
        }
        Page.ACCOUNT -> {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            put(Brand(context), 44, dp(72), dp(72))
            val inProgress = signIn.waiting || signIn.exchanging
            val creds = AuthManager.load(this@settingsPage)
            val title = when {
                inProgress -> "使用 ChatGPT 登录"
                account == Account.READY -> "已登录 ChatGPT"
                account == Account.EXPIRED -> "登录已失效"
                else -> "使用 ChatGPT 登录"
            }
            put(label(title, 25, bold = true), 22)
            if (account == Account.READY && creds != null) {
                val summary = listOf(
                    "邮箱：${creds.email?.takeIf { it.isNotBlank() } ?: "未公开"}",
                    "套餐：${displayPlan(creds.planType)}",
                    "有效期：${formatAccountExpiry(creds)}",
                ).joinToString("\n")
                put(label(summary, 16), 18)
            }
            val description = when {
                signIn.exchanging -> "正在完成登录…"
                signIn.message.isNotEmpty() -> signIn.message
                signIn.refreshing -> "正在刷新登录状态…"
                signIn.waiting && signIn.loopbackActive ->
                    "请在浏览器中完成 ChatGPT 授权，完成后会自动返回。若浏览器未跳回，可复制地址栏完整链接在下方手动粘贴。"
                signIn.waiting ->
                    "请在浏览器中完成授权，然后复制地址栏完整链接（或 code=...&state=... 参数）粘贴到下方。"
                account == Account.READY -> "凭据已使用系统密钥加密保存在本机，可直接用于实时语音会话。"
                account == Account.EXPIRED -> "登录凭据已过期或失效，请重新登录。"
                else -> "通过浏览器登录 ChatGPT。社区客户端需账号具备 Skydive 权限，服务可用性以实际连接为准。"
            }
            put(label(description, 16, muted), 18)
            if (inProgress) {
                if (signIn.waiting && !signIn.exchanging) {
                    put(button("重新打开授权页", true) {
                        signIn.start(this@settingsPage, selectAccount = account == Account.READY)
                        show(Page.ACCOUNT)
                    }, 24)
                    val callbackInput = field(
                        "手动粘贴回调链接（可选）",
                        "http://localhost:1455/auth/callback?code=...&state=...",
                    )
                    put(button("提交回调链接") {
                        val pasted = callbackInput.text.toString()
                        callbackInput.text.clear()
                        signIn.submitManual(pasted)
                    }, 12)
                }
                put(button("取消登录") {
                    signIn.cancel()
                    show(Page.ACCOUNT)
                }, 12)
            } else if (account == Account.READY) {
                put(button(if (OverlayService.status.active) "返回会话" else "开始语音控制", true) {
                    show(Page.HOME)
                    if (!OverlayService.status.active) beginVoice()
                }, 24)
                put(button("切换账号") {
                    signIn.start(this@settingsPage, selectAccount = true)
                    show(Page.ACCOUNT)
                }, 12)
                put(button("退出登录") { confirmLogout() }, 12)
            } else {
                put(button("使用 ChatGPT 登录", true) {
                    signIn.start(this@settingsPage)
                    show(Page.ACCOUNT)
                }, 24)
                put(button("切换账号") {
                    signIn.start(this@settingsPage, selectAccount = true)
                    show(Page.ACCOUNT)
                }, 12)
                if (account == Account.EXPIRED) {
                    put(button("退出登录") { confirmLogout() }, 12)
                }
            }
        }
        Page.NETWORK -> {
            val proxy = field("HTTP 代理（可选）", "留空使用系统网络", prefs.getString("http_proxy", "").orEmpty())
            put(label("仅用于 HTTPS 连接，不代理音视频流量。", 16, muted), 18)
            fun save(value: String) {
                prefs.edit().putString("http_proxy", value).apply()
                toast(if (value.isEmpty()) "已恢复系统网络" else "已保存，下次连接生效")
                back()
            }
            put(button("保存", true) {
                val value = proxy.text.toString().trim()
                if (SkydiveApi.validProxy(value)) save(value)
                else {
                    proxy.error = "请输入有效的 HTTP 代理地址，如 127.0.0.1:7890"
                    proxy.requestFocus()
                }
            }, 30)
            put(button("清除代理") { save("") }, 12)
        }
        Page.TOOLS -> {
            section("屏幕共享")
            row("保存当前画面") { confirmSnapshot() }
            row("防截屏测试") { open(Intent(context, SecureTestActivity::class.java)) }
            row("最近日志") { show(Page.LOG) }
        }
        Page.LOG -> put(label(OverlayLog.snapshot().takeLast(40).reversed().joinToString("\n\n")
            .ifBlank { "暂无记录" }, 15, muted).apply { gravity = Gravity.START }, 22)
        else -> error("Unexpected settings page")
    }
}

private fun MainActivity.confirmLogout() {
    AlertDialog.Builder(this).setTitle("退出登录？")
        .setMessage("将结束当前会话并清除本机保存的登录凭据与加密密钥。再次使用需重新登录。")
        .setNegativeButton("取消", null)
        .setPositiveButton("退出登录") { _, _ ->
            OverlayService.instance?.stopSession("logout")
            val cleared = signIn.logout()
            OverlayService.accountReplaced()
            refreshAccount()
            show(Page.ACCOUNT)
            toast(if (cleared) "已退出登录" else "退出失败，请重试")
        }.show()
}

fun android.app.Activity.confirmSnapshot() {
    if (!OverlayService.status.active) {
        android.widget.Toast.makeText(this, "请先开始共享屏幕", android.widget.Toast.LENGTH_SHORT).show()
        return
    }
    AlertDialog.Builder(this).setTitle("将画面保存到本机？")
        .setMessage("请先确认画面中没有敏感信息。")
        .setPositiveButton("保存") { _, _ -> OverlayService.instance?.saveCaptureSnapshot("manual") }
        .setNegativeButton("取消", null).show()
}
