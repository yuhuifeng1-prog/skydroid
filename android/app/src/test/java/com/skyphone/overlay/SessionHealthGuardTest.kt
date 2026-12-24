package com.skyphone.overlay

import com.skyphone.overlay.input.MousePolicy
import com.skyphone.overlay.service.AccessibilityHealth
import com.skyphone.overlay.service.SessionHealthGuard
import com.skyphone.overlay.webrtc.RemoteCommandUpdate
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionHealthGuardTest {

    @Test
    fun transientRebindWithinGracePausesDispatchAndRecovers() {
        val guard = SessionHealthGuard(graceMs = 3_000L)
        assertTrue(guard.canDispatchPhysical)
        assertEquals(AccessibilityHealth.REBINDING, guard.observe(connected = false, enabledInSettings = true, nowMs = 1_000L))
        assertFalse(guard.canDispatchPhysical)
        assertEquals(AccessibilityHealth.REBINDING, guard.observe(connected = false, enabledInSettings = true, nowMs = 2_500L))
        assertFalse(guard.canDispatchPhysical)
        assertEquals(AccessibilityHealth.CONNECTED, guard.observe(connected = true, enabledInSettings = true, nowMs = 2_900L))
        assertTrue(guard.canDispatchPhysical)
    }

    @Test
    fun graceTimeoutIsTerminalAndLateRebindDoesNotResume() {
        val guard = SessionHealthGuard(graceMs = 3_000L)
        assertEquals(AccessibilityHealth.REBINDING, guard.observe(connected = false, enabledInSettings = true, nowMs = 1_000L))
        assertEquals(AccessibilityHealth.TIMED_OUT, guard.observe(connected = false, enabledInSettings = true, nowMs = 4_000L))
        assertFalse(guard.canDispatchPhysical)
        assertEquals(AccessibilityHealth.TIMED_OUT, guard.observe(connected = true, enabledInSettings = true, nowMs = 4_200L))
        assertFalse(guard.canDispatchPhysical)
    }

    @Test
    fun realRevocationFailsImmediatelyWithoutWaitingForGrace() {
        val guard = SessionHealthGuard(graceMs = 3_000L)
        assertEquals(AccessibilityHealth.REVOKED, guard.observe(connected = false, enabledInSettings = false, nowMs = 1_000L))
        assertFalse(guard.canDispatchPhysical)
        assertEquals(AccessibilityHealth.REVOKED, guard.observe(connected = true, enabledInSettings = true, nowMs = 1_100L))
        assertFalse(guard.canDispatchPhysical)
    }

    @Test
    fun userStopDuringGraceIsImmediateAndNeverResumes() {
        val guard = SessionHealthGuard(graceMs = 3_000L)
        assertEquals(AccessibilityHealth.REBINDING, guard.observe(connected = false, enabledInSettings = true, nowMs = 1_000L))
        guard.stop()
        assertEquals(AccessibilityHealth.STOPPED, guard.health)
        assertFalse(guard.canDispatchPhysical)
        assertEquals(AccessibilityHealth.STOPPED, guard.observe(connected = true, enabledInSettings = true, nowMs = 1_200L))
        assertFalse(guard.canDispatchPhysical)
    }

    @Test
    fun rejectedBatchReceiptsCarryFailedStatusAndNonEmptyCode() {
        val updates = listOf(
            RemoteCommandUpdate("c_1", "ready", null, JSONObject("""{"type":"computer.click","x":100,"y":200}""")),
            RemoteCommandUpdate("c_2", "ready", null, JSONObject("""{"type":"computer.press","key":"ENTER"}""")),
        )
        val results = SessionHealthGuard.failedResults(updates, { 1_797_900_000_000L })
        assertEquals(2, results.size)
        for ((i, r) in results.withIndex()) {
            assertEquals(updates[i].commandId, r.getString("command_id"))
            assertEquals("failed", r.getString("status"))
            assertEquals("accessibility_not_connected", r.getString("code"))
            assertTrue(r.getDouble("timestamp") > 0)
        }
    }

    @Test
    fun newSessionResetsGuardAfterPreviousStopOrTerminalFailure() {
        val guard = SessionHealthGuard(graceMs = 3_000L)
        guard.stop()
        assertEquals(AccessibilityHealth.STOPPED, guard.health)
        guard.reset()
        assertEquals(AccessibilityHealth.CONNECTED, guard.health)
        assertTrue(guard.canDispatchPhysical)

        assertEquals(AccessibilityHealth.REVOKED, guard.observe(connected = false, enabledInSettings = false, nowMs = 10L))
        guard.reset()
        assertEquals(AccessibilityHealth.CONNECTED, guard.health)
        assertTrue(guard.canDispatchPhysical)
    }

    @Test
    fun lateCallbacksAfterManualStopDuringRebindCannotRestartSession() {
        val guard = SessionHealthGuard(graceMs = 3_000L)
        assertEquals(AccessibilityHealth.REBINDING, guard.observe(connected = false, enabledInSettings = true, nowMs = 1_000L))
        guard.stop()

        assertEquals(AccessibilityHealth.STOPPED, guard.observe(connected = true, enabledInSettings = true, nowMs = 1_200L))
        assertEquals(AccessibilityHealth.STOPPED, guard.observe(connected = false, enabledInSettings = true, nowMs = 5_000L))
        assertEquals(AccessibilityHealth.STOPPED, guard.observe(connected = false, enabledInSettings = false, nowMs = 5_100L))
        guard.stop()
        assertEquals(AccessibilityHealth.STOPPED, guard.health)
        assertFalse(guard.canDispatchPhysical)
    }

    @Test
    fun lateRebindAfterProjectionStopOrRevocationNeverResumes() {
        val guard = SessionHealthGuard(graceMs = 3_000L)
        guard.observe(connected = false, enabledInSettings = true, nowMs = 1_000L)
        guard.stop()
        assertEquals(AccessibilityHealth.STOPPED, guard.observe(connected = true, enabledInSettings = true, nowMs = 1_500L))
        assertFalse(guard.canDispatchPhysical)

        val revoked = SessionHealthGuard(graceMs = 3_000L)
        assertEquals(AccessibilityHealth.REVOKED, revoked.observe(connected = false, enabledInSettings = false, nowMs = 500L))
        revoked.stop()
        assertEquals(AccessibilityHealth.STOPPED, revoked.observe(connected = true, enabledInSettings = true, nowMs = 900L))
        assertFalse(revoked.canDispatchPhysical)
    }

    @Test
    fun physicalKeyboardRefusesUnicodeOrLineBreaksWithoutPartialInput() {
        assertEquals(listOf(65,32,55),MousePolicy.textCodes("A 7"))
        assertEquals(null,MousePolicy.textCodes("ab中"))
        assertEquals(null,MousePolicy.textCodes("ok\n"))
        assertEquals(null,MousePolicy.textCodes("a".repeat(129)))
    }

    @Test
    fun mouseOnlyEmitsBoundedIntegerCoordinatesAndDurations() {
        assertEquals("M 10 90 80 35 1200",MousePolicy.command(10f,90f,80f,35f,9999))
        assertEquals(null,MousePolicy.command(Float.NaN,0f,0f,0f,200))
        assertEquals(null,MousePolicy.command(-1f,0f,0f,0f,200))
        assertEquals(null,MousePolicy.command(1f,0f,0f,16385f,200))
    }

    @Test
    fun wheelReflectsDirectionAndLimitsMagnitude() {
        assertEquals(0 to -1,MousePolicy.wheel(0f,35f))
        assertEquals(8 to 8,MousePolicy.wheel(10000f,-9000f))
        assertEquals(0 to 0,MousePolicy.wheel(Float.NaN,0f))
    }
}
