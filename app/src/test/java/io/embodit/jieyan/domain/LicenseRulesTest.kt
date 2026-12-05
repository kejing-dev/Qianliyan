package io.embodit.jieyan.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LicenseRulesTest {
    private val now = 1_800_000_000_000L
    private val day = LicenseRules.DAY_MS

    @Test
    fun `a build without a license server has no gate`() {
        assertEquals(LicenseStatus.OFF, LicenseRules.status(required = false, grant = null, nowMs = now))
        assertEquals(LicenseStatus.OFF, LicenseRules.status(required = false, grant = LicenseGrant("X", now - 1, 0), nowMs = now))
        assertFalse(LicenseStatus.OFF.blocksPairing)
    }

    @Test
    fun `needed until a code is accepted, expired once its date has passed`() {
        assertEquals(LicenseStatus.NEEDED, LicenseRules.status(true, null, now))
        assertEquals(LicenseStatus.ACTIVE, LicenseRules.status(true, LicenseGrant("X", null, 0), now))
        assertEquals(LicenseStatus.ACTIVE, LicenseRules.status(true, LicenseGrant("X", now + 1, 0), now))
        assertEquals(LicenseStatus.EXPIRED, LicenseRules.status(true, LicenseGrant("X", now, 0), now))
        assertTrue(LicenseStatus.NEEDED.blocksPairing && LicenseStatus.CHECKING.blocksPairing && LicenseStatus.EXPIRED.blocksPairing)
        assertFalse(LicenseStatus.ACTIVE.blocksPairing)
    }

    @Test
    fun `days left round up and never go below zero`() {
        assertNull(LicenseRules.daysLeft(null, now))
        assertNull(LicenseRules.daysLeft(LicenseGrant("X", null, 0), now))
        assertEquals(1, LicenseRules.daysLeft(LicenseGrant("X", now + 1, 0), now))
        assertEquals(7, LicenseRules.daysLeft(LicenseGrant("X", now + 7 * day, 0), now))
        assertEquals(8, LicenseRules.daysLeft(LicenseGrant("X", now + 7 * day + 1, 0), now))
        assertEquals(0, LicenseRules.daysLeft(LicenseGrant("X", now - day, 0), now))
    }

    @Test
    fun `a typed code loses blanks and line ends, keeps its case, and is capped`() {
        assertEquals("ab-CD-12", LicenseRules.normalise("  ab-CD -12\n"))
        assertEquals("", LicenseRules.normalise(" \t\n"))
        assertEquals(LicenseRules.MAX_CODE, LicenseRules.normalise("x".repeat(500)).length)
    }

    @Test
    fun `the mask never shows a whole code`() {
        assertEquals("ABCD…WXYZ", LicenseRules.mask("ABCD-1234-WXYZ"))
        assertEquals("…78", LicenseRules.mask("12345678"))
        assertEquals("…", LicenseRules.mask(""))
    }
}
