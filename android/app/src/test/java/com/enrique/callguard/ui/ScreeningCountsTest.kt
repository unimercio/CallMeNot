package com.enrique.callguard.ui

import com.enrique.callguard.data.ScreenedCallLog
import org.junit.Assert.assertEquals
import org.junit.Test

class ScreeningCountsTest {
    @Test
    fun bypassesAndFailedDispatchesStayOutOfAllScreenedTotals() {
        val pass = ScreenedCallLog(number = "123", actionTaken = "PASSED", reason = "test",
            verificationStatus = 0, responseSent = true)
        val bypasses = listOf("SCREENING_DISABLED", "EMPTY_NUMBER", "SILENCE_UNSUPPORTED",
            "SCREENING_EXCEPTION:IOException", "SCREENING_TIMEOUT").map { pass.copy(bypassReason = it) }
        val logs = bypasses + listOf(
            pass,
            pass.copy(actionTaken = "SILENCED"),
            pass.copy(actionTaken = "REJECTED", responseSent = null), // v1
            pass.copy(actionTaken = "REJECTED", responseSent = false),
            pass.copy(bypassReason = "SCREENING_TIMEOUT", responseSent = false)
        )
        val counts = screeningCounts(logs)
        assertEquals(ScreeningCounts(blocked = 1, silenced = 1, passed = 1, bypassed = 5, failed = 2), counts)
        assertEquals(3, counts.screened)
        assertEquals("BYPASSED", bypasses.first().displayAction)
        assertEquals("RESPONSE FAILED", logs.last().displayAction)
        assertEquals(0, screeningCounts(emptyList()).screened)
    }
}
