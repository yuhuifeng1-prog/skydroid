package com.skyphone.overlay

import com.skyphone.overlay.caption.*
import org.junit.Assert.*
import org.junit.Test

class FirstCaptionTest {
    @Test fun privatePrefixPreservesConsonantsAndLeavesPcmUntouched() {
        for (rate in listOf(16000, 44100, 48000)) {
            val preview = FirstCaption(rate)
            val quiet = FloatArray(rate / 100) { .001f }
            val voice = FloatArray(rate / 100) { .12f }
            repeat(60) { assertNull(preview.push(quiet, false)) }
            repeat(28) { assertNull(preview.push(voice, false)) }
            val copy = checkNotNull(preview.push(voice, false))
            assertEquals(rate * 7 / 10, copy.size)
            assertEquals(.001f, copy[rate / 20 - 1], 0f)
            assertEquals(.12f, copy[rate / 20], 0f)
            assertEquals(0f, copy[rate * 34 / 100], 0f)
            assertTrue(voice.all { it == .12f })
            repeat(100) { assertNull(preview.push(voice, false)) }
        }
    }

    @Test fun quietPlaybackAndClickDontTriggerPreview() {
        val preview = FirstCaption(16000)
        repeat(100) { assertNull(preview.push(FloatArray(160) { .02f }, true)) }
        assertNull(preview.push(FloatArray(160) { .5f }, true))
        repeat(40) { assertNull(preview.push(FloatArray(160), true)) }
        repeat(28) { assertNull(preview.push(FloatArray(160) { .2f }, true)) }
        assertNotNull(preview.push(FloatArray(160) { .2f }, true))
    }

    @Test fun onlyOneIdeographCanBeProvisional() {
        assertEquals("打", firstHan("  打开"))
        assertEquals("", firstHan("hello"))
        assertEquals("", firstHan(""))
    }

    @Test fun normalResultsCorrectOrWithdrawAPreview() {
        val state = CaptionState { 1L }
        val events = mutableListOf<String>()
        state.onTextChanged = { events.add(state.snapshot().voice) }
        state.caption("大", false)
        state.caption("打开", false)
        state.caption("打开微信", true)
        state.caption("昨", false)
        state.caption("", true)
        assertEquals(listOf("大", "打开", "打开微信", "昨", ""), events)
    }
}
