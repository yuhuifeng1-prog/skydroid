package com.skyphone.overlay.ui

import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT

fun Context.guide(next: () -> Unit, finish: () -> Unit) = stack().apply {
    put(stack(false).apply {
        put(label("SkyDroid", 21, bold = true).apply { gravity = Gravity.START }, w = 0, weight = 1f)
        put(label("稍后", 16, muted).apply { action(click = finish) }, w = WRAP_CONTENT)
    })
    put(View(context), h = dp(20), weight = 1f)
    put(Brand(context, true), h = dp(if (resources.configuration.screenHeightDp < 510) 136 else 218))
    put(label("对手机说出你的指令", 30, bold = true), 22)
    put(label("默认通过无障碍服务控制手机，无需开发者选项。也可切换到高级键鼠模式。语音会话会将屏幕和话筒声音发送至云端，请留意流量。", 16, muted), 16)
    put(label("基于开源 Skyphone 的社区测试版。请用测试设备，避免敏感操作。静音仍共享屏幕，请从通知栏停止会话。", 15, muted), 14)
    put(View(context), h = dp(32), weight = 1.6f)
    put(button("进入首页", true, finish))
}
