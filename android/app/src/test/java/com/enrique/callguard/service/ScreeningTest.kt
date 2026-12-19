package com.enrique.callguard.service

import com.enrique.callguard.data.ScreenedCallLog
import com.enrique.callguard.ui.displayAction
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test

class ScreeningTest {
    @Test
    fun responsePrecedesSuspendedAuditAndLatencyStopsAtDispatch() = runBlocking {
        var now = 100L
        val events = mutableListOf<String>()
        val releaseWrite = CompletableDeferred<Unit>()
        val writing = CompletableDeferred<Unit>()
        val job = launch {
            screenAndAudit(true, "123", 1, now, { now },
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
                    writing.complete(Unit)
                    releaseWrite.await()
                    assertEquals(53L, it.decisionLatencyMs)
                    assertEquals(true, it.responseSent)
                    assertEquals(false, it.isInContacts)
                },
                report = { _, error -> throw error }
            )
        }
        try {
            withTimeout(3000) { writing.await() }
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
            "" to suspend { throw AssertionError("empty number evaluated") },
            "123" to suspend { error("read failure") }
        )
        val actions = mutableListOf<Action>()
        val bypasses = mutableListOf<String?>()
        val failures = mutableListOf<String>()
        for ((number, evaluate) in cases) {
            screenAndAudit(true, number, 0, 0, { 15L }, evaluate,
                respond = { actions.add(it) },
                persist = {
                    bypasses.add(it.bypassReason)
                    error("write failure")
                },
                report = { stage, _ -> failures.add(stage) }
            )
        }
        assertEquals(listOf("REJECTED", "SILENCED", "PASSED", "PASSED", "PASSED"), actions.map { it.name })
        assertEquals(listOf(null, null, null, "EMPTY_NUMBER",
            "SCREENING_EXCEPTION:IllegalStateException"), bypasses)
        assertEquals(5, failures.count { it == "audit" })
        assertEquals(1, failures.count { it == "decision" })
    }

    @Test
    fun failedDispatchIsRecordedOnceWithoutRetry() = runBlocking {
        val attempts = mutableListOf<Action>()
        val rows = mutableListOf<ScreenedCallLog>()
        screenAndAudit(true, "123", 2, 0, { 1L },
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

    @Test
    fun disabledPassesWithoutEvaluationOrPersistenceEvenForEmptyAndFailedCalls() = runBlocking {
        val actions = mutableListOf<Action>()
        for (number in listOf("123", "")) {
            screenAndAudit(false, number, 2, 0, { 0L },
                evaluate = { throw AssertionError("Evaluated disabled call") },
                respond = { actions.add(it) },
                persist = { throw AssertionError("Persisted disabled call") },
                report = { _, error -> throw error }
            )
        }
        assertEquals(listOf(Action.PASSED, Action.PASSED), actions)
    }

    @Test
    fun blockedLookupCannotDelayFallbackOrDispatchLateRejection() = runBlocking {
        val release = CountDownLatch(1)
        val started = CountDownLatch(1)
        val attempts = mutableListOf<Action>()
        val rows = mutableListOf<ScreenedCallLog>()
        fun now() = TimeUnit.NANOSECONDS.toMillis(System.nanoTime())
        val start = now()
        try {
            screenAndAudit(true, "123", 1, start, ::now,
                evaluate = {
                    started.countDown()
                    // Simulate a contacts provider that ignores coroutine cancellation.
                    release.await(4, TimeUnit.SECONDS)
                    Decision(Action.REJECTED, "late decision")
                },
                respond = {
                    attempts.add(it)
                    assertEquals(0L, started.count)
                    assertTrue("response waited for the blocked worker", now() - start < 3000)
                    release.countDown()
                },
                persist = { rows.add(it) },
                report = { _, error -> throw error }
            )
        } finally {
            release.countDown()
        }
        assertEquals(listOf(Action.PASSED), attempts)
        assertEquals("SCREENING_TIMEOUT", rows.single().bypassReason)
        assertEquals(true, rows.single().responseSent)
        assertEquals("BYPASSED", rows.single().displayAction)
    }

    @Test
    fun callbackTimeCountsAndQueuedLateResultsCannotWin() = runBlocking {
        for (initial in listOf(0L, DECISION_BUDGET_MS)) {
            var now = initial
            val rows = mutableListOf<ScreenedCallLog>()
            screenAndAudit(true, "123", 1, 0, { now },
                evaluate = {
                    assertEquals(0L, initial)
                    now = DECISION_BUDGET_MS
                    Decision(Action.REJECTED, "late decision")
                },
                respond = { assertEquals(Action.PASSED, it) },
                persist = { rows.add(it) },
                report = { _, error -> throw error }
            )
            assertEquals(TIMEOUT_REASON, rows.single().bypassReason)
            assertEquals(DECISION_BUDGET_MS, rows.single().decisionLatencyMs)
        }
    }

    private suspend fun policy(
        blockFailed: Boolean = true,
        failed: Boolean = false,
        listed: Boolean = false,
        contact: Boolean? = false,
        aggressive: Boolean = false,
        silence: Boolean = false,
        canSilence: Boolean = true
    ) = decide(blockFailed, failed, aggressive, silence, canSilence, { listed }, { contact })
}
