package com.skyphone.overlay.ui

import android.app.Activity
import android.os.Bundle
import android.view.WindowManager

class SecureTestActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContentView(android.widget.ScrollView(this).apply {
            isFillViewport = true
            addView(stack().apply {
                setPadding(dp(24), dp(48), dp(24), dp(48))
                put(label("防截屏测试", 26, bold = true))
                put(label("已开启 FLAG_SECURE。检查保存的画面是否隐藏此页。", 16, muted), 16)
                put(button("保存当前画面", true) { confirmSnapshot() }, 24)
                put(button("返回") { finish() }, 12)
            })
        })
    }
}
