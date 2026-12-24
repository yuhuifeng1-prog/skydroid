package com.skyphone.overlay.caption

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.skyphone.overlay.service.OverlayService
import com.skyphone.overlay.ui.*
import kotlinx.coroutines.*

class WakeWordActivity : Activity() {
    private enum class TaskMode { NONE, ENROLL_NEW, ENROLL_VARIANT, TEST_WAKE }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var rootView: View
    private lateinit var enableToggle: TextView
    private lateinit var currentSummary: TextView
    private lateinit var statusLine: TextView
    private lateinit var enrollButton: TextView
    private lateinit var variantButton: TextView
    private lateinit var textInput: EditText
    private lateinit var testButton: TextView

    private var mode = TaskMode.NONE
    private var pendingMode = TaskMode.NONE
    private var activeJob: Job? = null
    private var recorder: WakeRecorder? = null
    private var transcriber: LiveTranscriber? = null
    private var latestPartial = ""
    private var visible = false

    private val accentColor get() = if (dark) 0xff69dfcb.toInt() else 0xff006d60.toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setDecorFitsSystemWindows(false)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)

        val body = stack().apply {
            gravity = Gravity.TOP
            setBackgroundColor(paper)

            put(stack(false).apply {
                put(icon(Glyph.BACK, "返回", soft) { finish() }, w = dp(44), h = dp(44))
                put(label("语音唤醒设置", 20, ink, true), w = 0, weight = 1f)
                put(View(context), w = dp(44), h = 1)
            }, 8)

            enableToggle = button("") {
                val next = !WakeWord.enabled(this@WakeWordActivity)
                WakeWord.setEnabled(this@WakeWordActivity, next)
                refreshUi()
            }
            put(enableToggle, 18)

            put(label(
                "播放视频或直播时，SkyDroid 会自动暂停向云端发送语音，只在本机离线监听你设置的唤醒词；说出唤醒词或双击悬浮圆环即可恢复收音。",
                15, muted
            ).apply {
                gravity = Gravity.START
                setLineSpacing(2f, 1.15f)
            }, 14)

            currentSummary = label("", 16, accentColor, true).apply {
                background = shape(soft, 18)
                setPadding(dp(16), dp(14), dp(16), dp(14))
                gravity = Gravity.START
                setLineSpacing(2f, 1.2f)
            }
            put(currentSummary, 16)

            statusLine = label("点击下方「录音录入」或直接输入文字即可自定义唤醒词。", 15, muted).apply {
                gravity = Gravity.START
                setLineSpacing(2f, 1.15f)
            }
            put(statusLine, 12)

            // 1. Voice recording enrollment
            put(label("方式一 · 录音录入唤醒词（推荐）", 17, ink, true).apply { gravity = Gravity.START }, 22)
            put(label("直接对着手机说出你想用的唤醒词（建议 3~6 个字，如「芝麻开门」「呼叫助手」），本机识别后自动设为唤醒词。", 14, muted).apply {
                gravity = Gravity.START
            }, 6)
            enrollButton = button("录音录入新唤醒词", true) {
                if (mode == TaskMode.ENROLL_NEW) stopAudioTask("已取消录音")
                else requestAndRun(TaskMode.ENROLL_NEW)
            }
            put(enrollButton, 12)

            variantButton = button("补充录一次发音（提高嘈杂环境识别率）") {
                if (mode == TaskMode.ENROLL_VARIANT) stopAudioTask("已取消补充录音")
                else requestAndRun(TaskMode.ENROLL_VARIANT)
            }
            put(variantButton, 10)

            // 2. Text input configuration
            put(label("方式二 · 文字输入设置", 17, ink, true).apply { gravity = Gravity.START }, 24)
            put(label("也可直接输入唤醒词；如需同时兼容多个词或同音字，用逗号隔开（例如：你好小天，小天小天）。", 14, muted).apply {
                gravity = Gravity.START
            }, 6)
            textInput = EditText(context).apply {
                hint = "输入自定义唤醒词，多个词用逗号隔开"
                setTextColor(ink)
                setHintTextColor(muted)
                textSize = 16f
                setSingleLine()
                minimumHeight = dp(54)
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = shape(soft, 16)
            }
            put(textInput, 10)
            put(button("保存文字唤醒词") {
                stopAudioTask("")
                val saved = WakeWord.save(this@WakeWordActivity, textInput.text.toString())
                refreshUi(syncInput = true)
                statusLine.setTextColor(accentColor)
                statusLine.text = "已保存文字唤醒词：${saved.joinToString("、") { "「$it」" }}"
                Toast.makeText(this@WakeWordActivity, "唤醒词已更新", Toast.LENGTH_SHORT).show()
            }, 10)

            // 3. Live test
            put(label("实测唤醒效果", 17, ink, true).apply { gravity = Gravity.START }, 24)
            put(label("开启 15 秒本地监听（可同时外放视频/音乐测试），说出你设定的唤醒词看是否能立即命中。", 14, muted).apply {
                gravity = Gravity.START
            }, 6)
            testButton = button("测试语音唤醒 · 15 秒") {
                if (mode == TaskMode.TEST_WAKE) stopAudioTask("测试已结束")
                else requestAndRun(TaskMode.TEST_WAKE)
            }
            put(testButton, 12)
        }

        val scroller = ScrollView(this).apply {
            setBackgroundColor(paper)
            setOnApplyWindowInsetsListener { view, insets ->
                val bars = insets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime()
                )
                view.setPadding(bars.left + dp(20), bars.top + dp(8), bars.right + dp(20), bars.bottom + dp(28))
                insets
            }
            addView(body)
        }
        rootView = scroller
        setContentView(scroller)
        refreshUi(syncInput = true)
    }

    private fun refreshUi(syncInput: Boolean = false) {
        val on = WakeWord.enabled(this)
        val phrases = WakeWord.allPhrases(this)
        enableToggle.text = if (on) "语音唤醒已开启 · 点击关闭" else "语音唤醒已关闭 · 点击开启"
        currentSummary.text = buildString {
            append("当前主唤醒词：「${phrases.first()}」")
            if (phrases.size > 1) {
                append("\n同音/备用匹配：${phrases.drop(1).joinToString("、") { "「$it」" }}")
            }
            if (!on) append("\n（当前处于关闭状态，暂停收音时仅双击圆环恢复）")
        }
        if (syncInput) {
            textInput.setText(phrases.joinToString("，"))
        }
        enrollButton.text = if (mode == TaskMode.ENROLL_NEW) "正在听… 说完自动保存（点击取消）" else "录音录入新唤醒词"
        variantButton.text = if (mode == TaskMode.ENROLL_VARIANT) "正在听补充发音…（点击取消）" else "补充录一次发音（提高嘈杂环境识别率）"
        testButton.text = if (mode == TaskMode.TEST_WAKE) "停止唤醒测试" else "测试语音唤醒 · 15 秒"
    }

    private fun requestAndRun(target: TaskMode) {
        if (OverlayService.status.active) {
            Toast.makeText(this, "请先结束当前语音会话，再进行录音设置或测试", Toast.LENGTH_SHORT).show()
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingMode = target
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 61)
            return
        }
        startAudioTask(target)
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        val target = pendingMode
        pendingMode = TaskMode.NONE
        if (code == 61 && results.firstOrNull() == PackageManager.PERMISSION_GRANTED && target != TaskMode.NONE) {
            rootView.post { if (visible) startAudioTask(target) }
        } else {
            statusLine.setTextColor(alert)
            statusLine.text = "需要麦克风权限才能录音设置或测试唤醒词"
        }
    }

    private fun startAudioTask(target: TaskMode) {
        stopAudioTask("")
        if (!visible || OverlayService.status.active) return
        mode = target
        latestPartial = ""
        refreshUi()
        statusLine.setTextColor(accentColor)
        statusLine.text = when (target) {
            TaskMode.ENROLL_NEW -> "请清晰说出你想设定的唤醒词（建议 3~6 个字）…"
            TaskMode.ENROLL_VARIANT -> "请再说一遍「${WakeWord.current(this)}」…"
            TaskMode.TEST_WAKE -> "正在本地监听，请说出「${WakeWord.current(this)}」…"
            TaskMode.NONE -> ""
        }

        val lt = LiveTranscriber(
            this,
            failed = {
                stopAudioTask("本机离线识别模型加载失败，请稍后重试", isError = true)
            },
            caption = { text, isFinal ->
                onAudioRecognized(target, text, isFinal)
            },
        ).apply {
            wakeMode = true
        }
        transcriber = lt
        recorder = WakeRecorder { pcm, rate -> lt.offer(pcm, rate, 1) }

        val timeoutMs = if (target == TaskMode.TEST_WAKE) 15_000L else 8_000L
        activeJob = scope.launch {
            delay(timeoutMs)
            if (mode == target) {
                if ((target == TaskMode.ENROLL_NEW || target == TaskMode.ENROLL_VARIANT) &&
                    WakeWord.cleanSingle(latestPartial).length >= 2) {
                    finalizeEnrollment(target == TaskMode.ENROLL_VARIANT, latestPartial)
                } else {
                    val msg = if (target == TaskMode.TEST_WAKE) "15 秒测试结束"
                    else "未听到清晰的词（至少 2 个字），请重试"
                    stopAudioTask(msg, isError = target != TaskMode.TEST_WAKE)
                }
            }
        }
    }

    private fun finalizeEnrollment(appendVariant: Boolean, rawText: String) {
        val saved = WakeWord.saveFromRecording(this, rawText, appendVariant)
        if (saved == null) {
            stopAudioTask("词太短（至少 2 个字），请重新录音", isError = true)
            return
        }
        runCatching { rootView.performHapticFeedback(HapticFeedbackConstants.CONFIRM) }
        val msg = if (appendVariant) {
            "✓ 已补充发音「${WakeWord.cleanSingle(rawText)}」，当前共 ${saved.size} 个匹配词条"
        } else {
            "✓ 已通过录音将唤醒词设为「${saved.first()}」"
        }
        stopAudioTask(msg, syncInput = true)
    }

    private fun onAudioRecognized(target: TaskMode, text: String, isFinal: Boolean) {
        if (mode != target) return
        val cleaned = WakeWord.cleanSingle(text)
        if (cleaned.isNotEmpty()) latestPartial = cleaned
        when (target) {
            TaskMode.ENROLL_NEW, TaskMode.ENROLL_VARIANT -> {
                if (cleaned.isNotEmpty()) {
                    statusLine.setTextColor(accentColor)
                    statusLine.text = "识别中：「$cleaned」…"
                }
                if (isFinal && cleaned.length >= 2) {
                    finalizeEnrollment(target == TaskMode.ENROLL_VARIANT, cleaned)
                }
            }
            TaskMode.TEST_WAKE -> {
                val phrases = WakeWord.allPhrases(this)
                val hit = WakeWord.matchPhrase(text, phrases)
                if (hit != null) {
                    runCatching { rootView.performHapticFeedback(HapticFeedbackConstants.CONFIRM) }
                    transcriber?.listen(false)
                    transcriber?.listen(true)
                    statusLine.setTextColor(accentColor)
                    statusLine.text = "✓ 唤醒成功！听到「$cleaned」→ 命中词条「$hit」（可继续说再试一次）"
                } else if (cleaned.isNotEmpty()) {
                    statusLine.setTextColor(muted)
                    statusLine.text = "听到：「$cleaned」（未命中唤醒词「${phrases.first()}」）"
                }
            }
            TaskMode.NONE -> Unit
        }
    }

    private fun stopAudioTask(message: String, isError: Boolean = false, syncInput: Boolean = false) {
        activeJob?.cancel()
        activeJob = null
        mode = TaskMode.NONE
        val rec = recorder
        recorder = null
        rec?.close()
        val lt = transcriber
        transcriber = null
        lt?.close()
        refreshUi(syncInput = syncInput)
        if (message.isNotEmpty()) {
            statusLine.setTextColor(if (isError) alert else accentColor)
            statusLine.text = message
        }
    }

    override fun onResume() {
        super.onResume()
        visible = true
        refreshUi()
    }

    override fun onPause() {
        visible = false
        if (mode != TaskMode.NONE) {
            stopAudioTask("录音已停止")
        }
        super.onPause()
    }

    override fun onDestroy() {
        stopAudioTask("")
        scope.cancel()
        super.onDestroy()
    }
}
