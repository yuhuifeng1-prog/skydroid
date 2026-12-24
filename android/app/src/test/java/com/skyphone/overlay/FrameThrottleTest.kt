package com.skyphone.overlay

import com.skyphone.overlay.capture.FrameThrottle
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Test

class FrameThrottleTest {
    @Test fun finalScreenChangeAfterATapIsDeliveredEvenWhenAnimationStops() {
        val t = FrameThrottle { 62_000_000L }
        assertTrue(t.acceptFresh(1L))
        assertTrue(t.tryAcquireDelivery(1_000_000L))
        assertTrue(t.acceptFresh(2L))
        assertFalse(t.tryAcquireDelivery(16_500_000L))
        assertEquals(47L, t.remainingMs(16_500_000L))
        assertFalse(t.acceptFresh(2L))
        assertTrue(t.canRetry(2L))
        assertTrue(t.tryAcquireDelivery(63_500_000L))
        assertFalse(t.canRetry(2L))
        assertFalse(t.pending)
    }

    @Test fun pendingDeliveryNeverReplaysAnOlderOrRotatedScreen() {
        val t = FrameThrottle { 62_000_000L }
        for (frame in 1L..3L) {
            assertTrue(t.acceptFresh(frame))
            t.tryAcquireDelivery(frame * 10_000_000L)
        }
        assertFalse(t.canRetry(2L))
        assertTrue(t.canRetry(3L))
        t.reset()
        assertFalse(t.canRetry(3L))
        assertFalse(t.pending)
        assertEquals(0L, t.remainingMs(30_000_000L))
    }

    @Test
    fun duplicateTextureRereadsDoNotConsumeDeliveryBudget() {
        val throttle = FrameThrottle { 62_000_000L }
        assertTrue(throttle.acceptFresh(1_000_000_000L))
        assertTrue(throttle.tryAcquireDelivery(10_000_000L))

        assertTrue(throttle.acceptFresh(1_016_000_000L))
        assertFalse(throttle.tryAcquireDelivery(26_000_000L))

        if (throttle.acceptFresh(1_016_000_000L)) throttle.tryAcquireDelivery(65_000_000L)
        assertFalse(throttle.acceptFresh(900_000_000L))

        assertTrue(throttle.acceptFresh(1_070_000_000L))
        assertTrue(throttle.tryAcquireDelivery(80_000_000L))
    }

    @Test
    fun rateLimitsFreshFramesToTargetCadenceAndResetsOnRestart() {
        val throttle = FrameThrottle { 62_000_000L }
        assertTrue(throttle.acceptFresh(100L))
        assertTrue(throttle.tryAcquireDelivery(1_000_000L))

        assertTrue(throttle.acceptFresh(200L))
        assertFalse(throttle.tryAcquireDelivery(40_000_000L))

        assertTrue(throttle.acceptFresh(300L))
        assertTrue(throttle.tryAcquireDelivery(70_000_000L))

        throttle.reset()
        assertTrue(throttle.acceptFresh(400L))
        assertTrue(throttle.tryAcquireDelivery(75_000_000L))
    }
}
