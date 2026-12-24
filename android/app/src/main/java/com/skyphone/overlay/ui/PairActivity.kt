package com.skyphone.overlay.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.InputFilter
import android.text.InputType
import android.view.*
import android.widget.*
import com.skyphone.overlay.input.LocalInput
import com.skyphone.overlay.input.ControlInput
import com.skyphone.overlay.input.ControlMode
import com.skyphone.overlay.input.SkyAccessibilityService
import com.skyphone.overlay.input.ShizukuLink
import com.skyphone.overlay.input.ShizukuLink.State
import com.skyphone.overlay.service.InputStandby
import com.skyphone.overlay.service.OverlayService
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.combine

class PairActivity : Activity() {
    private val jobs = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var status: TextView
    private lateinit var modeSummary: TextView
    private lateinit var view: ScrollView
    private lateinit var shizukuHint: TextView
    private lateinit var shizukuButton: TextView
    private lateinit var fallbackButton: TextView
    private lateinit var fallback: LinearLayout
    private lateinit var tests: LinearLayout
    private lateinit var probeCopy: TextView
    private lateinit var probeButton: TextView
    private lateinit var standard: LinearLayout
    private lateinit var advanced: LinearLayout
    private lateinit var disconnect: TextView
    private lateinit var accessGuide: LinearLayout
    private lateinit var accessTest: LinearLayout
    private val tabs = mutableMapOf<ControlMode, TextView>()
    private var busy = false
    private val accent get() = if (dark) 0xff69dfcb.toInt() else 0xff006d60.toInt()

    private fun number(hintText: String, length: Int = 5, secret: Boolean = false) = EditText(this).apply {
        hint = hintText
        setTextColor(ink)
        setHintTextColor(muted)
        textSize = 16f
        setSingleLine()
        isSaveEnabled = false
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        inputType = InputType.TYPE_CLASS_NUMBER or (if (secret) InputType.TYPE_NUMBER_VARIATION_PASSWORD else 0)
        filters = arrayOf(InputFilter.LengthFilter(length))
        setPadding(dp(14),dp(12),dp(12),dp(12))
        background = shape(soft,14)
    }

    private fun update(text: String) {
        status.text = text
        status.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }

    private fun work(pairing: Boolean, action: () -> Unit) {
        if (!ControlInput.advanced || busy || LocalInput.instance != null) return
        ShizukuLink.disable()
        busy = true
        renderOptions()
        currentFocus?.clearFocus()
        window.insetsController?.hide(WindowInsets.Type.ime())
        update(if (pairing) "正在配对…" else "正在连接本机…")
        jobs.launch {
            val result = withContext(Dispatchers.IO) { runCatching { action() } }
            busy = false
            renderOptions()
            result.fold({
                if (pairing) {
                    activate(null)
                } else {
                    runCatching { InputStandby.start(this@PairActivity) }.fold({
                        update("已激活 · 可关闭 Wi-Fi，使用移动数据")
                        view.post { view.fullScroll(View.FOCUS_DOWN) }
                    }, {
                        LocalInput.disconnect()
                        update("请保持此页面在前台，再次激活键鼠")
                    })
                }
            }, { err ->
                val reason = if (err is IllegalStateException || err is IllegalArgumentException)
                    err.message?.take(55).orEmpty() else err.javaClass.simpleName
                val hint = if (pairing) "请保持系统配对弹窗打开，检查配对码与配对端口" else
                    "已配对时只需填写无线调试主页的连接端口，再点激活"
                update("未成功 · $reason\n$hint")
            })
        }
    }

    private fun activate(port: Int?) {
        if (LocalInput.instance != null) return update("已激活 · 可使用移动数据")
        work(false) { LocalInput.connect(applicationContext,port) }
    }

