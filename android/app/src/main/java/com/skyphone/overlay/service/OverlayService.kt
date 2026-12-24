package com.skyphone.overlay.service

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Color
import android.hardware.display.DisplayManager
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.Display
import com.skyphone.overlay.MainActivity
import com.skyphone.overlay.OverlayLog
import com.skyphone.overlay.caption.FloatingCaptions
import com.skyphone.overlay.caption.LiveTranscriber
import com.skyphone.overlay.caption.WakeRecorder
import com.skyphone.overlay.caption.WakeWord
import com.skyphone.overlay.capture.AppliedCapture
import com.skyphone.overlay.capture.Geometry
import com.skyphone.overlay.capture.ProjectionCapturer
import com.skyphone.overlay.capture.ShellCaptureDisplay
import com.skyphone.overlay.input.CommandExecutor
import com.skyphone.overlay.input.LocalInput
import com.skyphone.overlay.input.ControlInput
import com.skyphone.overlay.input.InputBackend
import com.skyphone.overlay.net.AuthManager
import com.skyphone.overlay.net.Credentials
import com.skyphone.overlay.net.RefreshOutcome
import com.skyphone.overlay.net.SignIn
import com.skyphone.overlay.net.SkydiveApi
import com.skyphone.overlay.net.SkydiveHttpException
import com.skyphone.overlay.ui.SessionStatus
import com.skyphone.overlay.ui.active
import com.skyphone.overlay.R
import com.skyphone.overlay.webrtc.RemoteCommandUpdate
import com.skyphone.overlay.webrtc.RtcEvent
import com.skyphone.overlay.webrtc.SkydiveRtcClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

class OverlayService : Service() {

