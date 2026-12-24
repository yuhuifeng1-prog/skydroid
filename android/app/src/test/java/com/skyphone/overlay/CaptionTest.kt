package com.skyphone.overlay

import com.skyphone.overlay.caption.*
import org.junit.Assert.*
import org.junit.Test

class CaptionTest {
    private var now = 100L
    private val panel = CaptionState { now }

    @Test fun dragClampsToInsetsAndKeepsAReachableHandle() {
        val area = RingArea(10, 50, 610, 1350)
        assertEquals(RingPosition(10, 1350), area.clamp(-80, 1600))
        assertEquals(RingPosition(610, 50), area.clamp(720, 0))
        assertEquals(RingPosition(110, 270), area.clamp(110, 270))
    }

    @Test fun ringFollowsRelativePositionAcrossRotation() {
        val portrait = RingArea(0, 40, 600, 1240)
        val landscape = RingArea(50, 0, 1250, 600)
        val pos = RingPosition(450, 300)
        val rotated = landscape.restore(portrait.fractionX(pos), portrait.fractionY(pos))
        assertEquals(RingPosition(950, 130), rotated)
        assertEquals(pos, portrait.restore(landscape.fractionX(rotated), landscape.fractionY(rotated)))
    }

    @Test fun textExtendsTowardTheLargerFreeArea() {
        val area = RingArea(50, 0, 650, 600)
        val left = RingPosition(100, 400)
        val right = RingPosition(600, 400)
        assertFalse(area.extendLeft(left))
        assertTrue(area.extendLeft(right))
        assertEquals(550, area.textRoom(left))
        assertEquals(550, area.textRoom(right))
    }

    @Test fun partialSpeechReplacesRatherThanRepeatsAndFoldsOnSilence() {
        panel.speaking(true)
        assertTrue(panel.snapshot().speaking)
        panel.caption("打开", false)
        panel.caption(cleanTranscript(" 打 开 地图 "), true)
        assertEquals("打开地图", panel.snapshot().voice)
        panel.speaking(false)
        now += 3100
        assertEquals(RingState(), panel.snapshot())
    }

    @Test fun clearDoesNotShowLateSpeechOrStaleActivity() {
        panel.working(true)
        panel.clear(true)
        panel.speaking(true)
        panel.caption("迟到", false)
        assertEquals(RingState(muted = true), panel.snapshot())
    }

    @Test fun shortTapsRemainVisibleWithoutText() {
        panel.working(true)
        panel.working(false)
        now += 500
        assertEquals(RingState(working = true), panel.snapshot())
        now += 250
        assertEquals(RingState(), panel.snapshot())
    }

    @Test fun consecutiveActionsKeepTheOrbitRunning() {
        repeat(4) {
            panel.working(true)
            now += 2000
            assertTrue(panel.snapshot().working)
            panel.working(false)
            now += 450
            assertTrue(panel.snapshot().working)
        }
        now += 300
        assertFalse(panel.snapshot().working)
    }

    @Test fun speakingDuringAnActionOnlyShowsTheUsersVoice() {
        panel.working(true)
        panel.speaking(true)
        panel.caption("打开\n地图", false)
        assertEquals(RingState("打开 地图", speaking = true, working = true), panel.snapshot())
        panel.speaking(false)
        assertEquals(RingState(working = true), panel.snapshot())
    }

    @Test fun actionsCloseSpeechAndLateResultsCannotReopenIt() {
        panel.speaking(true)
        panel.caption("打开", false)
        panel.speaking(false)
        panel.working(true)
        panel.caption("打开地图", true)
        assertEquals(RingState(working = true), panel.snapshot())
        panel.working(false)
        now += 1000
        assertEquals(RingState(), panel.snapshot())
    }

    @Test fun clearCancelsTheHoldImmediately() {
        panel.working(true)
        panel.working(false)
        panel.clear(false)
        assertEquals(RingState(), panel.snapshot())
    }

    @Test fun microphoneMuteDoesNotHideGenuineActivity() {
        panel.clear(true)
        panel.working(true)
        panel.caption("静音", true)
        assertEquals(RingState(muted = true, working = true), panel.snapshot())
    }

    @Test fun announcementDisplaysBrieflyEvenWhileMutedAndExpiresCleanly() {
        panel.clear(true)
        panel.announce("已暂停收音 · 双击恢复", 2000L)
        assertEquals(RingState(voice = "已暂停收音 · 双击恢复", muted = true), panel.snapshot())
        now += 2100L
        assertEquals(RingState(muted = true), panel.snapshot())
    }
}
