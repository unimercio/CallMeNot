package com.enrique.callguard.service

import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.os.SystemClock
import android.provider.ContactsContract
import android.telecom.Call
import android.telecom.CallScreeningService
import android.telecom.Connection
import android.util.Log
import com.enrique.callguard.data.CallGuardRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class CallScreeningServiceImpl : CallScreeningService() {
    private lateinit var repository: CallGuardRepository

    override fun onCreate() {
        super.onCreate()
        repository = CallGuardRepository(applicationContext)
    }

    override fun onScreenCall(callDetails: Call.Details) {
        val startedAt = SystemClock.elapsedRealtime()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            callDetails.callDirection != Call.Details.DIRECTION_INCOMING
        ) return

        val enabled = repository.screeningEnabledNow()
        val cancellation = CancellationSignal()
        val number = if (enabled) callDetails.handle?.schemeSpecificPart.orEmpty() else ""
        val verification = if (enabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            callDetails.callerNumberVerificationStatus
        } else {
            Connection.VERIFICATION_STATUS_NOT_VERIFIED
        }

        // Telecom may unbind as soon as we respond. Let this call finish its local audit.
        CoroutineScope(Dispatchers.Main.immediate).launch {
            screenAndAudit(
                enabled = enabled,
                number = number,
                verificationStatus = verification,
                startedAt = startedAt,
                elapsedRealtime = SystemClock::elapsedRealtime,
                evaluate = {
                    decide(
                        blockFailed = repository.blockVerifiedSpam.value,
                        verificationFailed = verification == Connection.VERIFICATION_STATUS_FAILED,
                        aggressive = repository.aggressiveMode.value,
                        silenceUnknowns = repository.silenceUnknowns.value,
                        canSilence = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q,
                        blacklisted = { repository.isBlacklisted(number) },
                        contact = { inContacts(number, cancellation) }
                    )
                },
                respond = { respondToCall(callDetails, responseFor(it)) },
                persist = { log ->
                    withContext(Dispatchers.IO) {
                        if (log.bypassReason == TIMEOUT_REASON) cancellation.cancel()
                        repository.addCallLog(log)
                    }
                },
                report = { stage, error ->
                    Log.e("CallGuardService", "Failed $stage (${error.javaClass.simpleName})")
                }
            )
        }
    }

    private fun responseFor(action: Action): CallResponse {
        val builder = CallResponse.Builder()
        when (action) {
            Action.REJECTED -> builder.setDisallowCall(true)
                .setRejectCall(true)
                .setSkipCallLog(false)
                .setSkipNotification(false)
            Action.SILENCED -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                builder.setSilenceCall(true).setDisallowCall(false)
            }
            Action.PASSED -> Unit
        }
        return builder.build()
    }

    private fun inContacts(number: String, cancellation: CancellationSignal): Boolean? = try {
        val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
        contentResolver.query(
            uri, arrayOf(ContactsContract.PhoneLookup._ID), null, null, null, cancellation
        )?.use { it.moveToFirst() }
    } catch (e: Exception) {
        Log.w("CallGuardService", "Contact lookup failed (${e.javaClass.simpleName})")
        null
    }
}
