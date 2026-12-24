package com.callrecorder.app.recording

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.ContactsContract
import android.telephony.TelephonyManager
import com.callrecorder.app.security.LockManager

/**
 * SIM calls: PHONE_STATE (RINGING / OFFHOOK / IDLE) + NEW_OUTGOING_CALL.
 * OFFHOOK = call answered / dialled -> start. IDLE = call ended -> stop.
 * Missed / rejected calls never reach OFFHOOK, so nothing is recorded.
 */
class CallReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val lock = LockManager(context)
        if (!lock.recordAll) return

        when (intent.action) {
            Intent.ACTION_NEW_OUTGOING_CALL -> {
                val number = intent.getStringExtra(Intent.EXTRA_PHONE_NUMBER)
                if (!lock.isExcluded(number)) {
                    pendingNumber = number
                }
            }
            TelephonyManager.ACTION_PHONE_STATE_CHANGED -> {
                val state = intent.getStringExtra(TelephonyManager.EXTRA_STATE)
                val number = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)
                    ?: pendingNumber
                when (state) {
                    TelephonyManager.EXTRA_STATE_OFFHOOK -> {
                        if (RecordingService.isRecording) return
                        if (lock.isExcluded(number)) return
                        val display = lookupName(context, number) ?: (number ?: "Unknown")
                        RecordingService.start(context, number, "SIM", display)
                    }
                    TelephonyManager.EXTRA_STATE_IDLE -> {
                        // Only stop if the active recording is a SIM call.
                        if (RecordingService.isRecording && RecordingService.currentType == "SIM") {
                            RecordingService.stop(context)
                        }
                        pendingNumber = null
                    }
                    TelephonyManager.EXTRA_STATE_RINGING -> {
                        pendingNumber = number
                    }
                }
            }
            Intent.ACTION_BOOT_COMPLETED -> {
                // Nothing to restart here: recording is event-driven.
                // Auto-delete of old recordings runs on next app open.
            }
        }
    }

    private fun lookupName(context: Context, number: String?): String? {
        if (number.isNullOrBlank()) return null
        return try {
            val uri = ContactsContract.PhoneLookup.CONTENT_FILTER_URI
                .buildUpon().appendPath(number).build()
            context.contentResolver.query(
                uri, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
                null, null, null
            )?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        @Volatile private var pendingNumber: String? = null
    }
}
