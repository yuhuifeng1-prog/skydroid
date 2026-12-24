package com.skyphone.overlay

import com.skyphone.overlay.net.Credentials
import com.skyphone.overlay.ui.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class HomeStateTest {
    @Test
    fun accountStateAllowsRefreshableSessionAndFlagsRejectedOrUnrefreshable() {
        val now = 10_000L
        val fresh = Credentials("at", "rt", "acct", now + 600, "plus", null)
        val expiring = fresh.copy(expiresAt = now + 30)
        val expiredNoRefresh = fresh.copy(expiresAt = now - 10, refreshToken = null)
        assertEquals(Account.MISSING, resolveAccount(null, rejected = false, nowSec = now))
        assertEquals(Account.READY, resolveAccount(fresh, rejected = false, nowSec = now))
        assertEquals(Account.READY, resolveAccount(expiring, rejected = false, nowSec = now))
        assertEquals(Account.EXPIRED, resolveAccount(expiring, rejected = true, nowSec = now))
        assertEquals(Account.EXPIRED, resolveAccount(expiredNoRefresh, rejected = false, nowSec = now))
        assertEquals("ChatGPT Pro Max", displayPlan("promax"))
        assertEquals("ChatGPT Plus", displayPlan("Plus"))
        assertEquals("未知套餐", displayPlan(null))
        assertTrue(formatAccountExpiry(expiring, now, Locale.US).contains("自动续期"))
        assertTrue(formatAccountExpiry(expiredNoRefresh, now, Locale.US).contains("已过期"))
    }

    @Test
    fun eachGrantUnlocksOnlyTheNextStep() {
        val status = SessionStatus.DISCONNECTED
        assertEquals(Step.ACCOUNT, nextStep(status, Account.MISSING, false, false, false, false))
        assertEquals(Step.EXPIRED, nextStep(status, Account.EXPIRED, true, true, false, false))
        assertEquals(Step.MIC, nextStep(status, Account.READY, false, false, false, false))
        assertEquals(Step.ACCESS, nextStep(status, Account.READY, true, false, false, false))
        assertEquals(Step.READY, nextStep(status, Account.READY, true, true, false, false))
        assertEquals(Step.MUTED, nextStep(SessionStatus.CONNECTED, Account.READY, true, true, true, false))
    }

    @Test
    fun consentAndNetworkRecoveryAreExplicit() {
        assertEquals(Step.CANCELLED, nextStep(SessionStatus.DISCONNECTED, Account.READY, true, true, true, true))
        assertEquals(Step.RETRY, nextStep(SessionStatus.ERROR, Account.READY, true, true, true, false))
    }

    @Test
    fun stopRemainsReachableEvenIfAccountOrPermissionsChange() {
        for ((status, expected) in mapOf(SessionStatus.CONNECTING to Step.CONNECTING,
            SessionStatus.CONNECTED to Step.LIVE, SessionStatus.EXECUTING to Step.RUNNING)) {
            assertEquals(expected, nextStep(status, Account.EXPIRED, false, false, false, true))
        }
    }
}
