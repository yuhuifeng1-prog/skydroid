package com.skyphone.overlay.service

import org.json.JSONObject
import com.skyphone.overlay.webrtc.RemoteCommandUpdate

enum class AccessibilityHealth {
    CONNECTED,
    REBINDING,
    REVOKED,
    TIMED_OUT,
    STOPPED,
}

class SessionHealthGuard(
    private val graceMs: Long = 3_000L,
) {
    var health: AccessibilityHealth = AccessibilityHealth.CONNECTED
        private set
    private var disconnectedAtMs = -1L

    val canDispatchPhysical: Boolean get() = health == AccessibilityHealth.CONNECTED

    fun observe(connected: Boolean, enabledInSettings: Boolean, nowMs: Long): AccessibilityHealth {
        if (health == AccessibilityHealth.STOPPED ||
            health == AccessibilityHealth.REVOKED ||
            health == AccessibilityHealth.TIMED_OUT
        ) {
            return health
        }
        if (!connected) {
            health = when {
                !enabledInSettings -> AccessibilityHealth.REVOKED
                health != AccessibilityHealth.REBINDING -> {
                    disconnectedAtMs = nowMs
                    AccessibilityHealth.REBINDING
                }
                nowMs >= disconnectedAtMs && nowMs - disconnectedAtMs >= graceMs -> AccessibilityHealth.TIMED_OUT
                else -> AccessibilityHealth.REBINDING
            }
        } else {
            health = AccessibilityHealth.CONNECTED
            disconnectedAtMs = -1L
        }
        return health
    }

    fun reset() {
        health = AccessibilityHealth.CONNECTED
        disconnectedAtMs = -1L
    }

    fun stop() {
        health = AccessibilityHealth.STOPPED
        disconnectedAtMs = -1L
    }

    companion object {
        const val ACCESSIBILITY_NOT_CONNECTED = "accessibility_not_connected"

        fun failedResults(
            updates: List<RemoteCommandUpdate>,
            wallClockMs: () -> Long,
            code: String = ACCESSIBILITY_NOT_CONNECTED,
        ): List<JSONObject> = updates.map { u ->
            JSONObject()
                .put("command_id", u.commandId)
                .put("status", "failed")
                .put("timestamp", wallClockMs().toDouble())
                .put("code", code)
        }
    }
}
