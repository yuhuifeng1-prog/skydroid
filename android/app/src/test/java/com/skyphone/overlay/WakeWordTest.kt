package com.skyphone.overlay

import com.skyphone.overlay.caption.CaptionAudio
import com.skyphone.overlay.caption.WakeWord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sin

class WakeWordTest {
    @Test fun matchesUserConfiguredPhrasesWithoutHardcodedLockIn() {
        val custom = WakeWord.parsePhraseList("芝麻开门， 知麻开门 ")
        assertEquals(listOf("芝麻开门", "知麻开门"), custom)
        assertEquals("芝麻开门", WakeWord.matchPhrase("主播正在说话芝麻开门帮我点赞", custom))
        assertEquals("知麻开门", WakeWord.matchPhrase("知麻开门！", custom))
        // Once user changes the wake word, the old default no longer matches!
        assertNull(WakeWord.matchPhrase("你好小天", custom))
    }

    @Test fun ignoresOrdinaryVideoChatterWithoutConfiguredPhrase() {
        val custom = listOf("呼叫管家")
        assertFalse(WakeWord.matches("今天天气真不错", custom))
        assertFalse(WakeWord.matches("大家晚上好欢迎来到直播间", custom))
        assertFalse(WakeWord.matches("", custom))
    }

    @Test fun sanitizesShortOrEmptyInputSafely() {
        assertEquals("召唤助手", WakeWord.sanitizeConfigured(" 召唤助手！ "))
        assertEquals(WakeWord.DEFAULT_PHRASE, WakeWord.sanitizeConfigured("a"))
        assertEquals(listOf("召唤助手", "小助"), WakeWord.parsePhraseList("召唤助手, a, 小助"))
    }

    @Test fun wakeListeningFlushesPromptlyEvenOverContinuousLivestreamBackground() {
        val rate = 16000
        val audio = CaptionAudio(rate).apply {
            mediaPlaying = true
            wakeListening = true
        }
        fun tone(amp: Float, samples: Int) = FloatArray(samples) { i ->
            (amp * sin(i * 0.2)).toFloat()
        }
        // 1. Background livestream hum (~180 PCM16 units) adapts floor without blocking normal speech.
        repeat(10) {
            assertFalse(audio.accept(tone(180f / 32768f, 320)) {})
        }
        // 2. User speaks wake word (~900 PCM16 units) for ~600 ms -> enters recognizer.
        var fed = 0
        repeat(30) {
            audio.accept(tone(900f / 32768f, 320)) { fed += it.size }
        }
        assertTrue("Wake speech must pass onset gate during media playback", fed > 0)
        // 3. User stops speaking while livestream continues at ~240 PCM16 units -> flushes within 300ms!
        var finalized = false
        repeat(15) {
            if (audio.accept(tone(240f / 32768f, 320)) {}) finalized = true
        }
        assertTrue("Wake utterance must finalize promptly without waiting 22s for livestream silence", finalized)
    }
}
