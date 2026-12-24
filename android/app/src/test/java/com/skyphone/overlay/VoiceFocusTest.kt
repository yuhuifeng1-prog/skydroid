package com.skyphone.overlay

import android.media.AudioManager
import com.skyphone.overlay.service.VoiceFocus
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceFocusTest {
    private val focus = VoiceFocus()

    @Test fun briefPlayerInterruptionResumesWithoutOverridingUserMute() {
        assertTrue(focus.accept(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT))
        assertTrue(focus.microphoneMuted(false))
        assertTrue(focus.suppressOutput)
        assertTrue(focus.accept(AudioManager.AUDIOFOCUS_GAIN))
        assertFalse(focus.paused)
        assertFalse(focus.suppressOutput)
        assertFalse(focus.microphoneMuted(false))
        assertTrue(focus.microphoneMuted(true))
    }

    @Test fun duckOnlySuppressesOutput() {
        assertTrue(focus.accept(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK))
        assertTrue(focus.suppressOutput)
        assertFalse(focus.microphoneMuted(false))
        assertTrue(focus.accept(AudioManager.AUDIOFOCUS_GAIN))
        assertFalse(focus.suppressOutput)
    }

    @Test fun videoOrLivestreamPermanentFocusLossPausesMicInsteadOfStoppingSession() {
        assertTrue(focus.accept(AudioManager.AUDIOFOCUS_LOSS))
        assertTrue(focus.paused)
        assertTrue(focus.microphoneMuted(false))
        // Waking via wake-word or double-tap clears focus pause immediately.
        focus.resumeManually()
        assertFalse(focus.paused)
        assertFalse(focus.microphoneMuted(false))
    }
}
