package com.skyphone.overlay.service

import android.media.AudioManager

/**
 * Tracks external media focus changes without terminating the voice session.
 * Video and livestream apps take AUDIOFOCUS_LOSS / LOSS_TRANSIENT; instead of
 * closing SkyDroid, cloud mic capture pauses and waits for wake-word or double-tap.
 */
internal class VoiceFocus {
    @Volatile var pausedByFocus = false
        private set
    var duck = false
        private set

    val paused: Boolean get() = pausedByFocus
    val suppressOutput: Boolean get() = pausedByFocus || duck
    fun microphoneMuted(userMuted: Boolean): Boolean = userMuted || pausedByFocus

    fun resumeManually() {
        pausedByFocus = false
        duck = false
    }

    fun accept(change: Int): Boolean {
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                pausedByFocus = true
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                duck = true
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                pausedByFocus = false
                duck = false
            }
        }
        return true
    }
}
