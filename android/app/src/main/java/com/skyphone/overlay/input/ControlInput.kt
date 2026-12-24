package com.skyphone.overlay.input

import android.app.Application
import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine

class SkyDroidApp : Application() {
    override fun onCreate() {
        super.onCreate()
        ControlInput.initialize(this)
    }
}

internal enum class ControlMode(val title: String) {
    STANDARD("无障碍"),
    ADVANCED("键鼠"),
    SHELL("ADB 采屏");

    val usesLocalInput: Boolean get() = this != STANDARD
    val usesShellCapture: Boolean get() = this == SHELL

    fun <T> select(standard: T?, advanced: T?): T? =
        if (this == STANDARD) standard else advanced

    companion object {
        fun stored(value: String?) = entries.firstOrNull { it.name == value } ?: STANDARD
    }
}

/** An unavailable selected mode must block dispatch even if the other backend is alive. */
internal object ControlInput {
    private const val KEY = "control_mode"
    private val selected = MutableStateFlow(ControlMode.STANDARD)
    private val accessibility = MutableStateFlow<SkyAccessibilityService?>(null)
    val mode get() = selected.value
    val advanced get() = mode.usesLocalInput
    val shellCapture get() = mode.usesShellCapture
    val instance: InputBackend? get() = mode.select(accessibility.value, LocalInput.instance)
    val changes = combine(selected, accessibility, LocalInput.changes) { _, _, _ -> instance }

    private fun prefs(context: Context) = context.getSharedPreferences("skyphone_prefs", Context.MODE_PRIVATE)
    fun initialize(context: Context) {
        selected.value = ControlMode.stored(prefs(context).getString(KEY, null))
    }

    fun choose(context: Context, next: ControlMode) {
        selected.value = next
        prefs(context).edit().putString(KEY, next.name).apply()
    }

    fun connected(service: SkyAccessibilityService) { accessibility.value = service }
    fun detached(service: SkyAccessibilityService) { accessibility.compareAndSet(service, null) }
}