    companion object {
        const val ACTION_START_SESSION = "com.skyphone.overlay.START_SESSION"
        private const val STOP = "voice.stop"
        private const val MUTE = "voice.mute"

        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_SHELL_CAPTURE = "shell_capture"
        private const val CHANNEL_ID = "skyphone_voice"

        @Volatile
        var shellCaptureActive = false
            private set

        fun notificationsVisible(context: Context): Boolean {
            val nm = context.getSystemService(NotificationManager::class.java)
            return nm.areNotificationsEnabled() &&
                nm.getNotificationChannel(CHANNEL_ID)?.importance != NotificationManager.IMPORTANCE_NONE
        }

        var failure = ""
            private set

        var lastStopReason = ""
            private set

        private const val NOTIF_ID = 1001

        @Volatile
        var instance: OverlayService? = null
            private set

        private val session = MutableStateFlow(SessionStatus.DISCONNECTED)
        val changes = session.asStateFlow()
        var status: SessionStatus
            get() = session.value
            private set(value) { session.value = value }

        fun accountReplaced() {
            accountRejected = false
        }

        fun markAccountRejected() {
            accountRejected = true
        }

        var accountRejected = false
            private set
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val handler = Handler(Looper.getMainLooper())
    private var audio: VoiceAudio? = null
    private var focus = VoiceFocus()
    private var speaking = false
    @Volatile private var captions: FloatingCaptions? = null
    private var transcriber: LiveTranscriber? = null
    private var wakeRecorder: WakeRecorder? = null
    private var progressEpoch = 0

    private val startWakeRecorderRunnable = Runnable {
        if (!status.active || !muted || inCallPaused || peerInterrupted || !WakeWord.enabled(this)) return@Runnable
        if (wakeRecorder != null) return@Runnable
        transcriber?.wakeMode = true
        transcriber?.listen(true)
        wakeRecorder = WakeRecorder { pcm, rate -> transcriber?.offer(pcm, rate, 1) }
    }

    private fun stopWakeRecorder() {
        handler.removeCallbacks(startWakeRecorderRunnable)
        val rec = wakeRecorder
        wakeRecorder = null
        rec?.close()
    }

    private var userMuted = false
    private var mediaPaused = false
    private var inCallPaused = false
    private var externalMediaPlaying = false
    private var voiceWokenDuringMedia = false
    private var pausedAtMs = 0L

    val muted: Boolean get() = userMuted || mediaPaused || inCallPaused
    val mediaAutoPaused: Boolean get() = mediaPaused && !userMuted

    private val mediaStopDebounce = Runnable {
        if (!status.active) return@Runnable
        externalMediaPlaying = false
        voiceWokenDuringMedia = false
        handler.removeCallbacks(mediaWakeIdleTimeout)
        focus.resumeManually()
        if (mediaPaused) {
            mediaPaused = false
            applyAudioState(resetTranscriber = true)
            setStatus(status)
            if (!userMuted) {
                captions?.state?.announce("媒体已停止 · 已恢复收音", 2000L)
            }
        } else {
            applyAudioState(resetTranscriber = false)
        }
    }

    private val mediaWakeIdleTimeout = Runnable {
        if (!status.active || !voiceWokenDuringMedia || !externalMediaPlaying || userMuted) return@Runnable
        if (speaking || status == SessionStatus.EXECUTING) {
            scheduleMediaWakeIdle()
            return@Runnable
        }
        voiceWokenDuringMedia = false
        mediaPaused = true
        pausedAtMs = SystemClock.elapsedRealtime()
        applyAudioState(resetTranscriber = true)
        setStatus(status)
        val wake = WakeWord.current(this)
        captions?.state?.announce("已回到待唤醒 · 说「$wake」或双击恢复", 2400L)
    }

    private fun scheduleMediaWakeIdle() {
        handler.removeCallbacks(mediaWakeIdleTimeout)
        if (voiceWokenDuringMedia && externalMediaPlaying && !muted && status.active) {
            handler.postDelayed(mediaWakeIdleTimeout, 15_000L)
        }
    }

    private fun clearCaptions(resetTranscriber: Boolean = true) {
        progressEpoch++
        val cloudSilent = muted || peerInterrupted
        val wakeActive = muted && !inCallPaused && !peerInterrupted && WakeWord.enabled(this)
        val localListen = (!cloudSilent && !inCallPaused && !peerInterrupted) || wakeActive
        transcriber?.wakeMode = wakeActive
        if (resetTranscriber || !localListen) {
            transcriber?.listen(false)
        }
        if (localListen) {
            transcriber?.listen(true)
        }
        captions?.state?.clear(cloudSilent)
    }

    private fun closeCaptions() {
        progressEpoch++
        stopWakeRecorder()
        transcriber?.close()
        transcriber = null
        captions?.close()
        captions = null
    }

    private var sampled = false
    @Volatile private var created = false
    @Volatile private var peerInterrupted = false
    private var opened = 0L
    private var permissions = 0L
    private var recovery = ReconnectPolicy()
    private var watchdog: Job? = null
    private var mediaProjection: MediaProjection? = null
    private var mirrorInput: LocalInput? = null
    private var mirrorDeath: IBinder.DeathRecipient? = null
    private var capturer: ProjectionCapturer? = null
    private var rtcClient: SkydiveRtcClient? = null
    private var executor: CommandExecutor? = null
    private var sessionJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var displayListener: DisplayManager.DisplayListener? = null
    private var appliedCapture: AppliedCapture? = null

    private sealed interface CommandWork {
        data class Execute(val updates: List<RemoteCommandUpdate>, val receivedAtMs: Long) : CommandWork
        data class Reject(val updates: List<RemoteCommandUpdate>, val code: String) : CommandWork
    }

    private val healthGuard = SessionHealthGuard()
    private var commandJob: Job? = null
    private val commandChannel = Channel<CommandWork>(32)
    private var resetStatus: Runnable? = null

    override fun onCreate() {
        super.onCreate()
        AuthManager.migrateNetwork(this)
        instance = this
        createNotificationChannel()
        scope.launch {
            for (work in commandChannel) {
                val job = launch {
                    when (work) {
                        is CommandWork.Execute -> processBatch(work.updates, work.receivedAtMs)
                        is CommandWork.Reject -> rejectBatch(work.updates, work.code)
                    }
                }
                commandJob = job
                job.join()
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            STOP -> stopSession("user_stop")
            MUTE -> if (status.active) toggleMute() else stopSelf()
            ACTION_START_SESSION -> if (!status.active) {
                opened = intent.getLongExtra("opened", SystemClock.elapsedRealtime())
                permissions = intent.getLongExtra("permissions", 0)
                val useShell = intent.getBooleanExtra(EXTRA_SHELL_CAPTURE, false)
                shellCaptureActive = useShell
                runCatching {
                    if (useShell) {
                        require(ControlInput.shellCapture) { "未处于 ADB 采屏模式" }
                        startForeground(NOTIF_ID, buildNotification("连接中"),
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
                        startSession(Activity.RESULT_OK, null, true)
                    } else {
                        val data = requireNotNull(intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java))
                        val code = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                        require(code == Activity.RESULT_OK)
                        startForeground(NOTIF_ID, buildNotification("连接中"),
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
                        startSession(code, data, false)
                    }
                }.onFailure {
                    OverlayLog.e("Voice start failed", it)
                    fail(if (useShell) "请检查麦克风权限与 ADB / Shizuku 连接" else "请检查麦克风、音频占用和共享权限")
                }
            }
            else -> stopSelf()
        }
        return START_NOT_STICKY
    }

    fun toggleMute(fromRing: Boolean = false) {
        if (!status.active || status == SessionStatus.CONNECTING) return
        val wake = WakeWord.current(this)
        if (userMuted || mediaPaused) {
            userMuted = false
            mediaPaused = false
            voiceWokenDuringMedia = false
            focus.resumeManually()
            handler.removeCallbacks(mediaWakeIdleTimeout)
            applyAudioState(resetTranscriber = true)
            setStatus(status)
            captions?.state?.announce("已恢复收音，请说…", 2000L)
        } else {
            userMuted = true
            mediaPaused = false
            voiceWokenDuringMedia = false
            pausedAtMs = SystemClock.elapsedRealtime()
            handler.removeCallbacks(mediaWakeIdleTimeout)
            applyAudioState(resetTranscriber = true)
            setStatus(status)
            val tip = if (WakeWord.enabled(this)) "已暂停收音 · 双击或说「$wake」恢复" else "已暂停收音 · 双击圆环恢复"
            captions?.state?.announce(tip, 2200L)
        }
    }

    private fun wakeByVoice() {
        if (!status.active || status == SessionStatus.CONNECTING || !muted || inCallPaused) return
        userMuted = false
        mediaPaused = false
        focus.resumeManually()
        voiceWokenDuringMedia = externalMediaPlaying
        applyAudioState(resetTranscriber = true)
        setStatus(status)
        captions?.state?.announce("已唤醒，请说…", 2400L)
        if (voiceWokenDuringMedia) scheduleMediaWakeIdle()
    }

    private fun onTranscript(text: String, isFinal: Boolean) {
        if (!status.active || peerInterrupted || inCallPaused) return
        if (muted) {
            if (!WakeWord.enabled(this)) return
            if (SystemClock.elapsedRealtime() - pausedAtMs < 650L) return
            val hit = WakeWord.matchPhrase(text, WakeWord.allPhrases(this))
            OverlayLog.i("Wake standby candidate len=${text.length} final=$isFinal matched=${hit != null}")
            if (hit != null) {
                wakeByVoice()
            }
            return
        }
        if (voiceWokenDuringMedia && text.isNotBlank()) {
            scheduleMediaWakeIdle()
        }
        captions?.state?.caption(text, isFinal)
    }

    private fun applyAudioState(resetTranscriber: Boolean = true) {
        val cloudSilent = muted || peerInterrupted
        val wakeActive = muted && !inCallPaused && !peerInterrupted && WakeWord.enabled(this)
        if (!wakeActive) {
            // Release dedicated 16 kHz AudioRecord synchronously BEFORE WebRTC starts its 48 kHz AudioRecord.
            stopWakeRecorder()
        }
        clearCaptions(resetTranscriber)
        if (cloudSilent) speaking = false
        if (cloudSilent) {
            audio?.releaseFocusForMedia()
        } else {
            audio?.requestDuckFocus()
        }
        audio?.setCommunicationActive(!cloudSilent && !externalMediaPlaying)
        // Always disable WebRTC's AudioTrack while paused so zero audio reaches cloud;
        // WakeRecorder supplies local 16 kHz PCM directly to offline FunASR once WebRTC stops recording.
        rtcClient?.setMuted(cloudSilent)
        rtcClient?.duck(cloudSilent || focus.duck || speaking)
        if (wakeActive && wakeRecorder == null && status.active) {
            handler.removeCallbacks(startWakeRecorderRunnable)
            handler.postDelayed(startWakeRecorderRunnable, 340L)
        }
    }

    private fun pauseForExternalMedia() {
        if (!status.active) return
        handler.removeCallbacks(mediaStopDebounce)
        handler.removeCallbacks(mediaWakeIdleTimeout)
        externalMediaPlaying = true
        voiceWokenDuringMedia = false
        if (!userMuted && !mediaPaused) {
            mediaPaused = true
            pausedAtMs = SystemClock.elapsedRealtime()
            OverlayLog.i("External video/livestream detected; auto-pausing cloud mic for wake-word standby")
            applyAudioState(resetTranscriber = true)
            setStatus(status)
            val tip = if (WakeWord.enabled(this)) {
                "视频/直播中 · 说「${WakeWord.current(this)}」或双击唤醒"
            } else {
                "视频/直播中 · 已暂停收音（双击唤醒）"
            }
            captions?.state?.announce(tip, 2600L)
        } else {
            audio?.releaseFocusForMedia()
            audio?.setCommunicationActive(false)
        }
    }

    private fun onMediaPlaybackChanged(playing: Boolean) {
        if (!status.active) return
        if (playing) {
            pauseForExternalMedia()
        } else if (externalMediaPlaying) {
            handler.removeCallbacks(mediaStopDebounce)
            handler.postDelayed(mediaStopDebounce, 1800L)
        }
    }

    private fun focusChanged(change: Int) {
        if (!status.active) return
        val wasPaused = focus.paused
        focus.accept(change)
        if (focus.paused && !wasPaused) {
            pauseForExternalMedia()
        } else if (!focus.paused && wasPaused && !externalMediaPlaying && mediaPaused) {
            mediaPaused = false
            applyAudioState(resetTranscriber = true)
            setStatus(status)
        } else {
            rtcClient?.duck(muted || peerInterrupted || focus.duck || speaking)
        }
    }

    private fun fail(message: String, reason: String = "interrupted") {
        failure = message
        stopSession(reason)
        status = SessionStatus.ERROR
    }

    private val showExecution = Runnable {
        if (status == SessionStatus.EXECUTING) updateNotification()
    }

    private fun setStatus(next: SessionStatus) {
        handler.removeCallbacks(showExecution)
        status = next
        updateNotification()
    }

    private fun updateNotification() {
        val nm = getSystemService(NotificationManager::class.java)
        val wake = WakeWord.current(this)
        val wakeOn = WakeWord.enabled(this)
        val text = when {
            inCallPaused -> "通话中暂停"
            mediaPaused && !userMuted -> if (wakeOn) "待唤醒（说「$wake」）" else "视频中已暂停收音"
            userMuted -> "已暂停收音"
            peerInterrupted -> "网络切换中"
            else -> status.label
        }
        runCatching { nm.notify(NOTIF_ID, buildNotification(text)) }
    }

    private fun startSession(resultCode: Int, data: Intent?, useShellCapture: Boolean) {
        recovery = ReconnectPolicy()
        accountRejected = false
        failure = ""
        lastStopReason = ""
        userMuted = false
        mediaPaused = false
        inCallPaused = false
        externalMediaPlaying = false
        voiceWokenDuringMedia = false
        pausedAtMs = 0L
        created = false
        peerInterrupted = false
        sampled = false
        val loaded = AuthManager.load(this)
        if (loaded == null || (loaded.isExpired() && loaded.refreshToken.isNullOrBlank())) {
            return fail("请重新连接账号")
        }
        var creds: Credentials = loaded
        // A new binding must never inherit commands queued for a previous session.
        val sessionInput = ControlInput.instance ?: return fail("请先启用所选控制方式")
        val shellInput = if (useShellCapture) {
            val local = sessionInput as? LocalInput ?: return fail("请先连接 Shizuku 或无线调试")
            if (!local.canMirror) return fail("当前连接未启用免共享采屏，请断开后重新连接")
            local
        } else null
        val prefs = getSharedPreferences("skyphone_prefs", Context.MODE_PRIVATE)
        focus = VoiceFocus()
        speaking = false
        audio = VoiceAudio(this, ::focusChanged, ::onMediaPlaybackChanged)
        audio?.start()
        val proxyUrl = prefs.getString("http_proxy", "").orEmpty()

        setStatus(SessionStatus.CONNECTING)
        OverlayLog.i("Starting session model=${SkydiveApi.DEFAULT_MODEL} shellCapture=$useShellCapture")

        val projection = if (useShellCapture) {
            val local = checkNotNull(shellInput)
            val death = IBinder.DeathRecipient {
                OverlayLog.w("Shell mirror binder died")
                handler.post {
                    if (mirrorInput === local && status.active) {
                        fail("ADB / Shizuku 采屏服务已断开", "mirror_stopped")
                    }
                }
            }
            if (!local.linkMirrorDeath(death)) {
                return fail("ADB / Shizuku 采屏连接不可用，请重新连接")
            }
            mirrorInput = local
            mirrorDeath = death
            null
        } else {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val mp = runCatching { mpm.getMediaProjection(resultCode, checkNotNull(data)) }
                .onFailure { OverlayLog.e("getMediaProjection 失败", it) }
                .getOrNull()
            if (mp == null) {
                fail("屏幕共享失败，请重试")
                return
            }
            mediaProjection = mp
            mp.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    OverlayLog.w("MediaProjection.Callback.onStop() triggered by system/user")
                    handler.post { if (mp === mediaProjection) fail("屏幕共享已结束", "projection_stopped") }
                }
            }, handler)
            mp
        }

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "skyphone:overlay").apply {
            acquire(30 * 60 * 1000L)
        }

