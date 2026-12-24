package com.skyphone.overlay.input

data class ScreenBounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    fun contains(x: Float, y: Float): Boolean =
        x.toInt() in left until right && y.toInt() in top until bottom
}

object InputKey {
    const val TAB = 61
    const val DPAD_UP = 19
    const val DPAD_DOWN = 20
    const val DPAD_LEFT = 21
    const val DPAD_RIGHT = 22
    const val IME_ACTION_UNSPECIFIED = 0
    const val IME_ACTION_NONE = 1
}

object InputStatus {
    const val IME_COMMIT_TEXT = "ime_commitText"
    const val ACTION_SET_TEXT = "action_set_text"
    const val CLIPBOARD_PASTE = "clipboard_paste"
    const val IME_ACTION = "ime_action"
    const val IME_KEYEVENT = "ime_keyevent"
    const val IME_DELETE = "ime_delete"
    const val NODE_IME_ENTER = "node_ime_enter"
    const val NODE_NEWLINE = "node_newline"
    const val NODE_SET_TEXT = "node_set_text"
    const val NODE_EMPTY = "node_empty"
    const val IME_CONTEXT_MENU = "ime_context_menu"
    const val NODE_CONTEXT_MENU = "node_context_menu"
    const val NO_INPUT_TARGET = "no_input_target"
    const val UNHANDLED = "unhandled"
    const val EMPTY = "empty"
}

interface InputBackend {
    suspend fun tap(x: Float, y: Float, durationMs: Long = 60L): Boolean
    suspend fun swipe(points: List<Pair<Float, Float>>, durationMs: Long): Boolean
    suspend fun pinch(cx: Float, cy: Float, startHalfSpan: Float, endHalfSpan: Float, durationMs: Long = 260L): Boolean
    fun globalBack(): Boolean
    fun globalHome(): Boolean
    fun globalRecents(): Boolean
    fun globalNotifications(): Boolean
    fun typeText(text: String): String
    fun pressEnter(): String
    fun backspace(): String
    fun pressKeyCode(keyCode: Int): Boolean
    fun performHotkey(chord: String): String = InputStatus.UNHANDLED
}

internal class NodeEnterTarget(
    val supportsImeEnter: Boolean,
    val isMultiLine: Boolean,
    val isPassword: Boolean,
    val performImeEnter: () -> Boolean,
    val insertNewline: () -> Boolean,
)

internal fun dispatchEnter(
    hasImeConnection: Boolean,
    imeAction: Int,
    imeNoEnterAction: Boolean,
    performImeAction: (Int) -> Boolean,
    sendImeEnter: () -> Boolean,
    findNodeTarget: () -> NodeEnterTarget?,
): String {
    if (hasImeConnection) {
        val explicitAction = imeAction != InputKey.IME_ACTION_NONE && imeAction != InputKey.IME_ACTION_UNSPECIFIED
        if (!imeNoEnterAction && explicitAction && performImeAction(imeAction)) {
            return InputStatus.IME_ACTION
        }
        if (sendImeEnter()) return InputStatus.IME_KEYEVENT
    }
    val node = findNodeTarget()
        ?: return if (hasImeConnection) InputStatus.UNHANDLED else InputStatus.NO_INPUT_TARGET
    if (node.supportsImeEnter && node.performImeEnter()) return InputStatus.NODE_IME_ENTER
    if (node.isMultiLine && !node.isPassword && node.insertNewline()) return InputStatus.NODE_NEWLINE
    return InputStatus.UNHANDLED
}

internal fun dropLastCodePoint(text: String): String =
    if (text.length >= 2 &&
        Character.isLowSurrogate(text[text.length - 1]) &&
        Character.isHighSurrogate(text[text.length - 2])
    ) {
        text.dropLast(2)
    } else {
        text.dropLast(1)
    }
