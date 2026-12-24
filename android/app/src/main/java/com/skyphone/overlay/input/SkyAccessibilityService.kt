package com.skyphone.overlay.input

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.text.InputType
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.inputmethod.EditorInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/** Android 13+ gesture and focused-editor input. No window tree or clipboard access. */
class SkyAccessibilityService : AccessibilityService(), InputBackend {
    override fun onServiceConnected() {
        super.onServiceConnected()
        ControlInput.connected(this)
    }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit
    override fun onUnbind(intent: Intent?): Boolean {
        ControlInput.detached(this)
        return super.onUnbind(intent)
    }
    override fun onDestroy() {
        ControlInput.detached(this)
        super.onDestroy()
    }

    private val selected get() = ControlInput.instance === this

    override suspend fun tap(x: Float, y: Float, durationMs: Long) =
        gesture(durationMs, listOf(x to y))

    override suspend fun swipe(points: List<Pair<Float, Float>>, durationMs: Long) =
        points.size >= 2 && gesture(durationMs, points)

    override suspend fun pinch(cx: Float, cy: Float, startHalfSpan: Float, endHalfSpan: Float, durationMs: Long): Boolean {
        val limit = minOf(cx, resources.displayMetrics.widthPixels - 1f - cx)
        if (limit < 2f || startHalfSpan <= 0f || endHalfSpan <= 0f) return false
        val scale = minOf(1f, limit / maxOf(startHalfSpan, endHalfSpan))
        fun finger(sign: Int) = listOf(cx + sign * startHalfSpan * scale to cy, cx + sign * endHalfSpan * scale to cy)
        return gesture(durationMs, finger(-1), finger(1))
    }

    private suspend fun gesture(ms: Long, vararg strokes: List<Pair<Float, Float>>): Boolean =
        withContext(Dispatchers.Main.immediate) {
            if (!selected || ms !in 1L..10_000L) return@withContext false
            val builder = GestureDescription.Builder()
            for (points in strokes) {
                if (points.isEmpty()) return@withContext false
                val path = Path()
                for ((index, point) in points.withIndex()) {
                    val (x, y) = point
                    if (!x.isFinite() || !y.isFinite() || x < 0 || y < 0) return@withContext false
                    if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                builder.addStroke(GestureDescription.StrokeDescription(path, 0L, ms))
            }
            withTimeoutOrNull(ms + 1500) {
                suspendCancellableCoroutine<Boolean> { result ->
                    val callback = object : GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            if (result.isActive) result.resume(selected)
                        }
                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            if (result.isActive) result.resume(false)
                        }
                    }
                    val sent = runCatching { dispatchGesture(builder.build(), callback, null) }.getOrDefault(false)
                    if (!sent && result.isActive) result.resume(false)
                }
            } ?: false
        }

    private fun global(action: Int) = selected && runCatching { performGlobalAction(action) }.getOrDefault(false)
    override fun globalBack() = global(GLOBAL_ACTION_BACK)
    override fun globalHome() = global(GLOBAL_ACTION_HOME)
    override fun globalRecents() = global(GLOBAL_ACTION_RECENTS)
    override fun globalNotifications() = global(GLOBAL_ACTION_NOTIFICATIONS)

    private fun editor() = inputMethod?.takeIf { method ->
        val type = method.currentInputEditorInfo?.inputType ?: return@takeIf false
        selected && acceptsInput(type)
    }

    override fun typeText(text: String): String {
        if (text.isEmpty()) return InputStatus.EMPTY
        val connection = editor()?.currentInputConnection ?: return InputStatus.NO_INPUT_TARGET
        return runCatching {
            connection.commitText(text, 1, null)
            InputStatus.IME_COMMIT_TEXT
        }.getOrDefault(InputStatus.UNHANDLED)
    }

    override fun pressKeyCode(keyCode: Int): Boolean {
        val connection = editor()?.currentInputConnection ?: return false
        return runCatching {
            connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
            connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
            true
        }.getOrDefault(false)
    }

    override fun pressEnter(): String {
        val method = editor() ?: return InputStatus.NO_INPUT_TARGET
        val options = method.currentInputEditorInfo?.imeOptions ?: 0
        val connection = method.currentInputConnection ?: return InputStatus.NO_INPUT_TARGET
        return dispatchEnter(true, options and EditorInfo.IME_MASK_ACTION,
            options and EditorInfo.IME_FLAG_NO_ENTER_ACTION != 0,
            { action -> runCatching { connection.performEditorAction(action); true }.getOrDefault(false) },
            { pressKeyCode(KeyEvent.KEYCODE_ENTER) }, { null })
    }

    override fun backspace() = if (pressKeyCode(KeyEvent.KEYCODE_DEL)) InputStatus.IME_KEYEVENT else InputStatus.UNHANDLED
}

internal fun acceptsInput(type: Int): Boolean {
    val variation = type and InputType.TYPE_MASK_VARIATION
    return when (type and InputType.TYPE_MASK_CLASS) {
        InputType.TYPE_CLASS_TEXT -> variation != InputType.TYPE_TEXT_VARIATION_PASSWORD &&
            variation != InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD && variation != InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
        InputType.TYPE_CLASS_NUMBER -> variation != InputType.TYPE_NUMBER_VARIATION_PASSWORD
        InputType.TYPE_CLASS_PHONE, InputType.TYPE_CLASS_DATETIME -> true
        else -> false
    }
}