        if (FloatingCaptions.enabled(this)) {
            val panel = FloatingCaptions.show(this) { toggleMute(fromRing = true) }
            captions = panel
            if (panel == null) {
                android.widget.Toast.makeText(this, "字幕未显示，请在设置中检查悬浮窗权限", android.widget.Toast.LENGTH_LONG).show()
            }
        }
        transcriber = LiveTranscriber(
            this,
            { captions?.state?.unavailable() },
            ::onTranscript,
        )
        lateinit var rtc: SkydiveRtcClient
        rtc = SkydiveRtcClient(this, transcriber?.let { it::offer }) { event ->
            if (Looper.myLooper() == Looper.getMainLooper()) {
                if (rtcClient === rtc) onRtcEvent(event)
            } else handler.post { if (rtcClient === rtc) onRtcEvent(event) }
        }
        rtcClient = rtc
        val (helper, observer) = rtc.createCapturerObserver()
        val densityDpi = resources.displayMetrics.densityDpi
        val cap = if (useShellCapture) {
            ProjectionCapturer(ShellCaptureDisplay(checkNotNull(shellInput)), densityDpi)
        } else {
            ProjectionCapturer(checkNotNull(projection), densityDpi)
        }
        cap.initialize(helper, applicationContext, observer)
        capturer = cap

