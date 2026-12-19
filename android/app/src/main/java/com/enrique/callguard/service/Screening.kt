package com.enrique.callguard.service

import com.enrique.callguard.data.ScreenedCallLog
import kotlinx.coroutines.CancellationException

internal enum class Action { PASSED, REJECTED, SILENCED }

internal data class Decision(
    val action: Action,
    val reason: String,
    val isInContacts: Boolean? = null,
    val bypassReason: String? = null
)

internal suspend fun decide(
    enabled: Boolean,
    blockFailed: Boolean,
    verificationFailed: Boolean,
    aggressive: Boolean,
    silenceUnknowns: Boolean,
    canSilence: Boolean,
    blacklisted: suspend () -> Boolean,
    contact: () -> Boolean?
): Decision {
    if (!enabled) return Decision(Action.PASSED, "Screening disabled", bypassReason = "SCREENING_DISABLED")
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

// One owner of dispatch per callback. Only decision failures may select a fallback.
internal suspend fun screenAndAudit(
    number: String,
    verificationStatus: Int,
    startedAt: Long,
    elapsedRealtime: () -> Long,
    evaluate: suspend () -> Decision,
    respond: (Action) -> Unit,
    persist: suspend (ScreenedCallLog) -> Unit,
    report: (String, Exception) -> Unit
) {
    val decision = if (number.isEmpty()) {
        Decision(Action.PASSED, "No usable caller number", bypassReason = "EMPTY_NUMBER")
    } else try {
        evaluate()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        report("decision", e)
        Decision(Action.PASSED, "Screening exception; fail-open",
            bypassReason = "SCREENING_EXCEPTION:${e.javaClass.simpleName}")
    }

    // Sample on the dispatch thread, before binder or storage can add latency.
    val latency = elapsedRealtime() - startedAt
    val sent = try {
        respond(decision.action)
        true
    } catch (e: Exception) {
        report("response", e)
        false
    }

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
