package com.skyphone.overlay

import com.skyphone.overlay.webrtc.TurnMeter
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test

class TurnMeterTest {
    @Test fun arrivalAndDispatchDelayAreMeasuredSeparately() {
        val events = mutableListOf<String>()
        val meter = TurnMeter { events.add(it) }
        meter.input(10, true)
        meter.input(40, true)
        meter.input(200, false)
        meter.response(590, false, 570)
        meter.response(620, false, 600)
        assertEquals(listOf("voice turn=1 warm=false actionMs=550 commandArrivalMs=530 dispatchWaitMs=20"), events)
    }
    @Test fun pcm16EnergyDoesNotConsumeBuffer() {
        val pcm = ByteBuffer.allocateDirect(960).order(ByteOrder.LITTLE_ENDIAN)
        assertFalse(TurnMeter.audible(pcm, 160))
        repeat(480) { pcm.putShort((3000 * sin(it * Math.PI / 60)).toInt().toShort()) }
        pcm.flip()
        assertTrue(TurnMeter.audible(pcm, 700))
        assertEquals(0, pcm.position())
    }

    @Test fun rejectsClickAndCountsOnlyFirstResponsePerTurn() {
        val events = mutableListOf<String>()
        val meter = TurnMeter { events.add(it) }
        assertNull(meter.input(0, true))
        assertNull(meter.input(10, false))
        meter.response(100, true)
        assertTrue(events.isEmpty())
        for (offset in listOf(1000L, 2000L)) {
            assertNull(meter.input(offset, true))
            assertEquals(true, meter.input(offset + 30, true))
            meter.response(offset + 40, true)
            assertNull(meter.input(offset + 180, false))
            assertEquals(false, meter.input(offset + 190, false))
            meter.response(offset + 200, false)
            meter.response(offset + 210, false)
            meter.response(offset + 300, true)
        }
        assertEquals(listOf("voice turn=1 warm=false actionMs=170", "voice turn=1 warm=false decodedMs=270",
            "voice turn=2 warm=true actionMs=170", "voice turn=2 warm=true decodedMs=270"), events)
    }

    @Test fun muteWithoutMoreCallbacksDiscardsOldTurnAndRestartsDucking() {
        val events = mutableListOf<String>()
        val meter = TurnMeter { events.add(it) }
        meter.input(0, true)
        assertEquals(true, meter.input(30, true))
        meter.setMuted(true)
        assertNull(meter.input(200, true))
        assertNull(meter.input(240, true))
        meter.setMuted(false)
        meter.input(26000, false)
        meter.response(26100, true)
        meter.response(26200, false)
        meter.input(26300, true)
        meter.input(26310, false)
        meter.response(26320, true)
        assertTrue(events.isEmpty())
        meter.input(26400, true)
        assertEquals(true, meter.input(26430, true))
        assertEquals(false, meter.input(26600, false))
        meter.response(26630, true)
        assertEquals(listOf("voice turn=2 warm=true decodedMs=200"), events)
    }

    @Test fun aClickAfterSpeechCannotMoveTheEndOfTheTurn() {
        val events = mutableListOf<String>()
        val meter = TurnMeter { events.add(it) }
        meter.input(0, true)
        meter.input(30, true)
        meter.input(190, false)
        meter.input(260, true)
        meter.input(270, false)
        meter.response(300, false)
        assertEquals(listOf("voice turn=1 warm=false actionMs=270"), events)
    }
}
