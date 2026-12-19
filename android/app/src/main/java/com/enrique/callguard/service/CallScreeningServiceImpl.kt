package com.enrique.callguard.service

import android.net.Uri
import android.os.Build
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

        val number = callDetails.handle?.schemeSpecificPart.orEmpty()
        val verification = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            callDetails.callerNumberVerificationStatus
        } else {
            Connection.VERIFICATION_STATUS_NOT_VERIFIED
        }

        // Telecom may unbind as soon as we respond. Let this call finish its local audit.
        CoroutineScope(Dispatchers.Main.immediate).launch {
            screenAndAudit(
                number = number,
                verificationStatus = verification,
                startedAt = startedAt,
                elapsedRealtime = SystemClock::elapsedRealtime,
                evaluate = {
                    withContext(Dispatchers.IO) {
                        decide(
                            enabled = repository.isScreeningEnabled.value,
                            blockFailed = repository.blockVerifiedSpam.value,
                            verificationFailed = verification == Connection.VERIFICATION_STATUS_FAILED,
                            aggressive = repository.aggressiveMode.value,
                            silenceUnknowns = repository.silenceUnknowns.value,
                            canSilence = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q,
                            blacklisted = { repository.isBlacklisted(number) },
                            contact = { inContacts(number) }
                        )
                    }
                },
                respond = { respondToCall(callDetails, responseFor(it)) },
                persist = { withContext(Dispatchers.IO) { repository.addCallLog(it) } },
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

    private fun inContacts(number: String): Boolean? = try {
        val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
        contentResolver.query(uri, arrayOf(ContactsContract.PhoneLookup._ID), null, null, null)
            ?.use { it.moveToFirst() }
    } catch (e: Exception) {
        Log.w("CallGuardService", "Contact lookup failed (${e.javaClass.simpleName})")
        null
    }
}
