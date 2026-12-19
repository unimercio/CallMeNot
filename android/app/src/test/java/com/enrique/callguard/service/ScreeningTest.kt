package com.enrique.callguard.service

import com.enrique.callguard.data.ScreenedCallLog
import com.enrique.callguard.ui.displayAction
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class ScreeningTest {
    @Test
    fun responsePrecedesSuspendedAuditAndLatencyStopsAtDispatch() = runBlocking {
        var now = 100L
        val events = mutableListOf<String>()
        val releaseWrite = CompletableDeferred<Unit>()
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            screenAndAudit("123", 1, now, { now },
                evaluate = {
                    now += 53
                    Decision(Action.SILENCED, "unknown", false)
                },
                respond = {
                    events.add(it.name)
                    now += 100
                },
                persist = {
                    events.add("writing")
                    releaseWrite.await()
                    assertEquals(53L, it.decisionLatencyMs)
                    assertEquals(true, it.responseSent)
                    assertEquals(false, it.isInContacts)
                },
                report = { _, error -> throw error }
            )
        }
        try {
            assertEquals(listOf("SILENCED", "writing"), events)
            assertFalse(job.isCompleted)
            now += 5000
        } finally {
            releaseWrite.complete(Unit)
        }
        job.join()
    }

    @Test
    fun brokenAuditNeverReentersDispatchOnAnyPath() = runBlocking {
        val cases = listOf<Pair<String, suspend () -> Decision>>(
            "123" to suspend { Decision(Action.REJECTED, "blocked") },
            "123" to suspend { Decision(Action.SILENCED, "silent") },
            "123" to suspend { Decision(Action.PASSED, "allowed") },
            "123" to suspend { policy(enabled = false) },
            "" to suspend { throw AssertionError("empty number evaluated") },
            "123" to suspend { error("read failure") }
        )
        val actions = mutableListOf<Action>()
        val bypasses = mutableListOf<String?>()
        val failures = mutableListOf<String>()
        for ((number, evaluate) in cases) {
            screenAndAudit(number, 0, 0, { 15L }, evaluate,
                respond = { actions.add(it) },
                persist = {
                    bypasses.add(it.bypassReason)
                    error("write failure")
                },
                report = { stage, _ -> failures.add(stage) }
            )
        }
        assertEquals(listOf("REJECTED", "SILENCED", "PASSED", "PASSED", "PASSED", "PASSED"), actions.map { it.name })
        assertEquals(listOf(null, null, null, "SCREENING_DISABLED", "EMPTY_NUMBER",
            "SCREENING_EXCEPTION:IllegalStateException"), bypasses)
        assertEquals(6, failures.count { it == "audit" })
        assertEquals(1, failures.count { it == "decision" })
    }

    @Test
    fun failedDispatchIsRecordedOnceWithoutRetry() = runBlocking {
        val attempts = mutableListOf<Action>()
        val rows = mutableListOf<ScreenedCallLog>()
        screenAndAudit("123", 2, 0, { 1L },
            evaluate = { policy(failed = true) },
            respond = { attempts.add(it); error("dispatch failed") },
            persist = { rows.add(it) },
            report = { stage, _ -> assertEquals("response", stage) }
        )
        assertEquals(listOf(Action.REJECTED), attempts)
        assertEquals(false, rows.single().responseSent)
        assertEquals("REJECTED", rows.single().actionTaken)
        assertEquals("RESPONSE FAILED", rows.single().displayAction)
    }

    @Test
    fun preservesLocalPriorityAndGuardsOlderAndroid() = runBlocking {
        assertEquals("SCREENING_DISABLED", policy(enabled = false, failed = true).bypassReason)
        assertEquals("STIR/SHAKEN Verification Failed", policy(failed = true, listed = true).reason)
        assertEquals("In Blacklist Database", policy(listed = true, contact = true).reason)
        assertEquals(Action.PASSED, policy(failed = true, blockFailed = false).action)
        assertEquals(Action.PASSED, policy(contact = true, aggressive = true, silence = true).action)
        assertEquals(Action.REJECTED, policy(aggressive = true, silence = true).action)
        assertEquals(Action.SILENCED, policy(silence = true).action)
        assertEquals(Action.PASSED, policy(silence = true, canSilence = false).action)
        assertEquals(Action.PASSED, policy().action)
        val unreadable = policy(contact = null, aggressive = true)
        assertNull(unreadable.isInContacts)
        assertEquals(Action.REJECTED, unreadable.action)
    }

    private suspend fun policy(
        enabled: Boolean = true,
        blockFailed: Boolean = true,
        failed: Boolean = false,
        listed: Boolean = false,
        contact: Boolean? = false,
        aggressive: Boolean = false,
        silence: Boolean = false,
        canSilence: Boolean = true
    ) = decide(enabled, blockFailed, failed, aggressive, silence, canSilence, { listed }, { contact })
}
