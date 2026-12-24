package com.skyphone.overlay.input

import android.content.Context
import android.graphics.Rect
import android.os.SystemClock
import com.skyphone.overlay.OverlayLog
import com.skyphone.overlay.capture.Geometry
import com.skyphone.overlay.capture.ScreenGeometry
import com.skyphone.overlay.webrtc.RemoteCommandUpdate
import com.skyphone.overlay.webrtc.SkydiveRtcClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

data class BatchResult(
    val results: List<JSONObject>,
    val stopRequested: Boolean,
    val physicalActions: Int,
    val hangupRequested: Boolean = false,
    val heldModifiers: List<String> = emptyList(),
)

class CommandExecutor internal constructor(
    private val geometryProvider: () -> ScreenGeometry,
    private val overlayBoundsProvider: () -> ScreenBounds?,
    private val backendProvider: () -> InputBackend?,
    private val appLauncher: (String) -> String = { AppLauncher.NOT_FOUND },
    private val onAfterAction: () -> Unit = {},
    private val onStopCommand: () -> Unit = {},
    private val elapsedClock: () -> Long = { SystemClock.elapsedRealtime() },
    private val wallClock: () -> Long = { System.currentTimeMillis() },
    private val sleeper: suspend (Long) -> Unit = { delay(it) },
    private val canDispatchPhysical: () -> Boolean = { true },
) {
    constructor(
        context: Context,
        sessionInput: InputBackend,
        overlayBoundsProvider: () -> Rect?,
        onAfterAction: () -> Unit = {},
        onStopCommand: () -> Unit = {},
        canDispatchPhysical: () -> Boolean = { true },
    ) : this(
        geometryProvider = { Geometry.current(context) },
        overlayBoundsProvider = {
            overlayBoundsProvider()?.let { ScreenBounds(it.left, it.top, it.right, it.bottom) }
        },
        backendProvider = { sessionInput.takeIf { it === ControlInput.instance } },
        appLauncher = { "use_mouse_on_launcher_instead" },
        onAfterAction = onAfterAction,
        onStopCommand = onStopCommand,
        canDispatchPhysical = canDispatchPhysical,
    )

    private var cursorVx = 240.0
    private var cursorVy = 528.0
    private var cursorInitialized = false
    private var lastRotation = -1
    private var dragging = false
    private val dragPoints = ArrayList<Pair<Float, Float>>()
    private val heldModifiers = ArrayList<String>()
    private var modifiersHeldSinceMs: Long? = null

    val actionsExecuted = AtomicLong(0)
    val overlayClicksIgnored = AtomicLong(0)

    fun currentHeldModifiers(nowMs: Long = elapsedClock()): List<String> {
        pruneExpiredModifiers(nowMs)
        return heldModifiers.toList()
    }

    private fun pruneExpiredModifiers(nowMs: Long): Boolean {
        val since = modifiersHeldSinceMs ?: return false
        if (nowMs - since >= MODIFIER_HOLD_TIMEOUT_MS) {
            heldModifiers.clear()
            modifiersHeldSinceMs = null
            return true
        }
        return false
    }

    private fun releaseAllModifiers() {
        heldModifiers.clear()
        modifiersHeldSinceMs = null
    }

    suspend fun executeBatch(
        updates: List<RemoteCommandUpdate>,
        receivedAtMs: Long,
        progress: ((Int, Boolean?) -> Unit)? = null,
    ): BatchResult {
        val results = ArrayList<JSONObject>(updates.size)
        var stopRequested = false
        var hangupRequested = false
        var physicalActions = 0
        for ((index, u) in updates.withIndex()) {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            progress?.invoke(index, null)
            val t0 = elapsedClock()
            val nowWallMs = wallClock().toDouble()
            val outcome = if (hangupRequested) {
                Outcome(false, "session_hung_up", "after_hangup")
            } else {
                try {
                    executeOne(u.command)
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    OverlayLog.e("Command execution threw", t)
                    Outcome(false, "execution_exception")
                }
            }
            val injectMs = elapsedClock() - t0
            val totalMs = elapsedClock() - receivedAtMs
            val ntpAge = frameAgeMs(u.inputVideoCaptureNtpMs, wallClock())
            val cmdType = u.command.optString("type").takeIf { it.matches(CMD_TYPE_REGEX) } ?: "other"
            if (outcome.ok) {
                actionsExecuted.incrementAndGet()
                if (outcome.physical) physicalActions++
            }
            val result = JSONObject()
                .put("command_id", u.commandId)
                .put("status", if (outcome.ok) "succeeded" else "failed")
                .put("timestamp", nowWallMs)
            if (!outcome.ok) {
                result.put("code", outcome.code?.takeIf { it.isNotBlank() } ?: "execution_failed")
            }
            results.add(result)
            progress?.invoke(index, outcome.ok && outcome.physical)
            val statusLog = if (outcome.ok) "ok" else "FAIL:${result.getString("code")}"
            OverlayLog.i(
                "[action] $cmdType ${outcome.detail} -> $statusLog " +
                    "(inject=${injectMs}ms batchAge=${totalMs}ms frameNtpAge=${ntpAge ?: -1}ms)",
            )
            if (outcome.ok && cmdType == "computer.hangup") {
                hangupRequested = true
            } else if (cmdType == "computer.stop") {
                stopRequested = true
            }
        }
        if (physicalActions > 0) onAfterAction()
        if (stopRequested && !hangupRequested) onStopCommand()
        return BatchResult(results, stopRequested, physicalActions, hangupRequested, currentHeldModifiers())
    }

    internal data class Outcome(
        val ok: Boolean,
        val code: String? = null,
        val detail: String = "",
        val physical: Boolean = false,
    )

    private suspend fun executeOne(cmd: JSONObject): Outcome {
        val type = cmd.optString("type")
        val expired = pruneExpiredModifiers(elapsedClock())
        when (type) {
            "computer.sleep" -> {
                val ms = cmd.optDouble("ms", 0.0).coerceIn(0.0, 30_000.0).toLong()
                if (ms > 0) sleeper(ms)
                return Outcome(true, detail = "sleep ${ms}ms")
            }
            "computer.stop" -> {
                releaseAllModifiers()
                return Outcome(true, detail = "stop")
            }
            "computer.hangup" -> {
                releaseAllModifiers()
                return Outcome(true, detail = "hangup")
            }
            "computer.wait" -> return Outcome(true, detail = "wait")
            "computer.launch_app", "computer.open_app" -> {
                val app = cmd.optString("app").ifEmpty { cmd.optString("package") }.ifEmpty { cmd.optString("name") }
                val status = appLauncher(app)
                val ok = status == AppLauncher.SUCCEEDED
                return Outcome(ok, if (ok) null else status, "launch_app", physical = ok)
            }
        }
        if (type !in ACCESSIBILITY_COMMANDS) {
            return Outcome(true, detail = "unsupported_noop")
        }
        if (type == "computer.text" || type == "computer.type") {
            releaseAllModifiers()
            if (cmd.optString("text").isEmpty()) return Outcome(true, detail = "text chars=0 empty_noop")
        }
        var resolvedHotkeyChord: String? = null
        if (type == "computer.hold") {
            if (hasNonNull(cmd, "character") || (hasNonNull(cmd, "key") && hasNonNull(cmd, "button"))) {
                return Outcome(false, "ambiguous_key_change")
            }
            val rawKey = cmd.optString("key").ifEmpty { cmd.optString("button") }
            val mod = SkydiveRtcClient.normalizeModifier(rawKey)
            if (mod != null) {
                if (mod in heldModifiers) return Outcome(false, "invalid_modifier_transition")
                if (modifiersHeldSinceMs == null) modifiersHeldSinceMs = elapsedClock()
                heldModifiers.add(mod)
                return Outcome(true, detail = "hold $mod")
            }
            if (!rawKey.trim().equals("left", ignoreCase = true)) {
                return Outcome(false, "unsupported_modifier")
            }
        }
        if (type == "computer.release") {
            if (hasNonNull(cmd, "character")) return Outcome(false, "ambiguous_key_change")
            val rawKey = cmd.optString("key")
            val rawButton = cmd.optString("button")
            if (rawKey.isNotEmpty()) {
                if (rawButton.isNotEmpty()) return Outcome(false, "ambiguous_key_change")
                val mod = SkydiveRtcClient.normalizeModifier(rawKey)
                if (mod != null) {
                    if (mod !in heldModifiers) {
                        return Outcome(false, if (expired) "modifier_hold_expired" else "invalid_modifier_transition")
                    }
                    heldModifiers.remove(mod)
                    if (heldModifiers.isEmpty()) modifiersHeldSinceMs = null
                    return Outcome(true, detail = "release $mod")
                }
                if (!rawKey.trim().equals("left", ignoreCase = true)) {
                    return Outcome(false, "invalid_pointer_release")
                }
            } else {
                if (rawButton.isNotEmpty() && !rawButton.trim().equals("left", ignoreCase = true)) {
                    return Outcome(false, "invalid_pointer_release")
                }
                releaseAllModifiers()
            }
        }
        if (type == "computer.hotkey") {
            if (hasNonNull(cmd, "key") || hasNonNull(cmd, "character") || hasNonNull(cmd, "button")) {
                return Outcome(false, "ambiguous_key_command")
            }
            val keys = cmd.optJSONArray("keys")
            val name = cmd.optString("name").ifEmpty {
                if (keys != null && keys.length() == 1) keys.optString(0) else ""
            }
            if (expired) return Outcome(false, "modifier_hold_expired")
            resolvedHotkeyChord = SkydiveRtcClient.symbolicHotkeyChord(name, heldModifiers)
                ?: return Outcome(false, "unsupported_hotkey")
        }
        var rawPressKey = ""
        if (type == "computer.press" || type == "computer.key") {
            if (hasNonNull(cmd, "button") ||
                (hasNonNull(cmd, "character") && (hasNonNull(cmd, "key") || hasNonNull(cmd, "name")))
            ) {
                return Outcome(false, "ambiguous_key_command")
            }
            rawPressKey = cmd.optString("key").ifEmpty { cmd.optString("character") }.ifEmpty { cmd.optString("name") }.trim()
            if (rawPressKey.isEmpty()) return Outcome(false, "invalid_key")
            val chord = SkydiveRtcClient.editorChord(rawPressKey, heldModifiers)
            if (chord != null) {
                if (expired) return Outcome(false, "modifier_hold_expired")
                resolvedHotkeyChord = chord
            } else if (heldModifiers.isNotEmpty()) {
                if (expired) return Outcome(false, "modifier_hold_expired")
                if (heldModifiers == listOf("shift") && rawPressKey.length == 1 && rawPressKey[0].isLetter()) {
                    rawPressKey = rawPressKey.uppercase()
                } else {
                    return Outcome(false, "unsupported_hotkey")
                }
            } else if (rawPressKey.contains('+')) {
                return Outcome(false, "unsupported_hotkey")
            } else if (rawPressKey.length != 1 && normalizeKey(rawPressKey) !in PHYSICAL_KEYS) {
                if (SkydiveRtcClient.normalizeModifier(rawPressKey) != null) {
                    return Outcome(true, detail = "modifier_noop")
                }
                return Outcome(false, "unsupported_key")
            }
        }
        if (type == "computer.gesture") {
            val name = cmd.optString("name").ifEmpty { cmd.optString("gesture") }.lowercase()
            if (name !in PHYSICAL_GESTURES) return Outcome(true, detail = "gesture_noop")
        }

        val geo = geometryProvider()
        if (!cursorInitialized || geo.rotation != lastRotation) {
            val rotated = cursorInitialized && geo.rotation != lastRotation
            cursorVx = geo.videoW / 2.0
            cursorVy = geo.videoH / 2.0
            cursorInitialized = true
            lastRotation = geo.rotation
            dragging = false
            dragPoints.clear()
            if (rotated) releaseAllModifiers()
        }
        if (type == "computer.move") {
            updateCursor(cmd, geo)
            if (dragging) {
                dragPoints.add(geo.toPhysicalX(cursorVx.toFloat()) to geo.toPhysicalY(cursorVy.toFloat()))
            }
            return Outcome(true, detail = "(${cursorVx.toInt()},${cursorVy.toInt()})")
        }
        if (type == "computer.release" && !dragging) {
            return Outcome(true, detail = "release_noop")
        }

        if (!canDispatchPhysical()) return Outcome(false, "accessibility_not_connected")
        val service = backendProvider() ?: return Outcome(false, "accessibility_not_connected")
        return when (type) {
            "computer.click" -> {
                updateCursorIfPresent(cmd, geo)
                val px = geo.toPhysicalX(cursorVx.toFloat())
                val py = geo.toPhysicalY(cursorVy.toFloat())
                if (isOnOverlay(px, py)) {
                    overlayClicksIgnored.incrementAndGet()
                    OverlayLog.w("Ignored model click on overlay ball at video(${cursorVx.toInt()},${cursorVy.toInt()})")
                    return Outcome(true, detail = "ignored_overlay")
                }
                val button = cmd.optString("button", "left").ifEmpty { "left" }
                when (button.lowercase()) {
                    "right" -> {
                        val ok = service.tap(px, py, 600L)
                        Outcome(ok, if (ok) null else "gesture_cancelled", "right_long_press phys(${px.toInt()},${py.toInt()}) 600ms", ok)
                    }
                    "middle" -> {
                        val ok = service.globalBack()
                        Outcome(ok, if (ok) null else "global_back_failed", "middle->BACK", ok)
                    }
                    else -> {
                        val ok = service.tap(px, py, 60L)
                        Outcome(ok, if (ok) null else "gesture_cancelled", "tap phys(${px.toInt()},${py.toInt()})", ok)
                    }
                }
            }

            "computer.hotkey" -> {
                val chord = resolvedHotkeyChord ?: return Outcome(false, "unsupported_hotkey")
                val via = service.performHotkey(chord)
                val ok = via != InputStatus.NO_INPUT_TARGET && via != InputStatus.UNHANDLED
                Outcome(ok, if (ok) null else via, "hotkey=$chord via=$via", ok)
            }

            "computer.drag", "computer.hold" -> {
                updateCursorIfPresent(cmd, geo)
                val px = geo.toPhysicalX(cursorVx.toFloat())
                val py = geo.toPhysicalY(cursorVy.toFloat())
                if (isOnOverlay(px, py)) {
                    overlayClicksIgnored.incrementAndGet()
                    return Outcome(true, detail = "ignored_overlay_drag_start")
                }
                dragging = true
                dragPoints.clear()
                dragPoints.add(px to py)
                Outcome(true, detail = "drag_start phys(${px.toInt()},${py.toInt()})")
            }

            "computer.release" -> {
                dragging = false
                dragPoints.add(geo.toPhysicalX(cursorVx.toFloat()) to geo.toPhysicalY(cursorVy.toFloat()))
                val duration = (dragPoints.size * 22L).coerceIn(180L, 650L)
                val ok = service.swipe(dragPoints.toList(), duration)
                val count = dragPoints.size
                dragPoints.clear()
                Outcome(ok, if (ok) null else "gesture_cancelled", "drag_end pts=$count ${duration}ms", ok)
            }

            "computer.scroll" -> {
                updateCursorIfPresent(cmd, geo)
                val sx = geo.toPhysicalX(cursorVx.toFloat())
                val sy = geo.toPhysicalY(cursorVy.toFloat())
                val rawDx = coordValue(cmd.opt("dx")) ?: 0.0
                val rawDy = coordValue(cmd.opt("dy")) ?: 0.0
                var dxPx = (rawDx * geo.physW / geo.videoW).toFloat()
                var dyPx = (rawDy * geo.physH / geo.videoH).toFloat()
                if (abs(dxPx) < 80f && abs(dyPx) < geo.physH * 0.12f) {
                    if (abs(dyPx) >= abs(dxPx) && dyPx != 0f) {
                        dyPx = if (dyPx > 0) geo.physH * 0.28f else -geo.physH * 0.28f
                    } else if (dxPx != 0f) {
                        dxPx = if (dxPx > 0) geo.physW * 0.28f else -geo.physW * 0.28f
                    } else {
                        dyPx = geo.physH * 0.28f
                    }
                }
                val pts = buildSwipePoints(sx, sy, sx - dxPx, sy - dyPx, geo, 11)
                val ok = if (service is LocalInput) service.wheel(sx, sy, dxPx, dyPx) else service.swipe(pts, 220L)
                Outcome(ok, if (ok) null else "gesture_cancelled", "scroll dx=${dxPx.toInt()} dy=${dyPx.toInt()}", ok)
            }

            "computer.fling" -> {
                updateCursorIfPresent(cmd, geo)
                val sx = geo.toPhysicalX(cursorVx.toFloat())
                val sy = geo.toPhysicalY(cursorVy.toFloat())
                val rawDx = coordValue(cmd.opt("dx")) ?: 0.0
                val rawDy = coordValue(cmd.opt("dy")) ?: -(geo.videoH * 0.35)
                val dxPx = (rawDx * geo.physW / geo.videoW).toFloat()
                val dyPx = (rawDy * geo.physH / geo.videoH).toFloat()
                val dur = cmd.optLong("duration_ms", 160L).coerceIn(80L, 500L)
                val pts = buildSwipePoints(sx, sy, sx - dxPx, sy - dyPx, geo, 9)
                val ok = if (service is LocalInput) service.wheel(sx, sy, dxPx, dyPx) else service.swipe(pts, dur)
                Outcome(ok, if (ok) null else "gesture_cancelled", "fling ${dur}ms", ok)
            }

            "computer.press", "computer.key" -> {
                resolvedHotkeyChord?.let { chord ->
                    val via = service.performHotkey(chord)
                    val ok = via != InputStatus.NO_INPUT_TARGET && via != InputStatus.UNHANDLED
                    return Outcome(ok, if (ok) null else via, "chord=$chord via=$via", ok)
                }
                val key = rawPressKey.lowercase()
                when (normalizeKey(key)) {
                    "esc", "escape", "back" -> {
                        val ok = service.globalBack()
                        Outcome(ok, if (ok) null else "global_back_failed", "key=BACK", ok)
                    }
                    "home" -> {
                        val ok = service.globalHome()
                        Outcome(ok, if (ok) null else "global_home_failed", "key=HOME", ok)
                    }
                    "recents", "overview", "appswitch" -> {
                        val ok = service.globalRecents()
                        Outcome(ok, if (ok) null else "global_recents_failed", "key=RECENTS", ok)
                    }
                    "notifications" -> {
                        val ok = service.globalNotifications()
                        Outcome(ok, if (ok) null else "global_notifications_failed", "key=NOTIFICATIONS", ok)
                    }
                    "enter", "return", "numpadenter", "kpenter" -> {
                        val via = service.pressEnter()
                        val ok = via != InputStatus.NO_INPUT_TARGET && via != InputStatus.UNHANDLED
                        val code = if (ok) null else if (via == InputStatus.NO_INPUT_TARGET) "no_input_target" else "enter_not_handled"
                        Outcome(ok, code, "key=ENTER via=$via", ok)
                    }
                    "backspace", "delete", "del" -> {
                        val via = service.backspace()
                        val ok = via != InputStatus.NO_INPUT_TARGET && via != InputStatus.UNHANDLED
                        val code = if (ok) null else if (via == InputStatus.NO_INPUT_TARGET) "no_input_target" else "backspace_not_handled"
                        Outcome(ok, code, "key=DEL via=$via", ok)
                    }
                    "space", "spacebar" -> {
                        val via = service.typeText(" ")
                        val ok = via != InputStatus.NO_INPUT_TARGET && via != InputStatus.EMPTY && via != InputStatus.UNHANDLED
                        Outcome(ok, if (ok) null else via, "key=SPACE via=$via", ok)
                    }
                    "tab" -> keyCodeOutcome(service.pressKeyCode(InputKey.TAB), "TAB")
                    "up", "arrowup" -> keyCodeOutcome(service.pressKeyCode(InputKey.DPAD_UP), "UP")
                    "down", "arrowdown" -> keyCodeOutcome(service.pressKeyCode(InputKey.DPAD_DOWN), "DOWN")
                    "left", "arrowleft" -> keyCodeOutcome(service.pressKeyCode(InputKey.DPAD_LEFT), "LEFT")
                    "right", "arrowright" -> keyCodeOutcome(service.pressKeyCode(InputKey.DPAD_RIGHT), "RIGHT")
                    else -> {
                        if (rawPressKey.length == 1) {
                            val mode = service.typeText(rawPressKey)
                            val ok = mode != InputStatus.NO_INPUT_TARGET && mode != InputStatus.EMPTY && mode != InputStatus.UNHANDLED
                            Outcome(ok, if (ok) null else mode, "char($mode)", ok)
                        } else {
                            Outcome(false, "unsupported_key")
                        }
                    }
                }
            }

            "computer.text", "computer.type" -> {
                val text = cmd.optString("text")
                if (text.isEmpty()) {
                    Outcome(true, detail = "text chars=0 empty_noop")
                } else {
                    val mode = service.typeText(text)
                    val ok = mode != InputStatus.NO_INPUT_TARGET && mode != InputStatus.EMPTY && mode != InputStatus.UNHANDLED
                    Outcome(ok, if (ok) null else mode, "text chars=${text.length} via=$mode", ok)
                }
            }

            "computer.long_press" -> {
                updateCursorIfPresent(cmd, geo)
                val px = geo.toPhysicalX(cursorVx.toFloat())
                val py = geo.toPhysicalY(cursorVy.toFloat())
                val dur = cmd.optLong("ms", 650L).coerceIn(100L, 10_000L)
                val ok = service.tap(px, py, dur)
                Outcome(ok, if (ok) null else "gesture_cancelled", "long_press ${dur}ms", ok)
            }

            "computer.pinch" -> {
                updateCursorIfPresent(cmd, geo)
                val cx = geo.toPhysicalX(cursorVx.toFloat())
                val cy = geo.toPhysicalY(cursorVy.toFloat())
                val baseSpan = cmd.optDouble("span", geo.videoW * 0.25).toFloat() * geo.physW / geo.videoW
                val factor = cmd.optDouble("scale", 1.6).coerceIn(0.2, 4.0).toFloat()
                val ok = service.pinch(cx, cy, baseSpan.coerceAtLeast(32f), baseSpan * factor)
                Outcome(ok, if (ok) null else "multi_stroke_failed", "pinch scale=$factor", ok)
            }

            "computer.gesture", "computer.back", "computer.home", "computer.recents", "computer.notifications" -> {
                val name = if (type == "computer.gesture") cmd.optString("name").ifEmpty { cmd.optString("gesture") }
                    else type.removePrefix("computer.")
                when (name.lowercase()) {
                    "back" -> {
                        val ok = service.globalBack()
                        Outcome(ok, if (ok) null else "global_back_failed", "gesture=BACK", ok)
                    }
                    "home" -> {
                        val ok = service.globalHome()
                        Outcome(ok, if (ok) null else "global_home_failed", "gesture=HOME", ok)
                    }
                    "recents" -> {
                        val ok = service.globalRecents()
                        Outcome(ok, if (ok) null else "global_recents_failed", "gesture=RECENTS", ok)
                    }
                    "notifications" -> {
                        val ok = service.globalNotifications()
                        Outcome(ok, if (ok) null else "global_notifications_failed", "gesture=NOTIFICATIONS", ok)
                    }
                    else -> Outcome(true, detail = "gesture_noop")
                }
            }

            else -> Outcome(true, detail = "unsupported_noop")
        }
    }

    private fun keyCodeOutcome(ok: Boolean, label: String): Outcome =
        Outcome(ok, if (ok) null else "key_not_handled", "key=$label handled=$ok", ok)

    private fun coordValue(v: Any?): Double? {
        return when (v) {
            is Number -> v.toDouble()
            is JSONObject -> {
                if (v.has("absolute")) v.optDouble("absolute")
                else if (v.has("relative")) v.optDouble("relative")
                else null
            }
            else -> null
        }
    }

    private fun updateCursor(cmd: JSONObject, geo: ScreenGeometry) {
        applyCoord(cmd.opt("x"), coordValue(cmd.opt("x")) ?: 0.0, true, geo)
        applyCoord(cmd.opt("y"), coordValue(cmd.opt("y")) ?: 0.0, false, geo)
    }

    private fun updateCursorIfPresent(cmd: JSONObject, geo: ScreenGeometry) {
        if (cmd.has("x") && !cmd.isNull("x")) {
            coordValue(cmd.opt("x"))?.let { applyCoord(cmd.opt("x"), it, true, geo) }
        }
        if (cmd.has("y") && !cmd.isNull("y")) {
            coordValue(cmd.opt("y"))?.let { applyCoord(cmd.opt("y"), it, false, geo) }
        }
    }

    private fun applyCoord(raw: Any?, value: Double, isX: Boolean, geo: ScreenGeometry) {
        val isRelative = raw is JSONObject && raw.has("relative")
        val maxVal = (if (isX) geo.videoW else geo.videoH) - 1.0
        val cur = if (isX) cursorVx else cursorVy
        val next = if (isRelative) cur + value else value
        val clamped = if (next.isFinite()) next.coerceIn(0.0, maxVal) else 0.0
        if (isX) cursorVx = clamped else cursorVy = clamped
    }

    private fun isOnOverlay(px: Float, py: Float): Boolean =
        overlayBoundsProvider()?.contains(px, py) == true

    private fun buildSwipePoints(
        x0: Float,
        y0: Float,
        x1: Float,
        y1: Float,
        geo: ScreenGeometry,
        steps: Int,
    ): List<Pair<Float, Float>> {
        val out = ArrayList<Pair<Float, Float>>(steps)
        for (i in 0 until steps) {
            val t = i.toFloat() / (steps - 1)
            val x = (x0 + (x1 - x0) * t).coerceIn(2f, geo.physW - 3f)
            val y = (y0 + (y1 - y0) * t).coerceIn(2f, geo.physH - 3f)
            out.add(x to y)
        }
        return out
    }

    companion object {
        const val NTP_UNIX_EPOCH_OFFSET_MS = 2_208_988_800_000L
        const val MODIFIER_HOLD_TIMEOUT_MS = 10_000L
        private val CMD_TYPE_REGEX = Regex("computer[.][a-z_]{1,32}")

        private fun hasNonNull(cmd: JSONObject, key: String): Boolean =
            cmd.has(key) && !cmd.isNull(key)

        private val ACCESSIBILITY_COMMANDS = setOf(
            "computer.move",
            "computer.click",
            "computer.drag",
            "computer.hold",
            "computer.release",
            "computer.hotkey",
            "computer.scroll",
            "computer.fling",
            "computer.press",
            "computer.key",
            "computer.text",
            "computer.type",
            "computer.long_press",
            "computer.pinch",
            "computer.gesture",
            "computer.back",
            "computer.home",
            "computer.recents",
            "computer.notifications",
        )

        fun frameAgeMs(ntpMs: Long?, nowWallMs: Long): Long? =
            ntpMs?.takeIf { it > NTP_UNIX_EPOCH_OFFSET_MS }?.let { nowWallMs - (it - NTP_UNIX_EPOCH_OFFSET_MS) }

        fun normalizeKey(raw: String): String =
            raw.trim().lowercase().replace("_", "").replace("-", "")

        fun isPhysicalCommand(cmd: JSONObject): Boolean = when (val type = cmd.optString("type")) {
            "computer.click", "computer.drag",
            "computer.scroll", "computer.fling", "computer.long_press", "computer.pinch",
            "computer.launch_app", "computer.open_app",
            "computer.back", "computer.home", "computer.recents", "computer.notifications" -> true
            "computer.hold" -> {
                val raw = cmd.optString("key").ifEmpty { cmd.optString("button") }
                raw.trim().equals("left", ignoreCase = true)
            }
            "computer.release" -> {
                val raw = cmd.optString("key")
                raw.isEmpty() || raw.trim().equals("left", ignoreCase = true)
            }
            "computer.hotkey" -> {
                val keys = cmd.optJSONArray("keys")
                val name = cmd.optString("name").ifEmpty {
                    if (keys != null && keys.length() == 1) keys.optString(0) else ""
                }
                SkydiveRtcClient.symbolicHotkeyChord(name) != null
            }
            "computer.text", "computer.type" -> cmd.optString("text").isNotEmpty()
            "computer.press", "computer.key" -> {
                val key = cmd.optString("key").ifEmpty { cmd.optString("character") }.ifEmpty { cmd.optString("name") }.trim()
                key.contains('+') || key.length == 1 || normalizeKey(key) in PHYSICAL_KEYS
            }
            "computer.gesture" -> {
                val name = cmd.optString("name").ifEmpty { cmd.optString("gesture") }.lowercase()
                name in PHYSICAL_GESTURES
            }
            else -> false
        }

        private val PHYSICAL_GESTURES = setOf("back", "home", "recents", "notifications")
        private val PHYSICAL_KEYS = setOf(
            "esc", "escape", "back", "home", "recents", "overview", "appswitch", "notifications",
            "enter", "return", "numpadenter", "kpenter", "backspace", "delete", "del",
            "space", "spacebar", "tab", "up", "arrowup", "down", "arrowdown",
            "left", "arrowleft", "right", "arrowright",
        )
    }
}
