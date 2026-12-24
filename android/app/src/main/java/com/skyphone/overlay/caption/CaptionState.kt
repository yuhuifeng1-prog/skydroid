package com.skyphone.overlay.caption

private val breaks = Regex("[\\r\\n\\t\\u0085\\u2028\\u2029]+")

internal data class RingState(
    val voice: String = "",
    val speaking: Boolean = false,
    val muted: Boolean = false,
    val working: Boolean = false,
)

/** The only text the ring can show is speech. Commands only supply an activity signal. */
internal class CaptionState(private val clock: () -> Long) {
    var onTextChanged: (() -> Unit)? = null
    private var speech = ""
    private var speechUntil = 0L
    private var notice = ""
    private var noticeUntil = 0L
    private var speaking = false
    private var muted = false
    private var lastFinal = false
    private var failed = false
    private var executing = false
    private var holdUntil = 0L

    fun speaking(value: Boolean) {
        if (muted || value == speaking) return
        speaking = value
        if (value) {
            if (lastFinal || clock() >= speechUntil) speech = ""
            holdUntil = 0
        } else if (executing) {
            speech = ""
        } else speechUntil = clock() + 2900
    }

    fun caption(text: String, final: Boolean) {
        if (muted || (!speaking && (executing || clock() < holdUntil))) return
        if (text.isBlank() && !final) return
        notice = ""
        noticeUntil = 0
        speech = text.takeLast(160).replace(breaks, " ").trim()
        speechUntil = clock() + 3500
        lastFinal = final
        onTextChanged?.invoke()
    }

    fun announce(message: String, durationMs: Long = 2200L) {
        val cleaned = message.replace(breaks, " ").trim()
        if (cleaned.isEmpty() || durationMs <= 0L) {
            notice = ""
            noticeUntil = 0
        } else {
            notice = cleaned
            noticeUntil = clock() + durationMs
        }
        onTextChanged?.invoke()
    }

    fun unavailable() { failed = true }

    fun working(active: Boolean) {
        if (active == executing) return
        executing = active
        if (active) {
            if (!speaking) speech = ""
        } else {
            // Even a single short tap should be visible. Bridge gaps between adjacent actions.
            holdUntil = clock() + 700
        }
    }

    fun clear(silent: Boolean) {
        muted = silent
        speaking = false
        speech = ""
        speechUntil = 0
        notice = ""
        noticeUntil = 0
        lastFinal = false
        executing = false
        holdUntil = 0
    }

    fun snapshot(): RingState {
        val now = clock()
        val voice = when {
            notice.isNotEmpty() && now < noticeUntil -> notice
            muted -> ""
            speech.isNotEmpty() && (speaking || now < speechUntil) -> speech
            speaking && failed -> "本机字幕暂不可用"
            speaking -> "正在听…"
            else -> ""
        }
        return RingState(voice, speaking, muted, executing || now < holdUntil)
    }
}
