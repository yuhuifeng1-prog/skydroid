package com.skyphone.overlay.webrtc

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Energy gate only for local ducking and estimates. Never gate or buffer RTP. */
class TurnMeter(private val report: (String) -> Unit) {
    private var start = -1L
    private var last = -1L
    private var speaking = false
    private var muted = false
    private var turn = 0
    private var action = false
    private var sound = false

    /** Disabling the WebRTC track can stop callbacks entirely, so silence cannot close this turn. */
    @Synchronized
    fun setMuted(value: Boolean) {
        muted = value
        if (value) {
            start = -1
            last = -1
            speaking = false
        }
    }

    @Synchronized
    fun input(now: Long, loud: Boolean): Boolean? {
        if (muted) return null
        if (loud) {
            if (start < 0) start = now
            if (speaking) {
                last = now
            } else if (now - start >= 30) {
                last = now
                speaking = true
                turn++
                action = false
                sound = false
                return true
            }
        } else {
            start = -1
            if (speaking && now - last >= 160) {
                speaking = false
                return false
            }
        }
        return null
    }

    @Synchronized
    fun response(now: Long, audio: Boolean, receivedAtMs: Long? = null) {
        if (last < 0 || speaking || now < last || (if (audio) sound else action)) return
        if (audio) sound = true else action = true
        val timing = if (!audio && receivedAtMs != null && receivedAtMs in last..now)
            " commandArrivalMs=${receivedAtMs - last} dispatchWaitMs=${now - receivedAtMs}" else ""
        report("voice turn=$turn warm=${turn > 1} ${if (audio) "decoded" else "action"}Ms=${now - last}$timing")
    }

    companion object {
        fun audible(pcm: ByteBuffer, threshold: Int): Boolean {
            val samples = pcm.duplicate().order(ByteOrder.LITTLE_ENDIAN)
            val n = samples.remaining() / 2
            var energy = 0L
            repeat(n) {
                val value = samples.short.toInt()
                energy += value * value
            }
            return energy > threshold.toLong() * threshold * n
        }
    }
}
