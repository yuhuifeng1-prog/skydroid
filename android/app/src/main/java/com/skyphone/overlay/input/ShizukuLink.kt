package com.skyphone.overlay.input

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import rikka.shizuku.Shizuku

/** One process-wide binding. All state transitions run on the main thread. */
internal object ShizukuLink {
    const val MANAGER = "moe.shizuku.privileged.api"
    private const val PERMISSION = 504
    private const val AUTO = "auto_shizuku"
    enum class State { MISSING, STOPPED, OLD, READY, DENIED, REQUESTING, CONNECTING, CONNECTED, FAILED }
    private val state = MutableStateFlow(State.STOPPED)
    val changes = state.asStateFlow()
    private val main = Handler(Looper.getMainLooper())
    private lateinit var app: Context
    private val prefs get() = app.getSharedPreferences("skyphone_prefs", Context.MODE_PRIVATE)
    private var binding: Link? = null
    private var visible = 0
    private var waiting = false
    private val permissionTimeout = Runnable {
        waiting = false
        if (visible > 0) refresh() else state.value = State.READY
    }

    private fun endRequest() {
        waiting = false
        main.removeCallbacks(permissionTimeout)
    }

    fun enter(context: Context) {
        visible++
        if (!::app.isInitialized) {
            app = context.applicationContext
            Shizuku.addBinderReceivedListener { if (visible > 0) refresh() }
            Shizuku.addBinderDeadListener {
                endRequest()
                binding?.finish(State.STOPPED)
                state.value = State.STOPPED
            }
            Shizuku.addRequestPermissionResultListener { code, result ->
                if (code == PERMISSION && waiting) {
                    endRequest()
                    if (result == PackageManager.PERMISSION_GRANTED) {
                        prefs.edit().putBoolean(AUTO, true).apply()
                        if (visible > 0) refresh() else state.value = State.READY
                    } else state.value = State.DENIED
                }
            }
        }
        refresh()
    }

    fun leave() { visible-- }

    // Never prompt from an automatic retry. A previously paired ADB user must opt in.
    private fun refresh(explicit: Boolean = false) {
        if (!ControlInput.advanced || binding != null || waiting) return
        try {
            when {
                !Shizuku.pingBinder() -> state.value =
                    if (app.packageManager.getLaunchIntentForPackage(MANAGER) == null) State.MISSING else State.STOPPED
                Shizuku.isPreV11() || Shizuku.getVersion() < 13 -> state.value = State.OLD
                Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED -> {
                    if (Shizuku.shouldShowRequestPermissionRationale()) state.value = State.DENIED
                    else if (explicit) {
                        state.value = State.REQUESTING
                        waiting = true
                        Shizuku.requestPermission(PERMISSION)
                        main.postDelayed(permissionTimeout, 30_000)
                    } else state.value = State.READY
                }
                LocalInput.instance == null && (explicit || prefs.getBoolean(AUTO, false)) -> {
                    if (explicit) prefs.edit().putBoolean(AUTO, true).apply()
                    state.value = State.CONNECTING
                    val link = Link()
                    binding = link
                    Shizuku.bindUserService(link.args, link)
                    main.postDelayed(link.timeout, 8000)
                }
                else -> state.value = State.READY
            }
        } catch (_: Exception) {
            endRequest()
            binding?.finish(State.FAILED)
            state.value = State.FAILED
        }
    }

    fun connect() = refresh(explicit = true)
    fun modeChanged() {
        if (ControlInput.advanced) refresh() else disable()
    }

    fun disable() {
        endRequest()
        prefs.edit().putBoolean(AUTO, false).apply()
        binding?.finish(State.READY)
        refresh()
    }

    private class Link : ServiceConnection {
        val args = Shizuku.UserServiceArgs(ComponentName(app, ShizukuMouse::class.java))
            .daemon(false).processNameSuffix("mouse").debuggable(false)
            .version(app.packageManager.getPackageInfo(app.packageName, 0).longVersionCode.toInt())
        val timeout = Runnable { finish(State.FAILED) }
        private var client: LocalInput? = null
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            if (binding !== this || client != null) return
            if (!ControlInput.advanced) return finish(State.READY)
            main.removeCallbacks(timeout)
            val remote = IMouse.Stub.asInterface(service)
            if (!runCatching { remote.request("PING") }.getOrDefault(false)) return finish(State.FAILED)
            client = LocalInput.attachShizuku(remote) { main.post { finish(State.FAILED) } }
            if (client == null) return finish(State.FAILED)
            state.value = State.CONNECTED
        }

        override fun onServiceDisconnected(name: ComponentName) = finish(State.FAILED)

        fun finish(next: State) {
            if (binding !== this) return
            binding = null
            main.removeCallbacks(timeout)
            client?.let(LocalInput::drop)
            runCatching { Shizuku.unbindUserService(args, this, true) }
            state.value = next
        }
    }
}
