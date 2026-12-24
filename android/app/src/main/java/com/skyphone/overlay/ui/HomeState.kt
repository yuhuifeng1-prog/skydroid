package com.skyphone.overlay.ui

import com.skyphone.overlay.net.Credentials
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class Account { MISSING, EXPIRED, READY }

enum class SessionStatus(val label: String) {
    DISCONNECTED("未连接"), CONNECTING("连接中"), CONNECTED("聆听中"),
    EXECUTING("执行中"), ERROR("已中断"),
}

enum class Step(val title: String, val action: String) {
    ACCOUNT("登录你的账号", "使用 ChatGPT 登录"),
    EXPIRED("登录已失效", "使用 ChatGPT 登录"),
    MIC("允许使用麦克风", "授权麦克风"),
    ACCESS("启用手机控制", "前往设置"),
    READY("随时开口", "开启语音控制"),
    CONNECTING("正在连接…", "取消连接"),
    LIVE("可以说话了", "停止会话"),
    RUNNING("正在执行", "停止会话"),
    MUTED("麦克风已静音", "停止会话"),
    RETRY("会话中断", "重新连接"),
    CANCELLED("已取消共享", "重新共享屏幕"),
}

fun resolveAccount(
    creds: Credentials?,
    rejected: Boolean,
    nowSec: Long = System.currentTimeMillis() / 1000,
): Account = when {
    creds == null -> Account.MISSING
    rejected -> Account.EXPIRED
    !creds.isExpired(nowSec) -> Account.READY
    !creds.refreshToken.isNullOrBlank() -> Account.READY
    else -> Account.EXPIRED
}

fun displayPlan(planType: String?): String = when (planType?.trim()?.lowercase()) {
    null, "" -> "未知套餐"
    "promax", "pro_max", "pro-max" -> "ChatGPT Pro Max"
    "pro", "prolite" -> "ChatGPT Pro"
    "plus" -> "ChatGPT Plus"
    "free" -> "ChatGPT Free"
    "go" -> "ChatGPT Go"
    "team" -> "ChatGPT Team"
    "business" -> "ChatGPT Business"
    "enterprise" -> "ChatGPT Enterprise"
    "edu", "education" -> "ChatGPT Edu"
    else -> planType.trim()
}

fun formatAccountExpiry(
    creds: Credentials,
    nowSec: Long = System.currentTimeMillis() / 1000,
    locale: Locale = Locale.getDefault(),
): String {
    if (creds.expiresAt <= 0) return "有效期未知"
    val formatted = SimpleDateFormat("yyyy-MM-dd HH:mm", locale).format(Date(creds.expiresAt * 1000))
    return when {
        !creds.isExpired(nowSec) -> formatted
        !creds.refreshToken.isNullOrBlank() -> "$formatted · 会话前自动续期"
        else -> "$formatted · 已过期"
    }
}

fun nextStep(status: SessionStatus, account: Account, microphone: Boolean, access: Boolean,
             muted: Boolean, cancelled: Boolean): Step = when {
    status == SessionStatus.CONNECTING -> Step.CONNECTING
    status.active && muted -> Step.MUTED
    status == SessionStatus.EXECUTING -> Step.RUNNING
    status == SessionStatus.CONNECTED -> Step.LIVE
    account == Account.MISSING -> Step.ACCOUNT
    account == Account.EXPIRED -> Step.EXPIRED
    !microphone -> Step.MIC
    !access -> Step.ACCESS
    cancelled -> Step.CANCELLED
    status == SessionStatus.ERROR -> Step.RETRY
    else -> Step.READY
}

val SessionStatus.active get() = this == SessionStatus.CONNECTED ||
    this == SessionStatus.CONNECTING || this == SessionStatus.EXECUTING
