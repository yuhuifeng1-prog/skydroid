package com.skyphone.overlay.caption

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.skyphone.overlay.input.ControlInput
import com.skyphone.overlay.service.OverlayService
import com.skyphone.overlay.ui.*
import kotlinx.coroutines.*

class CaptionActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var preview: CaptionRing
    private lateinit var hint: TextView
    private lateinit var record: TextView
    private lateinit var floating: TextView
    private lateinit var toggle: TextView
    private var demo: Job? = null
    private var test: Job? = null
    private var windowDemo: FloatingCaptions? = null
    private var decoder: LiveTranscriber? = null
    private var visible = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setDecorFitsSystemWindows(false)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val body = stack().apply {
            setBackgroundColor(paper)
            put(stack(false).apply {
                put(icon(Glyph.BACK,"返回",soft) { finish() },w=dp(44),h=dp(44))
            put(label("实时字幕与圆环",20,ink,true),w=0,weight=1f)
                put(android.view.View(context),w=dp(44),h=1)
            }, 8)
            toggle = button("") {
                val enabled = !FloatingCaptions.enabled(this@CaptionActivity)
                getSharedPreferences("skyphone_prefs", MODE_PRIVATE).edit().putBoolean(FloatingCaptions.PREF, enabled).apply()
                refresh()
            }
            put(toggle, 20)
            put(label("说话时显示单行字幕，操作时空心圆环转动。按住悬浮圆环可拖动；双击圆环可暂停或恢复收音。播放视频或直播时会自动暂停云端收音，说出唤醒词或双击圆环即可恢复。", 15, muted)
                .apply { gravity = Gravity.START }, 14)
            preview = CaptionRing(context)
            put(stack().apply {
                background = shape(soft, 22)
                put(preview, w = android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
            }, 22, h=dp(130))
            hint = label("",15,muted)
            put(hint, 14)
            record = button("试说一句 · 15 秒", true) {
                if (test != null) stopTest("试说已结束")
                else if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) startTest()
                else requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 48)
            }
            put(record,16)
            put(button("重播示例") { play(false) }, 10)
            floating = button("") {
                if (canFloat()) play(true) else {
                    val intent = if (ControlInput.advanced)
                        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
                    else Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                    runCatching { startActivity(intent) }.onFailure { hint.text = "请从系统设置中开启对应权限" }
                }
            }
            put(floating,10)
            put(button("设置语音唤醒词（支持录音录入与文字修改）") {
                startActivity(Intent(this@CaptionActivity, WakeWordActivity::class.java))
            }, 12)
            put(label("FunASR 在本机生成字幕与离线唤醒。试说不保存音频或文字，不执行指令。真实语音会话恢复收音后仍会将声音和屏幕发送至云端。",14,muted)
                .apply { gravity = Gravity.START },18)
        }
        setContentView(ScrollView(this).apply {
            setBackgroundColor(paper)
            setOnApplyWindowInsetsListener { view, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                view.setPadding(bars.left + dp(20), bars.top + dp(8), bars.right + dp(20), bars.bottom + dp(24))
                insets
            }
            addView(body)
        })
        play(false)
    }
    private fun canFloat() = (!ControlInput.advanced && ControlInput.instance != null) || Settings.canDrawOverlays(this)
    private fun refresh() {
        toggle.text = if (FloatingCaptions.enabled(this)) "会话字幕已开启 · 点击关闭" else "会话字幕已关闭 · 点击开启"
        floating.text = when {
            canFloat() -> "跨应用预览 · 12 秒"
            ControlInput.advanced -> "授权悬浮窗以跨应用显示"
            else -> "开启无障碍以跨应用显示"
        }
    }

    private fun endDemo() {
        demo?.cancel()
        windowDemo?.close()
        windowDemo = null
        preview.state.clear(false)
    }
    private fun play(overApps: Boolean) {
        if (OverlayService.status.active) return
        stopTest("")
        endDemo()
        if (overApps) {
            windowDemo = FloatingCaptions.show(this)
            if (windowDemo == null) { hint.text = "无法显示，请检查系统权限"; return }
        }
        val state = windowDemo?.state ?: preview.state
        hint.text = if (overApps) "试试拖动悬浮圆环，也可以切换应用" else "效果示例 · 未开启麦克风"
        demo = scope.launch {
            delay(1200)
            state.speaking(true)
            val phrase = "打开哔哩哔哩，往下翻一页"
            for (i in 1..phrase.length) {
                delay(165)
                state.caption(phrase.take(i), i == phrase.length)
            }
            state.speaking(false)
            delay(850)
            repeat(3) {
                state.working(true)
                delay(850)
                state.working(false)
                delay(400)
            }
            delay(4200)
            windowDemo?.close()
            windowDemo = null
            hint.text = "示例结束 · 可试说一句"
        }
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (code == 48 && results.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            preview.post { if (visible) startTest() }
        } else hint.text = "未允许使用麦克风"
    }

    @SuppressLint("MissingPermission")
    private fun startTest() {
        if (test != null || OverlayService.status.active || !visible) return
        endDemo()
        record.text = "停止试说"
        preview.state.clear(false)
        hint.text = "请说话 · FunASR 本机识别中"
        decoder = LiveTranscriber(this, { stopTest("本机字幕不可用，请重试或检查可用内存") }) { text, final ->
            preview.state.speaking(!final)
            preview.state.caption(text, final)
        }
        val current = decoder ?: return
        test = scope.launch {
            try {
                withTimeoutOrNull(15_000) {
                    withContext(Dispatchers.IO) {
                        val rate = 48000
                        val channel = AudioFormat.CHANNEL_IN_MONO
                        val format = AudioFormat.ENCODING_PCM_16BIT
                        val size = AudioRecord.getMinBufferSize(rate, channel, format).coerceAtLeast(9600)
                        val input = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, rate, channel, format, size)
                        val effects = listOfNotNull(
                            runCatching { AcousticEchoCanceler.create(input.audioSessionId) }.getOrNull(),
                            runCatching { NoiseSuppressor.create(input.audioSessionId) }.getOrNull()
                        )
                        try {
                            effects.forEach { runCatching { it.enabled = true } }
                            input.startRecording()
                            val bytes = ByteArray(960)
                            while (isActive) {
                                val n = input.read(bytes, 0, bytes.size)
                                check(n > 0)
                                current.offer(if (n == bytes.size) bytes else bytes.copyOf(n), rate)
                            }
                        } finally {
                            effects.forEach { runCatching { it.release() } }
                            input.release()
                        }
                    }
                }
                stopTest("试说已结束")
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { stopTest("麦克风不可用，请稍后重试") }
        }
    }
    private fun stopTest(message: String) {
        preview.state.speaking(false)
        test?.cancel()
        test = null
        decoder?.close()
        decoder = null
        record.text = "试说一句 · 15 秒"
        hint.text = message
    }
    override fun onResume() { super.onResume(); visible = true; refresh() }
    override fun onPause() {
        visible = false
        if (test != null) {
            stopTest("试说已停止")
            preview.state.clear(false)
        }
        super.onPause()
    }
    override fun onDestroy() {
        endDemo()
        scope.cancel()
        super.onDestroy()
    }
}
