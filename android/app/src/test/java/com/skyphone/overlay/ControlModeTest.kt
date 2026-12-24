package com.skyphone.overlay

import android.os.IBinder
import android.text.InputType
import android.view.Surface
import com.skyphone.overlay.input.ControlMode
import com.skyphone.overlay.input.IMouse
import com.skyphone.overlay.input.LocalBinderHandoff
import com.skyphone.overlay.input.acceptsInput
import org.junit.Assert.*
import org.junit.Test

class ControlModeTest {
    @Test fun defaultsToStandardOnInstallAndUpgrade() {
        assertEquals(ControlMode.STANDARD, ControlMode.stored(null))
        assertEquals(ControlMode.STANDARD, ControlMode.stored("unknown"))
        for (mode in ControlMode.entries) assertEquals(mode, ControlMode.stored(mode.name))
    }

    @Test fun neverFallsBackToAnotherPermission() {
        assertNull(ControlMode.STANDARD.select(null, "keys"))
        assertNull(ControlMode.ADVANCED.select("touch", null))
        assertNull(ControlMode.SHELL.select("touch", null))
        assertEquals("touch", ControlMode.STANDARD.select("touch", "keys"))
        assertEquals("keys", ControlMode.ADVANCED.select("touch", "keys"))
        assertEquals("keys", ControlMode.SHELL.select("touch", "keys"))
    }

    @Test fun distinguishesLocalInputAndShellCaptureFlags() {
        assertFalse(ControlMode.STANDARD.usesLocalInput)
        assertFalse(ControlMode.STANDARD.usesShellCapture)

        assertTrue(ControlMode.ADVANCED.usesLocalInput)
        assertFalse(ControlMode.ADVANCED.usesShellCapture)

        assertTrue(ControlMode.SHELL.usesLocalInput)
        assertTrue(ControlMode.SHELL.usesShellCapture)
    }

    @Test fun binderHandoffAcceptsOnlySingleUseMatchingToken() {
        val fakeMouse = object : IMouse {
            override fun asBinder(): IBinder? = null
            override fun request(command: String?): Boolean = true
            override fun startMirror(client: IBinder?, surface: android.view.Surface?, width: Int, height: Int, densityDpi: Int): Boolean = true
            override fun resizeMirror(width: Int, height: Int, densityDpi: Int): Boolean = true
            override fun stopMirror() {}
            override fun destroy() {}
        }
        val slot = LocalBinderHandoff.open("11111111-2222-3333-4444-555555555555")
        try {
            assertFalse(LocalBinderHandoff.deliver("wrong-token", fakeMouse))
            assertNull(slot.mouse)
            assertTrue(LocalBinderHandoff.deliver("11111111-2222-3333-4444-555555555555", fakeMouse))
            assertSame(fakeMouse, slot.await(10))
            // Replay must fail once consumed.
            assertFalse(LocalBinderHandoff.deliver("11111111-2222-3333-4444-555555555555", fakeMouse))
        } finally {
            LocalBinderHandoff.clear(slot)
        }
    }

    @Test fun rejectsPasswordEditorsEvenWithAdditionalFlags() {
        for (kind in listOf(InputType.TYPE_TEXT_VARIATION_PASSWORD, InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD)) {
            assertFalse(acceptsInput(InputType.TYPE_CLASS_TEXT or kind or InputType.TYPE_TEXT_FLAG_MULTI_LINE))
        }
        assertFalse(acceptsInput(InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD))
        assertFalse(acceptsInput(InputType.TYPE_NULL))
        assertTrue(acceptsInput(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE))
        assertTrue(acceptsInput(InputType.TYPE_CLASS_NUMBER))
    }
}
