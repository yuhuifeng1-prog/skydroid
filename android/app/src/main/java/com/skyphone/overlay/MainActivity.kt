package com.skyphone.overlay

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.view.*
import android.view.ViewGroup.LayoutParams.*
import android.widget.*
import com.skyphone.overlay.input.ControlInput
import com.skyphone.overlay.input.LocalInput
import com.skyphone.overlay.input.ShizukuLink
import com.skyphone.overlay.caption.FloatingCaptions
import com.skyphone.overlay.caption.WakeWord
import com.skyphone.overlay.net.AuthManager
import com.skyphone.overlay.net.RefreshOutcome
import com.skyphone.overlay.net.SignIn
import com.skyphone.overlay.service.OverlayService
import com.skyphone.overlay.ui.*
import com.skyphone.overlay.webrtc.SkydiveRtcClient
import kotlinx.coroutines.*

enum class Page { HOME, GUIDE, SETTINGS, ACCOUNT, NETWORK, TOOLS, LOG }

class MainActivity : Activity() {
    companion object {
        private const val MIC = 204
        private const val CAPTURE = 201
        private const val NOTIFY = 203
    }

    val prefs by lazy { getSharedPreferences("skyphone_prefs", MODE_PRIVATE) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var frame: FrameLayout
    private var page = Page.HOME
    private var replay = false
    private var accountFromHome = false
    val signIn by lazy { SignIn.get(this) }
    var account = Account.MISSING
        private set
    private var cancelled = false
    private var capturing = false
    private var waiting: Step? = null
    private var opened = SystemClock.elapsedRealtime()
    private var permissionTime = 0L
    private var promptAt = 0L
    private var grant: Intent? = null
    private var resumingVoice = false
    private var rendered: Step? = null
    private var resumed = false
    private val status get() = OverlayService.status
    fun hasMic() = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    private fun step() = nextStep(status, account, hasMic(),
        ControlInput.instance != null, OverlayService.instance?.muted == true, cancelled)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AuthManager.migrateNetwork(this)
        window.setDecorFitsSystemWindows(false)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        frame = FrameLayout(this).apply {
            setBackgroundColor(paper)
            setOnApplyWindowInsetsListener { view, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or
                    WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
        }
        setContentView(frame)
        page = if (prefs.getBoolean("voice_guided", false)) Page.HOME else Page.GUIDE
        savedInstanceState?.let {
            page = Page.valueOf(it.getString("page")!!)
            cancelled = it.getBoolean("cancelled")
            replay = it.getBoolean("replay")
            accountFromHome = it.getBoolean("accountFromHome")
        }
        onBackInvokedDispatcher.registerOnBackInvokedCallback(0) { back() }
        refreshAccount()
        show(page)
        if (savedInstanceState == null) handle(intent)
        // Render readiness immediately. Polling still covers external permission and mute changes.
        scope.launch {
            ControlInput.changes.collect {
                if (ControlInput.shellCapture) cancelled = false
                if (resumed && page == Page.HOME && !status.active) show(Page.HOME)
            }
        }
        scope.launch {
            OverlayService.changes.collect {
                if (resumed && page == Page.HOME && rendered != step()) show(Page.HOME)
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (resumed) show(page)
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putString("page", page.name)
        out.putBoolean("replay", replay)
        out.putBoolean("accountFromHome", accountFromHome)
        out.putBoolean("cancelled", cancelled)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        opened = SystemClock.elapsedRealtime()
        handle(intent)
    }

    private fun handle(intent: Intent) {
        if (SignIn.isAuthReturn(intent)) {
            intent.data = null
            resumingVoice = false
            waiting = null
            capturing = false
            grant = null
            signIn.expirePending()
            refreshAccount()
            show(if (!signIn.waiting && !signIn.exchanging && account == Account.READY) Page.HOME else Page.ACCOUNT)
            return
        }
        if (status.active || intent.action == Intent.ACTION_VIEW) {
            resumingVoice = false
            waiting = null
            capturing = false
            grant = null
            show(Page.HOME)
        } else if (intent.action == Intent.ACTION_MAIN && intent.hasCategory(Intent.CATEGORY_LAUNCHER) &&
            intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0 &&
            !capturing && waiting == null && prefs.getBoolean("voice_guided", false)) {
            permissionTime = 0
            show(Page.HOME)
        }
    }

    fun refreshAccount() {
        account = resolveAccount(AuthManager.load(this), OverlayService.accountRejected)
    }

    private fun maybeRefreshAccount() {
        val creds = AuthManager.load(this) ?: return
        if (account != Account.READY || !creds.isExpired() || creds.refreshToken.isNullOrBlank() || signIn.refreshing) return
        signIn.ensureFreshSession { outcome ->
            if (outcome is RefreshOutcome.ReauthRequired) {
                OverlayService.markAccountRejected()
                signIn.cancel(outcome.message)
            }
            refreshAccount()
            if (resumed && page in setOf(Page.HOME, Page.ACCOUNT, Page.SETTINGS)) show(page)
        }
    }

    private val refresh = object : Runnable {
        override fun run() {
            if (!resumed) return
            if (page == Page.HOME) {
                val current = step()
                if (current != rendered) show(Page.HOME)
            }
            frame.removeCallbacks(this)
            if (page == Page.HOME) frame.postDelayed(this, 500)
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        ShizukuLink.enter(this)
        signIn.onResult = { success ->
            if (success) {
                if (status.active) OverlayService.instance?.stopSession("account_login")
                OverlayService.accountReplaced()
                refreshAccount()
                toast("已登录 ChatGPT")
                show(Page.HOME)
            } else {
                refreshAccount()
                show(Page.ACCOUNT)
            }
        }
        signIn.onStateChanged = {
            if (resumed) {
                refreshAccount()
                if (page == Page.ACCOUNT || (page == Page.HOME && !signIn.refreshing)) show(page)
            }
        }
        signIn.expirePending()
        refreshAccount()
        if (page == Page.HOME && (signIn.waiting || signIn.exchanging)) show(Page.ACCOUNT)
        else if (page == Page.SETTINGS || page == Page.ACCOUNT || page == Page.HOME) show(page)
        maybeRefreshAccount()
        frame.removeCallbacks(refresh)
        refresh.run()
    }

    override fun onPostResume() {
        super.onPostResume()
        if (page != Page.HOME || status.active) {
            resumingVoice = false
            grant = null
            return
        }
        if (waiting == Step.MIC) {
            resumingVoice = hasMic()
            endPrompt()
        }
        grant?.let { data ->
            grant = null
            if (!hasMic() || ControlInput.instance == null) return
            runCatching {
                startForegroundService(Intent(this, OverlayService::class.java).apply {
                    action = OverlayService.ACTION_START_SESSION
                    putExtra(OverlayService.EXTRA_RESULT_CODE, RESULT_OK)
                    putExtra(OverlayService.EXTRA_RESULT_DATA, data)
                    putExtra("opened", opened)
                    putExtra("permissions", permissionTime)
                })
            }.onFailure { toast("无法开始会话，请检查麦克风和共享权限") }
            return
        }
        if (resumingVoice) {
            resumingVoice = false
            proceed(step())
        }
    }

    override fun onPause() {
        ShizukuLink.leave()
        signIn.onResult = null
        signIn.onStateChanged = null
        resumed = false
        frame.removeCallbacks(refresh)
        super.onPause()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    fun back() {
        when (page) {
            Page.GUIDE -> finishGuide()
            Page.HOME -> {
                cancelled = false
                waiting = null
                moveTaskToBack(true)
            }
            Page.SETTINGS -> show(Page.HOME)
            Page.LOG -> show(Page.TOOLS)
            Page.ACCOUNT -> {
                if (signIn.waiting || signIn.exchanging) signIn.cancel()
                show(if (accountFromHome) Page.HOME else Page.SETTINGS)
            }
            else -> show(Page.SETTINGS)
        }
    }

    fun startGuide() {
        replay = true
        show(Page.GUIDE)
    }

    private fun finishGuide() {
        prefs.edit().putBoolean("voice_guided", true).apply()
        show(if (replay) Page.SETTINGS else Page.HOME)
    }

    fun show(target: Page) {
        if (target == Page.ACCOUNT) accountFromHome = page == Page.HOME || page == Page.ACCOUNT && accountFromHome
        if (target != page) window.insetsController?.hide(WindowInsets.Type.ime())
        page = target
        frame.removeCallbacks(refresh)
        if (resumed && page == Page.HOME) frame.postDelayed(refresh, 500)
        if (page in setOf(Page.NETWORK, Page.LOG, Page.ACCOUNT)) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val content = when (target) {
            Page.HOME -> home()
            Page.GUIDE -> guide({
                replay = false
                finishGuide()
                beginVoice()
            }, ::finishGuide)
            else -> settingsPage(target)
        }
        val margin = if (resources.configuration.screenWidthDp < 360) 16 else 24
        content.setPadding(dp(margin), dp(10), dp(margin), dp(28))
        val scroller = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            addView(content)
        }
        frame.removeAllViews()
        frame.addView(scroller, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.CENTER).apply {
            val limit = if (wide && page == Page.HOME) 780 else 520
            if (resources.configuration.screenWidthDp > limit) width = dp(limit)
        })
        scroller.alpha = .55f
        scroller.animate().alpha(1f).setDuration(160).start()
    }

    private val wide get() = resources.configuration.screenWidthDp >= 560 &&
        resources.configuration.screenHeightDp < 520

    private fun home() = stack().apply {
        val current = step()
        rendered = current
        put(stack(false).apply {
            put(label("SkyDroid", 22, bold = true).apply { gravity = Gravity.START }, w = 0, weight = 1f)
            put(icon(Glyph.SETTINGS, "设置", soft) { show(Page.SETTINGS) }, w = dp(48), h = dp(48))
        })
        val heading = label(current.title, if (wide) 24 else 30, bold = true).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            isAccessibilityHeading = true
        }
        val sessionControls = status.active
        val identity = stack().apply {
            val size = if (wide) 74 else 112
            put(Brand(context), w = dp(size), h = dp(size))
            put(heading, if (wide) 14 else 28)
            val detail = when {
                status == SessionStatus.ERROR -> OverlayService.failure
                current == Step.CONNECTING -> "连接完成后再说话"
                current == Step.MUTED -> {
                    val wakeOn = WakeWord.enabled(context)
                    val wake = WakeWord.current(context)
                    when {
                        OverlayService.instance?.mediaAutoPaused == true && wakeOn ->
                            "视频/直播中已暂停收音 · 说「$wake」或双击圆环恢复"
                        OverlayService.instance?.mediaAutoPaused == true ->
                            "视频/直播中已暂停收音 · 双击悬浮圆环可恢复"
                        wakeOn -> "说「$wake」或双击悬浮圆环即可恢复收音"
                        else -> "双击悬浮圆环即可恢复收音"
                    }
                }
                status.active && !OverlayService.notificationsVisible(context) ->
                    if (OverlayService.shellCaptureActive) "通知已关闭，请回到这里停止会话" else "通知已关闭，请回到这里停止共享"
                status.active ->
                    if (OverlayService.shellCaptureActive) "ADB / Shizuku 采屏中 · 双击圆环可暂停收音" else "正在共享屏幕 · 双击圆环可暂停收音"
                current == Step.MIC -> "仅在会话期间使用，可随时静音"
                current == Step.READY ->
                    if (ControlInput.shellCapture) "ADB / Shizuku 免共享采屏 · 画面与语音将发送至云端" else "屏幕与语音将发送至云端"
                current == Step.ACCESS -> "请在设置中完成手机控制授权"
                current == Step.RETRY -> OverlayService.failure
                current == Step.CANCELLED -> "授权后即可开始语音控制"
                else -> "登录后，用语音操作手机"
            }
            if (detail.isNotEmpty()) put(label(detail, 16, muted), 12)
        }
        val controls = stack().apply {
            if (sessionControls && current != Step.CONNECTING) {
                // Keep Stop attached so a tap immediately after Mute cannot be lost during layout.
                fun muteLabel(step: Step) = if (step == Step.MUTED) "恢复麦克风" else "静音"
                lateinit var muteButton: TextView
                muteButton = button(muteLabel(current)) {
                    if (status.active) {
                        OverlayService.instance?.toggleMute()
                        val next = step()
                        heading.text = next.title
                        muteButton.text = muteLabel(next)
                        rendered = next
                    }
                }
                put(muteButton, 8)
            }
            val refreshing = signIn.refreshing && !status.active
            val action = when {
                refreshing -> "正在刷新登录状态…"
                capturing -> "等待授权…"
                else -> current.action
            }
            put(button(action, true) {
                if (sessionControls) {
                    if (status.active) OverlayService.instance?.stopSession("user_stop")
                } else if (current == step() && !capturing) beginVoice()
            }.apply { isEnabled = !capturing && !refreshing }, 16)
        }
        if (wide) {
            put(stack(false).apply {
                put(identity, w = 0, weight = 1f)
                put(View(context), w = dp(20), h = 1)
                put(controls, w = 0, weight = 1f)
            }, 12, weight = 1f)
        } else {
            put(View(context), h = dp(24), weight = 1f)
            put(identity)
            put(View(context), h = dp(36), weight = 1.15f)
            put(controls)
        }
    }

    fun beginVoice() {
        opened = SystemClock.elapsedRealtime()
        permissionTime = 0
        val creds = AuthManager.load(this)
        if (account == Account.READY && creds != null && creds.isExpired()) {
            if (creds.refreshToken.isNullOrBlank()) {
                OverlayService.markAccountRejected()
                refreshAccount()
            } else if (!signIn.refreshing) {
                show(Page.HOME)
                signIn.ensureFreshSession { outcome ->
                    when (outcome) {
                        is RefreshOutcome.Fresh, is RefreshOutcome.Refreshed -> {
                            refreshAccount()
                            if (resumed && page == Page.HOME) proceed(step())
                        }
                        is RefreshOutcome.ReauthRequired -> {
                            OverlayService.markAccountRejected()
                            signIn.cancel(outcome.message)
                            refreshAccount()
                            if (resumed) show(Page.ACCOUNT)
                        }
                        is RefreshOutcome.TransientFailure -> {
                            if (resumed) {
                                show(Page.HOME)
                                toast(outcome.message)
                            }
                        }
                    }
                }
                return
            } else return
        }
        proceed(step())
    }

    private fun prompt(step: Step) {
        waiting = step
        promptAt = SystemClock.elapsedRealtime()
    }

    private fun endPrompt() {
        permissionTime += SystemClock.elapsedRealtime() - promptAt
        waiting = null
    }

    private fun proceed(current: Step) {
        when (current) {
            Step.ACCOUNT, Step.EXPIRED -> {
                if (!signIn.waiting && !signIn.exchanging) signIn.start(this)
                show(Page.ACCOUNT)
            }
            Step.MIC -> {
                if (prefs.getBoolean("mic_asked", false) &&
                    !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) {
                    toast("请在权限中允许使用麦克风")
                    prompt(Step.MIC)
                    open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                } else {
                    prefs.edit().putBoolean("mic_asked", true).apply()
                    prompt(current)
                    requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MIC)
                }
            }
            Step.ACCESS -> show(Page.SETTINGS)
            Step.CONNECTING, Step.LIVE, Step.RUNNING, Step.MUTED -> OverlayService.instance?.stopSession("user_stop")
            Step.READY, Step.CANCELLED, Step.RETRY -> {
                if (!prefs.getBoolean("asked_notify", false) &&
                    checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                    prefs.edit().putBoolean("asked_notify", true).apply()
                    prompt(Step.READY)
                    requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), NOTIFY)
                } else capture()
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if ((requestCode != MIC && requestCode != NOTIFY) || waiting == null) return
        endPrompt()
        if (requestCode == MIC && !hasMic()) toast("未开启麦克风，可在首页重新授权")
        else resumingVoice = true
    }

    fun open(intent: Intent) {
        runCatching { startActivity(intent) }.onFailure { toast("无法打开，请从系统设置进入") }
    }

    fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()

    private fun capture() {
        if (capturing || status.active) return
        if (ControlInput.advanced && FloatingCaptions.enabled(this) && !Settings.canDrawOverlays(this) &&
            !prefs.getBoolean("asked_caption_overlay", false)) {
            prefs.edit().putBoolean("asked_caption_overlay", true).apply()
            AlertDialog.Builder(this).setTitle("在其他应用上显示字幕？")
                .setMessage("高级模式需要悬浮窗权限，才能显示实时字幕和状态圆环。授权后返回首页重新开始。也可以先使用语音，之后在设置中开启字幕。")
                .setPositiveButton("去授权") { _, _ ->
                    open(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                }
                .setNegativeButton("先用语音") { _, _ -> capture() }.show()
            return
        }
        if (ControlInput.shellCapture) startShellSession() else requestProjection()
    }

    private fun startShellSession() {
        if (!resumed || page != Page.HOME || capturing || status.active) return
        if (!hasMic() || ControlInput.instance == null) {
            show(Page.HOME)
            return
        }
        val local = ControlInput.instance as? LocalInput
        if (local == null || !local.canMirror) {
            toast("请重新连接 Shizuku 或无线调试以启用免共享采屏")
            open(Intent(this, PairActivity::class.java))
            return
        }
        cancelled = false
        scope.launch(Dispatchers.Default) {
            runCatching { SkydiveRtcClient.initialize(applicationContext) }
        }
        runCatching {
            startForegroundService(Intent(this, OverlayService::class.java).apply {
                action = OverlayService.ACTION_START_SESSION
                putExtra(OverlayService.EXTRA_SHELL_CAPTURE, true)
                putExtra("opened", opened)
                putExtra("permissions", permissionTime)
            })
        }.onFailure { toast("无法开始会话，请检查麦克风权限与连接状态") }
    }

    @Suppress("DEPRECATION")
    private fun requestProjection() {
        if (!resumed || page != Page.HOME || capturing || status.active) return
        capturing = true
        scope.launch(Dispatchers.Default) {
            runCatching { SkydiveRtcClient.initialize(applicationContext) }
        }
        prompt(Step.CANCELLED)
        show(Page.HOME)
        val manager = getSystemService(MediaProjectionManager::class.java)
        runCatching {
            val request = if (Build.VERSION.SDK_INT >= 34) {
                manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
            } else manager.createScreenCaptureIntent()
            startActivityForResult(request, CAPTURE)
        }.onFailure {
            capturing = false
            endPrompt()
            cancelled = true
            show(Page.HOME)
        }
    }

    @Deprecated("Activity result API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == CAPTURE && capturing) {
            endPrompt()
            capturing = false
            cancelled = resultCode != RESULT_OK || data == null
            if (!cancelled) grant = data
            show(Page.HOME)
        }
    }
}
