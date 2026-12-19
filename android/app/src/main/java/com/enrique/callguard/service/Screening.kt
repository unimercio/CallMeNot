package com.enrique.callguard.service

import com.enrique.callguard.data.ScreenedCallLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeoutOrNull

internal enum class Action { PASSED, REJECTED, SILENCED }

internal data class Decision(
    val action: Action,
    val reason: String,
    val isInContacts: Boolean? = null,
    val bypassReason: String? = null
)

internal suspend fun decide(
    blockFailed: Boolean,
    verificationFailed: Boolean,
    aggressive: Boolean,
    silenceUnknowns: Boolean,
    canSilence: Boolean,
    blacklisted: suspend () -> Boolean,
    contact: () -> Boolean?
): Decision {
    if (blockFailed && verificationFailed) {
        return Decision(Action.REJECTED, "STIR/SHAKEN Verification Failed")
    }
    if (blacklisted()) return Decision(Action.REJECTED, "In Blacklist Database")

    // Preserve the existing non-contact rules on read failure, but keep membership unknown.
    val known = contact()
    return when {
        aggressive && known != true -> Decision(Action.REJECTED, "Aggressive Mode (Not in Contacts)", known)
        silenceUnknowns && known != true && canSilence ->
            Decision(Action.SILENCED, "Silence Unknowns Enabled", known)
        silenceUnknowns && known != true ->
            Decision(Action.PASSED, "Silencing unavailable", known, "SILENCE_UNSUPPORTED")
        else -> Decision(Action.PASSED, "No blocking rule matched", known)
    }
}

internal const val DECISION_BUDGET_MS = 700L
internal const val TIMEOUT_REASON = "SCREENING_TIMEOUT"

// Only the parent dispatches. A timeout must not wait for a blocked contacts
// provider or Room worker to finish cancelling before answering Telecom.
internal suspend fun screenAndAudit(
    enabled: Boolean,
    number: String,
    verificationStatus: Int,
    startedAt: Long,
    elapsedRealtime: () -> Long,
    evaluate: suspend () -> Decision,
    respond: (Action) -> Unit,
    persist: suspend (ScreenedCallLog) -> Unit,
    report: (String, Exception) -> Unit
) = supervisorScope {
    fun dispatch(action: Action): Boolean = try {
        respond(action)
        true
    } catch (e: Exception) {
        report("response", e)
        false
    }

    if (!enabled) {
        dispatch(Action.PASSED)
        return@supervisorScope
    }

    val remaining = DECISION_BUDGET_MS - (elapsedRealtime() - startedAt)
    val work = if (number.isNotEmpty() && remaining > 0) {
        async(Dispatchers.IO) { evaluate() }
    } else null
    val result = when {
        number.isEmpty() -> Decision(Action.PASSED, "No usable caller number", bypassReason = "EMPTY_NUMBER")
        work == null -> null
        else -> try {
            // Only the await is inside the timeout. The worker is a sibling of the timer.
            withTimeoutOrNull(remaining) { work.await() }
        } catch (e: Exception) {
            // Propagate parent cancellation, but fail open if just the lookup was cancelled.
            currentCoroutineContext().ensureActive()
            report("decision", e)
            Decision(
                Action.PASSED, "Screening exception; fail-open",
                bypassReason = "SCREENING_EXCEPTION:${e.javaClass.simpleName}"
            )
        }
    }

    // A result can be queued before the deadline but reach Main after it.
    val latency = elapsedRealtime() - startedAt
    val decision = if (result == null || latency >= DECISION_BUDGET_MS) {
        Decision(Action.PASSED, "Screening timed out", bypassReason = TIMEOUT_REASON)
    } else result
    val sent = dispatch(decision.action)
    work?.cancel() // Even cancellation handlers must run after the response.

    try {
        persist(ScreenedCallLog(
            number = number.ifEmpty { "<unknown>" },
            actionTaken = decision.action.name,
            reason = decision.reason,
            verificationStatus = verificationStatus,
            decisionLatencyMs = latency,
            isInContacts = decision.isInContacts,
            bypassReason = decision.bypassReason,
            responseSent = sent
        ))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        report("audit", e)
    }
}