        val geo = Geometry.current(this)
        appliedCapture = Geometry.nextAppliedCapture(null, geo)
        OverlayLog.i("Initial geometry: physical=${geo.physW}x${geo.physH} video=${geo.videoW}x${geo.videoH} rotation=${geo.rotation}")
        try {
            cap.startCapture(geo.videoW, geo.videoH, 15)
        } catch (e: Exception) {
            OverlayLog.e("Screen capture start failed", e)
            return fail(if (useShellCapture) "ADB / Shizuku 采屏启动失败，请检查权限或切换至「键鼠」模式" else "屏幕共享启动失败，请重试")
        }
        registerRotationMonitor()

        healthGuard.reset()

        executor = CommandExecutor(
            context = this,
            sessionInput = sessionInput,
            overlayBoundsProvider = { captions?.bounds },
            onAfterAction = { handler.post { if (rtcClient === rtc) cap.nudgeFrame() } },
            onStopCommand = {
                OverlayLog.i("Received computer.stop from model")
                resetStatus?.let { handler.removeCallbacks(it) }
                resetStatus = null
                handler.post { if (rtcClient === rtc && created && sampled) setStatus(SessionStatus.CONNECTED) }
            },
            canDispatchPhysical = { created && !peerInterrupted && !focus.paused &&
                healthGuard.canDispatchPhysical && ControlInput.instance === sessionInput },
        )

