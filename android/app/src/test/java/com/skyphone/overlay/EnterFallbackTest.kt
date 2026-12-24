package com.skyphone.overlay

import com.skyphone.overlay.input.InputKey
import com.skyphone.overlay.input.InputStatus
import com.skyphone.overlay.input.NodeEnterTarget
import com.skyphone.overlay.input.dispatchEnter
import com.skyphone.overlay.input.dropLastCodePoint
import org.junit.Assert.assertEquals
import org.junit.Test

class EnterFallbackTest {

    @Test
    fun imeEditorActionStopsWithoutDuplicateKeyEventOrNodeSubmit() {
        val calls = mutableListOf<String>()
        val status = dispatchEnter(
            hasImeConnection = true,
            imeAction = 3,
            imeNoEnterAction = false,
            performImeAction = { action -> calls.add("imeAction($action)"); true },
            sendImeEnter = { calls.add("imeKey"); true },
            findNodeTarget = { calls.add("node"); null },
        )
        assertEquals(InputStatus.IME_ACTION, status)
        assertEquals(listOf("imeAction(3)"), calls)
    }

    @Test
    fun noEnterActionFlagFallsBackToSingleImeEnterKeyEvent() {
        val calls = mutableListOf<String>()
        val status = dispatchEnter(
            hasImeConnection = true,
            imeAction = 3,
            imeNoEnterAction = true,
            performImeAction = { calls.add("imeAction"); true },
            sendImeEnter = { calls.add("imeKey"); true },
            findNodeTarget = { calls.add("node"); null },
        )
        assertEquals(InputStatus.IME_KEYEVENT, status)
        assertEquals(listOf("imeKey"), calls)
    }

    @Test
    fun missingImeConnectionUsesAccessibilityNodeImeEnterOnce() {
        val calls = mutableListOf<String>()
        val status = dispatchEnter(
            hasImeConnection = false,
            imeAction = InputKey.IME_ACTION_NONE,
            imeNoEnterAction = false,
            performImeAction = { calls.add("imeAction"); true },
            sendImeEnter = { calls.add("imeKey"); true },
            findNodeTarget = {
                calls.add("findNode")
                NodeEnterTarget(
                    supportsImeEnter = true,
                    isMultiLine = false,
                    isPassword = false,
                    performImeEnter = { calls.add("nodeImeEnter"); true },
                    insertNewline = { calls.add("newline"); true },
                )
            },
        )
        assertEquals(InputStatus.NODE_IME_ENTER, status)
        assertEquals(listOf("findNode", "nodeImeEnter"), calls)
    }

    @Test
    fun rejectedSingleLineNodeEnterIsReportedUnhandledWithoutFakeNewline() {
        val calls = mutableListOf<String>()
        val status = dispatchEnter(
            hasImeConnection = false,
            imeAction = InputKey.IME_ACTION_NONE,
            imeNoEnterAction = false,
            performImeAction = { false },
            sendImeEnter = { false },
            findNodeTarget = {
                NodeEnterTarget(
                    supportsImeEnter = true,
                    isMultiLine = false,
                    isPassword = false,
                    performImeEnter = { calls.add("nodeImeEnter"); false },
                    insertNewline = { calls.add("newline"); true },
                )
            },
        )
        assertEquals(InputStatus.UNHANDLED, status)
        assertEquals(listOf("nodeImeEnter"), calls)
    }

    @Test
    fun multilineNonPasswordCanInsertNewlineButPasswordNeverDoes() {
        val multiline = dispatchEnter(
            hasImeConnection = false,
            imeAction = InputKey.IME_ACTION_NONE,
            imeNoEnterAction = false,
            performImeAction = { false },
            sendImeEnter = { false },
            findNodeTarget = {
                NodeEnterTarget(
                    supportsImeEnter = false,
                    isMultiLine = true,
                    isPassword = false,
                    performImeEnter = { false },
                    insertNewline = { true },
                )
            },
        )
        assertEquals(InputStatus.NODE_NEWLINE, multiline)

        var passwordRead = false
        val password = dispatchEnter(
            hasImeConnection = false,
            imeAction = InputKey.IME_ACTION_NONE,
            imeNoEnterAction = false,
            performImeAction = { false },
            sendImeEnter = { false },
            findNodeTarget = {
                NodeEnterTarget(
                    supportsImeEnter = false,
                    isMultiLine = true,
                    isPassword = true,
                    performImeEnter = { false },
                    insertNewline = { passwordRead = true; true },
                )
            },
        )
        assertEquals(InputStatus.UNHANDLED, password)
        assertEquals(false, passwordRead)
    }

    @Test
    fun noFocusedOrRecentNodeReportsNoInputTarget() {
        val status = dispatchEnter(
            hasImeConnection = false,
            imeAction = InputKey.IME_ACTION_NONE,
            imeNoEnterAction = false,
            performImeAction = { false },
            sendImeEnter = { false },
            findNodeTarget = { null },
        )
        assertEquals(InputStatus.NO_INPUT_TARGET, status)
    }

    @Test
    fun backspaceDropsWholeCodePointIncludingSurrogatePairs() {
        assertEquals("hello", dropLastCodePoint("hello "))
        assertEquals("你好，Skyphon", dropLastCodePoint("你好，Skyphone"))
        assertEquals("你好", dropLastCodePoint("你好😀"))
        assertEquals("", dropLastCodePoint(""))
    }
}