    private fun pairPrompt() {
        if (!ControlInput.advanced || busy || LocalInput.instance != null) return
        ShizukuLink.disable()
        if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 16)
        } else {
            PairReply.show(this)
            update("请打开无线调试，在配对弹窗显示时回复通知")
            runCatching { startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)) }
        }
    }

    private fun shizukuAction() {
        if (busy || LocalInput.instance != null) return
        val intent = when (ShizukuLink.changes.value) {
            State.MISSING, State.OLD -> Intent(Intent.ACTION_VIEW, Uri.parse("https://shizuku.rikka.app/zh-hans/download/"))
            State.STOPPED, State.DENIED -> packageManager.getLaunchIntentForPackage(ShizukuLink.MANAGER)
            else -> return ShizukuLink.connect()
        }
        runCatching { startActivity(checkNotNull(intent)) }
            .onFailure { update("无法打开，请手动安装或启动 Shizuku") }
    }

    private fun selectMode(mode: ControlMode) {
        if (busy || mode == ControlInput.mode) return
        if (OverlayService.status.active) return update("请先结束语音会话")
        ControlInput.choose(this, mode)
        ShizukuLink.modeChanged()
        if (!ControlInput.advanced) {
            LocalInput.disconnect()
            stopService(Intent(this, InputStandby::class.java))
            PairReply.cancel(this)
        }
        renderOptions()
        showConnection()
        view.scrollTo(0, 0)
    }

    private fun showConnection() {
        update(when (val input = ControlInput.instance) {
            is SkyAccessibilityService -> "无障碍服务已连接"
            is LocalInput -> when {
                ControlInput.shellCapture && !input.canMirror ->
                    "请点右上角「断开」后重新连接以启用免共享采屏"
                ControlInput.shellCapture && input.viaShizuku ->
                    "Shizuku 已连接 · 免共享采屏已就绪"
                ControlInput.shellCapture ->
                    "已激活 · 免共享采屏已就绪（可使用移动数据）"
                input.viaShizuku -> "Shizuku 已连接 · 可使用移动数据"
                else -> "已激活 · 可使用移动数据"
            }
            else -> when {
                ControlInput.shellCapture -> "ADB / Shizuku 未连接"
                ControlInput.advanced -> "键鼠未连接"
                else -> "请开启 SkyDroid 语音控制"
            }
        })
    }

    private fun renderOptions() {
        val useKeys = ControlInput.advanced
        modeSummary.text = when (ControlInput.mode) {
            ControlMode.STANDARD -> "选中即保存，下次启动仍使用此方式。"
            ControlMode.ADVANCED -> "选中即保存 · 键鼠操作 + 系统屏幕共享（开始时弹窗确认）。"
            ControlMode.SHELL -> "选中即保存 · 通过 Shizuku 或无线调试同时接管键鼠与采屏，无「屏幕共享中」提示。"
        }
        standard.visibility = if (useKeys) View.GONE else View.VISIBLE
        advanced.visibility = if (useKeys) View.VISIBLE else View.GONE
        disconnect.visibility = if (useKeys) View.VISIBLE else View.INVISIBLE
        for ((mode, tab) in tabs) {
            val selected = mode == ControlInput.mode
            tab.isSelected = selected
            tab.setTextColor(if (selected) accent else muted)
            tab.action(if (selected) paper else android.graphics.Color.TRANSPARENT, 14) { selectMode(mode) }
            tab.elevation = if (selected) dp(1).toFloat() else 0f
            tab.isEnabled = !busy
        }
        if (!useKeys) {
            val ready = ControlInput.instance != null
            accessGuide.visibility = if (ready) View.GONE else View.VISIBLE
            accessTest.visibility = if (ready) View.VISIBLE else View.GONE
            return
        }
        val state = ShizukuLink.changes.value
        val active = LocalInput.instance
        val connecting = state == State.CONNECTING || state == State.REQUESTING
        val (title, hint) = when (state) {
            State.MISSING -> "下载 Shizuku" to "可选安装。首次启动后，在这里授权一次，日常只需打开 SkyDroid。"
            State.STOPPED -> "打开 Shizuku" to "请先启动 Shizuku 服务，再返回这里。手机重启后通常需要重新启动服务。"
            State.OLD -> "更新 Shizuku" to "请安装 Shizuku 13 或更新版本。"
            State.DENIED -> "管理 Shizuku 授权" to "请在 Shizuku 的「已授权的应用」中允许 SkyDroid，再返回这里连接。"
            State.READY -> "连接 Shizuku" to "授权后，打开 SkyDroid 将自动连接运行中的 Shizuku。点「断开」可取消自动连接。"
            State.REQUESTING -> "等待授权…" to "请在 Shizuku 提示中确认是否允许 SkyDroid 使用键鼠。"
            State.CONNECTING -> "正在连接…" to "正在启动本机键鼠服务。"
            State.CONNECTED -> "" to "打开 SkyDroid 会自动重连。点「断开」可关闭自动连接，Shizuku 仍会运行。"
            State.FAILED -> "重试连接" to "Shizuku 连接失败。请检查服务和授权，也可使用下方的无线调试。"
        }
        shizukuHint.text = if (active != null && !active.viaShizuku)
            "通过无线调试激活。要改用 Shizuku，请先点右上角「断开」。" else hint
        shizukuButton.text = title
        shizukuButton.visibility = if (active == null && !busy) View.VISIBLE else View.GONE
        shizukuButton.isEnabled = !connecting
        tests.visibility = if (active == null) View.GONE else View.VISIBLE
        if (ControlInput.shellCapture) {
            probeCopy.text = "在测试窗口验证鼠标点击、滚轮、数字 7 按键，并测试一次免共享采屏（不弹窗、不录音）。"
            probeButton.text = "测试键鼠与免共享采屏"
        } else {
            probeCopy.text = "在测试窗口发送一次鼠标点击、滚轮和数字 7 按键。无需录音或共享屏幕。"
            probeButton.text = "测试鼠标和键盘"
        }
        fallbackButton.visibility = if (active == null && !connecting && !busy) View.VISIBLE else View.GONE
        if (active != null || connecting) fallback.visibility = View.GONE
        fallbackButton.text = if (fallback.visibility == View.VISIBLE) "收起无线调试" else "使用无线调试配对"
    }

    override fun onRequestPermissionsResult(requestCode:Int, permissions:Array<out String>, grantResults:IntArray) {
        super.onRequestPermissionsResult(requestCode,permissions,grantResults)
        if (requestCode==16 && grantResults.firstOrNull()==android.content.pm.PackageManager.PERMISSION_GRANTED)
            pairPrompt()
        else update("通知不可用，请使用分屏配对")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setDecorFitsSystemWindows(false)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val pairPort = number("配对端口")
        val pairCode = number("六位配对码",6,true)
        val connectPort = number("连接端口（留空自动发现）")
        status = label("",15,accent,true)
        val root = stack().apply {
            setBackgroundColor(paper)
            setOnApplyWindowInsetsListener { v, insets ->
                val pad=insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime() or WindowInsets.Type.displayCutout())
                v.setPadding(pad.left+dp(20),pad.top+dp(8),pad.right+dp(20),pad.bottom+dp(6))
                insets
            }
            put(stack(false).apply {
                put(icon(Glyph.BACK,"返回",soft) { finish() },w=dp(44),h=dp(44))
                put(label("默认控制方式",21,ink,true),w=0,weight=1f)
                disconnect = label("断开",15,accent).apply { action {
                    if (!busy) {
                        ShizukuLink.disable()
                        LocalInput.disconnect()
                        OverlayService.instance?.stopSession("user_stop")
                        stopService(Intent(this@PairActivity, InputStandby::class.java))
                        update("已断开 · 自动连接已关闭")
                    }
                } }
                put(disconnect,w=dp(56))
            })
            put(stack(false).apply {
                setPadding(dp(4), dp(4), dp(4), dp(4))
                background = shape(soft, 18)
                for (mode in ControlMode.entries) {
                    val tab = label(mode.title, 15, ink, true).apply { setSingleLine() }
                    tabs[mode] = tab
                    put(tab, w=0, weight=if (mode == ControlMode.SHELL) 1.15f else 1f)
                }
            }, 12)
            modeSummary = label("选中即保存，下次启动仍使用此方式。", 14, muted)
            put(modeSummary, 12)
            put(status,8)
        }
        val content = stack().apply {
            setPadding(0,dp(10),0,dp(22))
            fun LinearLayout.copy(text:String,heading:Boolean=false) {
                put(label(text,if (heading) 19 else 15,if (heading) ink else muted,heading).apply {
                    gravity=Gravity.START
                    setLineSpacing(2f,1.15f)
                },if (heading) 20 else 9)
            }
            standard = stack().apply {
                accessGuide = stack().apply {
                    copy("开启无障碍服务", true)
                    copy("无需开发者选项、Wi-Fi 或 Shizuku。授权后，SkyDroid 可执行点击、滑动、返回和文字输入。")
                    copy("进入系统设置，找到「SkyDroid 语音控制」并开启，再返回这里。仅在你开始自检或语音会话后执行操作。")
                    put(button("前往无障碍设置", true) { openAccessibility() }, 16)
                    copy("找不到开关？请在「已下载的应用」或「已安装的服务」中查看。若系统提示设置受限，请先确认安装包来源可信。")
                }
                put(accessGuide)
                accessTest = stack().apply {
                    copy("免登录自检", true)
                    copy("在测试窗口内点击、滑动并输入「你好」。不录音，不共享屏幕。")
                    put(button("测试点击、滑动和输入", true) { accessibilityProbe() }, 16)
                    put(button("完成") { finish() }, 12)
                    copy("停止语音后不再执行操作。可随时在系统设置中关闭无障碍服务。")
                    put(button("管理无障碍权限") { openAccessibility() }, 12)
                }
                put(accessTest)
            }
            put(standard)
            advanced = stack().apply {
                put(label("键鼠连接",19,ink,true).apply { gravity = Gravity.START },12)
                shizukuHint = label("",15,muted).apply { gravity = Gravity.START }
                put(shizukuHint,10)
                shizukuButton = button("",true) { shizukuAction() }
                put(shizukuButton,14)
                fallback = stack().apply { visibility = View.GONE }
                fallbackButton = button("使用无线调试配对") {
                    fallback.visibility = if (fallback.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                    renderOptions()
                }
                put(fallbackButton,10)
                put(fallback)
                fallback.apply {
                    copy("1   首次配对",true)
                    copy("连接可信 Wi-Fi。点下方按钮后打开无线调试 → 使用配对码配对设备，保持弹窗打开，下拉通知栏，回复六位配对码。")
                    put(button("通知栏配对",true) { if (!busy) pairPrompt() },12)
                    copy("通知不可用？将此页与设置分屏，填入弹窗中冒号后的端口和六位码。")

                    put(stack(false).apply {
                        put(pairPort,w=0,weight=1f)
                        put(View(context),w=dp(10),h=1)
                        put(pairCode,w=0,weight=1.3f)
                    },12)
                    put(button("手动配对") {
                        val p=pairPort.text.toString().toIntOrNull() ?: 0
                        val code=pairCode.text.toString()
                        pairCode.text.clear()
                        work(true) { LocalInput.pair(p,code) }
                    },12)
                    copy("2   激活本机键鼠",true)
                    copy("已配对可直接激活。自动发现失败时，填写无线调试主页「IP 地址和端口」中的连接端口。激活后可关闭无线调试和 Wi-Fi。")
                    put(connectPort,10)
                    put(button("激活本机键鼠",true) { activate(connectPort.text.toString().toIntOrNull()) },12)
                }
                tests = stack().apply {
                    copy("免登录自检",true)
                    probeCopy = label("在测试窗口发送一次鼠标点击、滚轮和数字 7 按键。无需录音或共享屏幕。", 15, muted).apply {
                        gravity = Gravity.START
                        setLineSpacing(2f, 1.15f)
                    }
                    put(probeCopy, 9)
                    probeButton = button("测试鼠标和键盘") { if (!busy) probe() }
                    put(probeButton,10)
                    put(button("完成",true) { if (!busy) finish() },12)
                    copy("停止语音后键鼠继续待命。点「断开」可结束待命和语音。")
                }
                put(tests)
            }
            put(advanced)
        }
        view = ScrollView(this).apply { addView(content) }
        root.put(view,4,h=0,weight=1f)
        setContentView(root)
        showConnection()
        jobs.launch {
            var previous = ControlInput.instance
            combine(ControlInput.changes, ShizukuLink.changes) { input, _ -> input }.collect { input ->
                renderOptions()
                if (input !== previous && !busy) showConnection()
                previous = input
            }
        }
    }

    private fun openAccessibility() {
        runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
            .onFailure { update("请在系统设置中搜索「无障碍」") }
    }

    private fun accessibilityProbe() {
        if (OverlayService.status.active) return update("请先结束语音会话")
        val service = ControlInput.instance as? SkyAccessibilityService ?: return showConnection()
        var tapped = false
        var swiped = false
        var start = 0f
        val area = label("请保持此窗口在前台", 16, accent, true).apply {
            background = shape(soft, 14)
            setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> start = event.x
                    MotionEvent.ACTION_UP -> {
                        val distance = kotlin.math.abs(event.x - start)
                        if (distance < dp(6)) tapped = true
                        if (distance > width * .35f) swiped = true
                    }
                }
                true
            }
        }
        val editor = EditText(this).apply {
            hint = "测试输入"
            isSingleLine = true
            showSoftInputOnFocus = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            isSaveEnabled = false
        }
        val dialog = AlertDialog.Builder(this).setTitle("无障碍自检").setView(stack().apply {
            setPadding(dp(18), dp(12), dp(18), dp(4))
            put(area, h=dp(112))
            put(editor, 8)
        }).setPositiveButton("关闭", null).show()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        editor.requestFocus()
        val job = jobs.launch {
            delay(500)
            fun ready() = dialog.isShowing && area.hasWindowFocus() && ControlInput.instance === service &&
                area.getGlobalVisibleRect(Rect()) && !OverlayService.status.active
            fun point(ratio: Float): Pair<Float, Float> {
                val pos = IntArray(2)
                area.getLocationOnScreen(pos)
                return pos[0] + area.width * ratio to pos[1] + area.height / 2f
            }
            if (!ready()) return@launch
            val (x, y) = point(.5f)
            service.tap(x, y)
            delay(120)
            if (!ready()) return@launch
            service.swipe(listOf(point(.18f), point(.82f)), 260)
            delay(120)
            if (!ready()) return@launch
            editor.requestFocus()
            delay(260)
            if (!ready() || !editor.hasFocus()) return@launch
            if (service.inputMethod?.currentInputEditorInfo?.packageName == packageName) {
                service.typeText("你好")
            }
            delay(350)
            val typed = editor.text.toString() == "你好"
            fun result(ok: Boolean) = if (ok) "通过" else "未收到"
            area.text = "点击  ${result(tapped)}\n滑动  ${result(swiped)}\n中文输入  ${result(typed)}"
            if (ready()) update(if (tapped && swiped && typed) "自检全部通过" else "部分操作未收到，请检查权限后重试")
        }
        dialog.setOnDismissListener { job.cancel() }
    }

    private fun probe() {
        if (OverlayService.status.active) return update("请先结束语音会话")
        val client=LocalInput.instance ?: return update("请先连接本机")
        var mouse=false
        var key=false
        var wheel=false
        val target=label("请保持窗口在前台",17,accent,true).apply {
            background=shape(soft,16)
            isFocusableInTouchMode=true
            isFocusable=true
            setOnTouchListener { _, e ->
                if (e.actionMasked == MotionEvent.ACTION_DOWN && e.isFromSource(InputDevice.SOURCE_MOUSE)
                    && e.getToolType(0)==MotionEvent.TOOL_TYPE_MOUSE) mouse=true
                true
            }
            setOnGenericMotionListener { _,e ->
                if (e.actionMasked==MotionEvent.ACTION_SCROLL && e.isFromSource(InputDevice.SOURCE_MOUSE)) wheel=true
                true
            }
            setOnKeyListener { _,code,e ->
                if (code==KeyEvent.KEYCODE_7 && e.isFromSource(InputDevice.SOURCE_KEYBOARD)) { key=true; true } else false
            }
        }
        val dialog=AlertDialog.Builder(this).setTitle("本机输入自检").setView(stack().apply {
            setPadding(dp(20),dp(16),dp(20),dp(4))
            put(target,h=dp(132))
        }).setPositiveButton("关闭",null).show()
        target.requestFocus()
        val job=jobs.launch {
            delay(600)
            val rect=Rect()
            if (!target.hasWindowFocus() || !target.getGlobalVisibleRect(rect)) return@launch
            val loc=IntArray(2)
            target.getLocationOnScreen(loc)
            val x=loc[0]+target.width/2f
            val y=loc[1]+target.height/2f
            withContext(Dispatchers.IO) { client.tap(x,y) }
            delay(120)
            if (!target.hasWindowFocus()) return@launch
            withContext(Dispatchers.IO) { client.wheel(x,y,0f,120f) }
            delay(120)
            if (!target.hasWindowFocus()) return@launch
            target.requestFocus()
            withContext(Dispatchers.IO) { client.typeText("7") }
            val checkMirror = ControlInput.shellCapture
            var mirrored = false
            if (checkMirror) {
                mirrored = withContext(Dispatchers.IO) {
                    val reader = android.media.ImageReader.newInstance(
                        320, 320, android.graphics.PixelFormat.RGBA_8888, 2
                    )
                    val token = android.os.Binder()
                    try {
                        if (!client.startMirror(token, reader.surface, 320, 320, resources.displayMetrics.densityDpi)) {
                            false
                        } else {
                            var got = false
                            repeat(15) {
                                if (!got) {
                                    reader.acquireLatestImage()?.let { img ->
                                        got = img.width > 0 && img.height > 0
                                        img.close()
                                    }
                                    if (!got) delay(40)
                                }
                            }
                            got
                        }
                    } finally {
                        client.stopMirror()
                        runCatching { reader.close() }
                    }
                }
            }
            delay(250)
            fun check(v:Boolean) = if(v) "通过" else "未收到"
            target.text = buildString {
                append("鼠标  ${check(mouse)}\n滚轮  ${check(wheel)}\n键盘  ${check(key)}")
                if (checkMirror) append("\n采屏  ${if (mirrored) "通过" else "失败"}")
            }
            if (LocalInput.instance === client) {
                val allOk = mouse && wheel && key && (!checkMirror || mirrored)
                update(if (allOk) "自检全部通过" else "请检查系统的调试输入或采屏权限")
            }
        }
        dialog.setOnDismissListener { job.cancel() }
    }

    override fun onResume() {
        super.onResume()
        ShizukuLink.enter(this)
        renderOptions()
        if (!ControlInput.advanced) return
        PairReply.message?.let {
            update(it)
            PairReply.message=null
            if (PairReply.activationPending.compareAndSet(true, false)) activate(null)
        }
    }
    override fun onPause() {
        ShizukuLink.leave()
        super.onPause()
    }
    override fun onDestroy() {
        if (busy && LocalInput.instance == null) LocalInput.disconnect()
        jobs.cancel()
        super.onDestroy()
    }
}