        fun connect() {
            sessionJob = scope.launch {
                try {
                    if (creds.isExpired()) {
                        if (creds.refreshToken.isNullOrBlank()) {
                            accountRejected = true
                            return@launch fail("登录已失效，请重新登录")
                        }
                        val outcome = SignIn.get(this@OverlayService).awaitFreshSession()
                        if (rtcClient !== rtc) return@launch
                        when (outcome) {
                            is RefreshOutcome.Fresh -> creds = outcome.creds
                            is RefreshOutcome.Refreshed -> creds = outcome.creds
                            is RefreshOutcome.ReauthRequired -> {
                                accountRejected = true
                                return@launch fail("登录已失效，请重新登录")
                            }
                            is RefreshOutcome.TransientFailure -> {
                                OverlayLog.w("刷新登录凭据遇到网络问题，进入重连策略")
                                return@launch retry()
                            }
                        }
                    }
                    if (creds.isExpired()) {
                        accountRejected = true
                        return@launch fail("登录已失效，请重新登录")
                    }
                    rtc.connect(creds, proxyUrl)
                } catch (e: Exception) {
                    if (rtcClient !== rtc || e is kotlinx.coroutines.CancellationException) return@launch
                    OverlayLog.e("Skydive 建联失败", e)
                    val code = (e as? SkydiveHttpException)?.status
                    accountRejected = code == 401
                    when {
                        ReconnectPolicy.transient(e) -> retry()
                        accountRejected -> fail("登录已失效，请重新登录")
                        code == 429 -> fail("额度或请求频率受限，请稍后重试")
                        else -> fail("连接失败，请检查网络和账号")
                    }
                }
            }
        }
        recovery.connecting(SystemClock.elapsedRealtime())
        val network = getSystemService(android.net.ConnectivityManager::class.java)
        watchdog = scope.launch {
            while (rtcClient === rtc) {
                delay(200)
                if (rtcClient !== rtc) return@launch
                if (getSystemService(android.media.AudioManager::class.java).isMicrophoneMute) {
                    return@launch fail("麦克风已被系统关闭，请开启后重试", "mic_muted")
                }
                val callNow = audio?.isPhoneCallActive == true
                if (callNow != inCallPaused) {
                    inCallPaused = callNow
                    applyAudioState(resetTranscriber = true)
                    updateNotification()
                }
                checkInputHealth(sessionInput)
                if (rtcClient !== rtc) return@launch
                when (recovery.tick(SystemClock.elapsedRealtime(), network.activeNetwork != null)) {
                    ReconnectPolicy.Action.CONNECT -> connect()
                    ReconnectPolicy.Action.REPLACE -> detachPeer()
                    ReconnectPolicy.Action.GIVE_UP -> return@launch fail(
                        if (shellCaptureActive) "重连超时，请检查网络后重试" else "重连超时，请检查网络后重新共享"
                    )
                    ReconnectPolicy.Action.WAIT -> Unit
                }
            }
        }
        connect()
    }

    private fun retry() {
        when (recovery.failed(SystemClock.elapsedRealtime())) {
            ReconnectPolicy.Action.REPLACE -> detachPeer()
            ReconnectPolicy.Action.GIVE_UP -> fail(
                if (shellCaptureActive) "重连失败，请检查网络后重试" else "重连失败，请检查网络后重新共享"
            )
            else -> Unit
        }
    }

    private fun interruptPeer() {
        if (peerInterrupted) return
        peerInterrupted = true
        clearCaptions()
        (ControlInput.instance as? LocalInput)?.cancelTyping()
        commandJob?.cancel()
        while (commandChannel.tryReceive().isSuccess) { /* Never replay old gestures. */ }
        resetStatus?.let { handler.removeCallbacks(it) }
        resetStatus = null
        setStatus(SessionStatus.CONNECTING)
    }

    private fun detachPeer() {
        val rtc = rtcClient ?: return
        interruptPeer()
        created = false
        sessionJob?.cancel()
        sessionJob = null
        runCatching { rtc.sendSessionClose() }
        rtc.disconnectPeerOnly()
        applyAudioState()
        OverlayLog.i("Waiting for network before reconnecting voice")
    }

    private fun ready() {
        if (!created || !sampled || status != SessionStatus.CONNECTING) return
        val restoring = peerInterrupted
        peerInterrupted = false
        if (restoring) clearCaptions()
        recovery.ready(SystemClock.elapsedRealtime())
        val elapsed = SystemClock.elapsedRealtime() - opened
        OverlayLog.i("voice readyMs=$elapsed permissionsMs=$permissions netStartMs=${elapsed - permissions}")
        setStatus(SessionStatus.CONNECTED)
    }

    private fun checkInputHealth(sessionInput: InputBackend) {
        if (ControlInput.instance !== sessionInput) fail("控制服务已断开，请重新开始语音")
        else if (getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked ||
            !getSystemService(PowerManager::class.java).isInteractive) fail("屏幕已锁定，已停止")
    }

    private fun rejectBatch(updates: List<RemoteCommandUpdate>, code: String) {
        val rtc = rtcClient ?: return
        val results = SessionHealthGuard.failedResults(updates, System::currentTimeMillis, code)
        rtc.sendCommandResults(results)
        OverlayLog.w("Rejected ${results.size} commands without execution (code=$code)")
    }

    private fun onRtcEvent(event: RtcEvent) {
        when (event) {
            RtcEvent.ChannelOpen -> Unit
            RtcEvent.AudioFailure -> fail("音频不可用，请检查麦克风和耳机")
            is RtcEvent.Speaking -> {
                speaking = !muted && event.active
                if (!peerInterrupted) captions?.state?.speaking(speaking)
                rtcClient?.duck(muted || focus.duck || speaking)
                if (voiceWokenDuringMedia) {
                    if (speaking) handler.removeCallbacks(mediaWakeIdleTimeout)
                    else scheduleMediaWakeIdle()
                }
            }
            RtcEvent.FirstSample -> {
                sampled = true
                ready()
            }
            is RtcEvent.SessionCreated -> {
                created = true
                ready()
                capturer?.nudgeFrame()
            }
            is RtcEvent.CommandBatch -> {
                val hasSessionTerminal = event.updates.any {
                    val type = it.command.optString("type")
                    type == "computer.hangup" || type == "computer.stop"
                }
                val work = if ((peerInterrupted || !created) && !hasSessionTerminal) {
                    CommandWork.Reject(event.updates, "network_interrupted")
                } else if (inCallPaused && !hasSessionTerminal) {
                    CommandWork.Reject(event.updates, "audio_interrupted")
                } else if (healthGuard.canDispatchPhysical || hasSessionTerminal) {
                    if (voiceWokenDuringMedia) handler.removeCallbacks(mediaWakeIdleTimeout)
                    CommandWork.Execute(event.updates, event.receivedAtMs)
                } else {
                    CommandWork.Reject(event.updates, SessionHealthGuard.ACCESSIBILITY_NOT_CONNECTED)
                }
                if (!commandChannel.trySend(work).isSuccess) fail("指令积压，已停止控制")
            }
            is RtcEvent.StateChanged -> when (event.state.substringAfter(": ")) {
                "FAILED" -> retry()
                "DISCONNECTED" -> {
                    recovery.network(false, SystemClock.elapsedRealtime())
                    interruptPeer()
                }
                "CONNECTED", "COMPLETED" -> {
                    recovery.network(true, SystemClock.elapsedRealtime())
                    if (peerInterrupted && created && rtcClient?.isChannelOpen == true) ready()
                }
            }
            RtcEvent.ChannelLost -> retry()
            is RtcEvent.InputAccepted, is RtcEvent.Info -> Unit
            is RtcEvent.ServerError -> fail(if (event.code == "rate_limit_exceeded")
                "额度不足，请稍后重试" else "服务异常，请重试")
            RtcEvent.ServerClosed -> fail("会话已结束")
        }
    }

    private suspend fun processBatch(updates: List<RemoteCommandUpdate>, receivedAtMs: Long) {
        if (SystemClock.elapsedRealtime() - receivedAtMs > 3500 && updates.none { it.command.optString("type") in setOf("computer.stop","computer.hangup") }) return rejectBatch(updates, "expired")
        val ex = executor ?: return
        val rtc = rtcClient ?: return
        resetStatus?.let { handler.removeCallbacks(it) }
        resetStatus = null
        val firstPhysical = updates.indexOfFirst { CommandExecutor.isPhysicalCommand(it.command) }
        if (firstPhysical >= 0 && sampled && created && status != SessionStatus.EXECUTING) {
            // Start dispatch before crossing Binder to rebuild the notification.
            status = SessionStatus.EXECUTING
            handler.post(showExecution)
        }
        val batch = try {
            // Accessibility's editor follows main-thread focus callbacks. Mouse IPC can block.
            val dispatcher = if (ControlInput.advanced) Dispatchers.IO else Dispatchers.Main.immediate
            val panel = captions
            val version = progressEpoch
            kotlinx.coroutines.withContext(dispatcher) {
                ex.executeBatch(updates, receivedAtMs) { index, result ->
                    if (index == firstPhysical && result == null) rtc.firstAction(receivedAtMs)
                    if (panel != null && CommandExecutor.isPhysicalCommand(updates[index].command)) {
                        val report = Runnable {
                            if (version == progressEpoch && rtcClient === rtc && captions === panel) {
                                panel.state.working(result == null)
                            }
                        }
                        if (Looper.myLooper() == Looper.getMainLooper()) report.run() else handler.post(report)
                    }
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            if (rtcClient === rtc) fail("操作中断，请重试")
            return
        }
        if (rtcClient !== rtc) return
        if (rtc.sendCommandResults(batch.results, batch.heldModifiers)) {
            OverlayLog.i(
                "Acked ${batch.results.size} results (batchAge=${SystemClock.elapsedRealtime() - receivedAtMs}ms, " +
                    "physical=${batch.physicalActions} totalActions=${ex.actionsExecuted.get()}, overlayIgnored=${ex.overlayClicksIgnored.get()})",
            )
        } else {
            OverlayLog.w("Failed to send ${batch.results.size} command results on DataChannel")
        }
        if (batch.hangupRequested) {
            OverlayLog.i("Received computer.hangup from model; ending session gracefully")
            stopSession("computer_hangup")
            return
        }
        if (batch.stopRequested) {
            if (created && sampled && status == SessionStatus.EXECUTING) setStatus(SessionStatus.CONNECTED)
            if (voiceWokenDuringMedia) scheduleMediaWakeIdle()
            return
        }
        if (status == SessionStatus.EXECUTING) {
            val runnable = Runnable {
                if (status == SessionStatus.EXECUTING) {
                    setStatus(SessionStatus.CONNECTED)
                    if (voiceWokenDuringMedia) scheduleMediaWakeIdle()
                }
            }
            resetStatus = runnable
            handler.postDelayed(runnable, 1800L)
        } else if (voiceWokenDuringMedia) {
            scheduleMediaWakeIdle()
        }
    }

    fun saveCaptureSnapshot(tag: String) {
        val cap = capturer
        if (cap == null) {
            OverlayLog.w("采屏尚未启动，无法保存画面")
            return
        }
        val dir = File(getExternalFilesDir("captures"), "").apply { mkdirs() }
        val file = File(dir, "android_overlay_${tag}_${System.currentTimeMillis()}.png")
        OverlayLog.i("Requesting capture snapshot")
        cap.requestSnapshot(file)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        displayChanged()
    }

    private val checkBounds = Runnable { updateDisplaySafely() }

    private fun displayChanged() {
        if (capturer == null) return
        updateDisplaySafely()
        // Some devices report the rotation before the window bounds have swapped.
        handler.removeCallbacks(checkBounds)
        handler.postDelayed(checkBounds, 250L)
    }

    private fun updateDisplaySafely() {
        if (capturer == null) return
        runCatching { applyDisplayGeometry() }
            .onFailure { OverlayLog.e("Rotation update failed", it) }
    }

    private fun applyDisplayGeometry() {
        val geo = Geometry.current(this)
        val next = Geometry.nextAppliedCapture(appliedCapture, geo) ?: return
        if (appliedCapture != null) {
            clearCaptions()
            captions?.resize()
            (ControlInput.instance as? LocalInput)?.cancelTyping()
            commandJob?.cancel()
            while (commandChannel.tryReceive().isSuccess) { /* discard stale coordinates */ }
        }
        appliedCapture = next
        OverlayLog.i(
            "Display geometry -> rotation=${next.rotation}; " +
                "physical=${geo.physW}x${geo.physH} video=${next.videoW}x${next.videoH}",
        )
        capturer?.changeCaptureFormat(next.videoW, next.videoH, 15)
    }

    private fun registerRotationMonitor() {
        val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) {}
            override fun onDisplayRemoved(displayId: Int) {}
            override fun onDisplayChanged(displayId: Int) {
                if (displayId != Display.DEFAULT_DISPLAY) return
                displayChanged()
            }
        }
        displayListener = listener
        dm.registerDisplayListener(listener, handler)
    }

    private fun stopCaptureOnly() {
        handler.removeCallbacks(checkBounds)
        displayListener?.let {
            val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
            runCatching { dm.unregisterDisplayListener(it) }
        }
        displayListener = null
        appliedCapture = null
        runCatching { capturer?.dispose() }
        capturer = null
        runCatching { rtcClient?.close() }
        rtcClient = null
    }

    fun stopSession(reason: String) {
        handler.removeCallbacks(showExecution)
        handler.removeCallbacks(mediaStopDebounce)
        handler.removeCallbacks(mediaWakeIdleTimeout)
        closeCaptions()
        OverlayLog.i("Stopping session reason=$reason")
        recovery.stop()
        lastStopReason = reason
        healthGuard.stop()
        // Both input backends can stay connected, but stopping voice revokes dispatch.
        (ControlInput.instance as? LocalInput)?.cancelTyping()
        created = false
        peerInterrupted = false
        userMuted = false
        mediaPaused = false
        inCallPaused = false
        externalMediaPlaying = false
        voiceWokenDuringMedia = false
        commandJob?.cancel()
        commandJob = null
        while (commandChannel.tryReceive().isSuccess) { /* Drop commands for the stopped session. */ }
        sessionJob?.cancel()
        sessionJob = null
        resetStatus?.let { handler.removeCallbacks(it) }
        resetStatus = null
        watchdog?.cancel()
        watchdog = null
        runCatching { rtcClient?.setMuted(true, stopping = true) }
        if (reason == "user_stop" || reason == "service_destroyed" || reason == "computer_hangup") {
            runCatching { rtcClient?.sendSessionClose() }
        }
        mirrorDeath?.let { mirrorInput?.unlinkMirrorDeath(it) }
        mirrorDeath = null
        mirrorInput = null
        runCatching { mediaProjection?.stop() }
        mediaProjection = null
        stopCaptureOnly()
        runCatching { audio?.close() }
        audio = null
        executor = null
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
        shellCaptureActive = false
        status = SessionStatus.DISCONNECTED
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (status.active) stopSession("service_destroyed")
        closeCaptions()
        scope.cancel()
        if (instance === this) {
            instance = null
        }
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(CHANNEL_ID, "语音与屏幕共享", NotificationManager.IMPORTANCE_LOW))
    }

    private fun buildNotification(text: String): Notification {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).setAction(Intent.ACTION_VIEW)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP), flags)
        fun control(action: String) = PendingIntent.getService(this, 0,
            Intent(this, OverlayService::class.java).setAction(action), flags)
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("SkyDroid · $text")
            .setContentText(if (shellCaptureActive) "ADB / Shizuku 采屏中" else "正在共享屏幕")
            .setSmallIcon(R.drawable.mark)
            .setOngoing(true)
            .setColor(Color.BLACK)
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .apply {
                if (Build.VERSION.SDK_INT >= 36 &&
                    getSystemService(NotificationManager::class.java).canPostPromotedNotifications()) {
                    setShortCriticalText(text)
                    // NotificationCompat.EXTRA_REQUEST_PROMOTED_ONGOING (platform constant hidden in SDK 36).
                    extras.putBoolean("android.requestPromotedOngoing", true)
                }
                if (status != SessionStatus.CONNECTING && text != "连接中") addAction(Notification.Action.Builder(null,
                    if (muted) "恢复收音" else "暂停收音", control(MUTE)).build())
                addAction(Notification.Action.Builder(null, "停止", control(STOP)).build())
            }
            .build()
    }
}
