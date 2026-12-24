package com.skyphone.overlay

import com.skyphone.overlay.caption.*
import org.junit.Assert.*
import org.junit.Test

class CaptionAudioTest {
    @Test fun signedPcmAndStereoDoNotMutateWebRtcAudio() {
        val pcm = byteArrayOf(0, -128, -1, 127)
        val before = pcm.copyOf()
        assertArrayEquals(floatArrayOf(-1f, 32767 / 32768f), samples(pcm, 1), 0.00001f)
        assertEquals(-1 / 65536f, samples(pcm, 2).single(), 0.00001f)
        assertArrayEquals(before, pcm)
    }

    @Test fun quietAndSingleSpikesDoNotInvokeInference() {
        val gate = CaptionAudio(16000)
        repeat(180) { frame ->
            assertFalse(gate.accept(FloatArray(160) { if (frame == 30) .25f else .001f }) { fail() })
        }
    }

    @Test fun weakPlaybackDoesNotOpenStreamButSustainedSpeechDoes() {
        val gate = CaptionAudio(16000).apply { mediaPlaying = true }
        var fed = 0
        repeat(120) { gate.accept(FloatArray(160) { .009f }) { fed++ } }
        assertEquals(0, fed)
        repeat(4) { gate.accept(FloatArray(160) { .15f }) { fed++ } }
        assertEquals(18, fed)
    }

    @Test fun includesLeadAndFlushesOneTimeAfterPause() {
        for (rate in listOf(16000, 44100, 48000)) {
            val gate = CaptionAudio(rate)
            var count = 0
            fun send(v: Float) = gate.accept(FloatArray(rate / 100) { v }) { count += it.size }
            repeat(100) { send(0f) }
            send(.2f)
            send(.1f)
            assertEquals(rate * 18 / 100, count)
            repeat(44) { assertFalse(send(0f)) }
            assertTrue(send(0f))
            assertFalse(send(0f))
        }
    }

    @Test fun briefPauseDoesNotCutTheCommand() {
        val gate = CaptionAudio(48000)
        repeat(90) { frame ->
            assertFalse(gate.accept(FloatArray(480) { if (frame in 21..55) 0f else .1f }) {})
        }
        var received = false
        gate.accept(FloatArray(480)) { received = true }
        assertTrue(received)
    }

    @Test fun appAliasesRequireContext() {
        assertEquals("打开哔哩哔哩", cleanTranscript("打 开 B 站"))
        assertEquals("进入哔哩哔哩直播", cleanTranscript("进入 bili bili 直播"))
        assertEquals("用微信发消息", cleanTranscript("用威信发消息"))
        assertEquals("切换到抖音", cleanTranscript("切换到抖因"))
        assertEquals("打开支付宝", cleanTranscript("打开支富宝"))
        assertEquals("提高威信", cleanTranscript("提高威信"))
        assertEquals("打开威信县地图", cleanTranscript("打开威信县地图"))
        assertEquals("hello world", cleanTranscript("hello world"))
    }
}
