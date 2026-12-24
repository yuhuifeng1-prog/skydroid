package com.skyphone.overlay

import com.skyphone.overlay.capture.AppliedCapture
import com.skyphone.overlay.capture.Geometry
import com.skyphone.overlay.capture.ScreenGeometry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GeometryTest {
    @Test
    fun streamSizeMatchesDesktopBudget() {
        assertEquals(480 to 1056, Geometry.computeStreamSize(1440, 3168, 1056))
        assertEquals(1056 to 480, Geometry.computeStreamSize(3168, 1440, 1056))
        assertEquals(480 to 1056, Geometry.computeStreamSize(1080, 2376, 1056))
        for ((w, h) in listOf(720 to 1280, 1080 to 2400, 1440 to 3088, 2560 to 1600)) {
            for ((pw, ph) in listOf(w to h, h to w)) {
                val (sw, sh) = Geometry.computeStreamSize(pw, ph, 1056)
                assertEquals(0, sw % 16)
                assertEquals(0, sh % 16)
                assertTrue(maxOf(sw, sh) <= 1072)
            }
        }
    }

    @Test
    fun rotationKeepsTheFollowingSizeChange() {
        val portrait = ScreenGeometry(1080, 2400, 480, 1056, rotation = 0)
        val rotationOnly = portrait.copy(rotation = 1)
        val landscape = ScreenGeometry(2400, 1080, 1056, 480, rotation = 1)
        val first = Geometry.nextAppliedCapture(null, portrait)
        assertEquals(AppliedCapture(480, 1056, 0), first)
        assertEquals(null, Geometry.nextAppliedCapture(first, portrait))
        val lagged = Geometry.nextAppliedCapture(first, rotationOnly)
        assertEquals(AppliedCapture(480, 1056, 1), lagged)
        assertEquals(AppliedCapture(1056, 480, 1), Geometry.nextAppliedCapture(lagged, landscape))
        assertEquals(null, Geometry.nextAppliedCapture(first, portrait.copy(videoW = 0, videoH = 0)))
    }

    @Test
    fun coordinateMappingScalesVideoToPhysical() {
        val geo = ScreenGeometry(physW = 1440, physH = 3168, videoW = 480, videoH = 1056, rotation = 0)
        assertEquals(720f, geo.toPhysicalX(240f), 0.01f)
        assertEquals(1584f, geo.toPhysicalY(528f), 0.01f)
        assertEquals(1439f, geo.toPhysicalX(600f), 0.01f)
        assertEquals(0f, geo.toPhysicalY(-50f), 0.01f)
        assertEquals(240f, geo.toVideoX(720f), 0.01f)
    }
}
