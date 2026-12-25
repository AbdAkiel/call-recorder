package com.callrecorder.app.voip

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.callrecorder.app.Diagnostics
import com.callrecorder.app.adb.DaemonFlags
import com.callrecorder.app.recording.RecordingService
import com.callrecorder.app.security.LockManager

/**
 * VoIP calls (WhatsApp / Telegram / Messenger / Instagram / Duo / Skype /
 * Viber / IMO / Snapchat): these apps expose no recording API, so the only
 * practical route is to detect their in-call screen and record via the
 * microphone + speaker (VOICE_COMMUNICATION in RecordingService).
 *
 * Detection: a window from a known VoIP package whose visible text contains
 * a call keyword ("Calling", "Ongoing call", "End call", "مكالمة", …).
 * Opening a normal chat does NOT match, so it does not start recording.
 * When the call screen disappears, recording stops.
 *
 * Honest limitation (also in the README): quality depends on the device
 * and on speaker volume, and it is lower than a direct SIM-call recording.
 */
class VoipAccessibilityService : AccessibilityService() {

    private val voipApps = mapOf(
        "com.whatsapp" to "WhatsApp",
        "org.telegram.messenger" to "Telegram",
        "org.telegram.messenger.web" to "Telegram",
        "com.facebook.orca" to "Messenger",
        "com.facebook.katana" to "Facebook",
        "com.instagram.android" to "Instagram",
        "com.google.android.apps.tachyon" to "Google Meet",
        "com.skype.raider" to "Skype",
        "com.viber.voip" to "Viber",
        "com.snapchat.android" to "Snapchat",
        "imo.android.imoim" to "IMO"
    )

    private val callKeywords = listOf(
        "calling", "ongoing call", "end call", "on call", "in call",
        "voice call", "video call", "مكالمة", "جارٍ الاتصال", "إنهاء المكالمة"
    )

    private var activeApp: String? = null
    private var lastSeenCallScreen = 0L
    private var lastScanAt = 0L
    private val lock by lazy { LockManager(this) }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        // Never let event handling crash the app: any failure here used to
        // kill the whole process (and lose the recording) mid-call.
        try {
            handleEvent(event)
        } catch (e: Exception) {
            Diagnostics.log(this, "voip", "event FAILED ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun handleEvent(event: AccessibilityEvent) {
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            event.eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        ) return
        // WhatsApp fires content-changed events constantly; scanning the
        // whole window tree on each one can stall the main thread.
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            val now = System.currentTimeMillis()
            if (now - lastScanAt < 500) return
            lastScanAt = now
        }

        val pkg = event.packageName?.toString() ?: return
        val appName = voipApps[pkg] ?: run {
            // Left the VoIP app while recording a VoIP call -> stop.
            if (activeApp != null && RecordingService.isRecording &&
                RecordingService.currentType != "SIM"
            ) {
                RecordingService.stop(this)
                activeApp = null
                // The call screen is gone: the daemon must stop
                // recording too (its VoIP trigger is this flag).
                DaemonFlags.clearVoipFlag(this)
            }
            return
        }

        if (!lock.recordAll) {
            // Recording turned off mid-call: clear the flag so the
            // daemon stops too; the daemon also reads recordAll=0.
            if (activeApp != null) {
                activeApp = null
                DaemonFlags.clearVoipFlag(this)
            }
            return
        }

        val root = rootInActiveWindow
        val inCall = root != null && nodeContainsCallKeyword(root)
        val now = System.currentTimeMillis()

        if (inCall) {
            lastSeenCallScreen = now
            // The daemon's VoIP trigger (1.4.2): it records a VoIP
            // call only while this flag is fresh. Refresh it on every
            // call-screen sighting (throttled to 2 s inside).
            DaemonFlags.refreshVoipFlag(this, appName)
            if (!RecordingService.isRecording) {
                activeApp = appName
                Diagnostics.log(this, "voip", "call screen detected: $appName, starting")
                RecordingService.start(this, null, appName, "$appName call")
            }
        } else if (activeApp != null && RecordingService.isRecording &&
            RecordingService.currentType != "SIM" && now - lastSeenCallScreen > 3000
        ) {
            // Call screen gone for >3s -> call ended.
            RecordingService.stop(this)
            activeApp = null
            DaemonFlags.clearVoipFlag(this)
        }
    }

    private fun nodeContainsCallKeyword(node: AccessibilityNodeInfo): Boolean {
        val text = StringBuilder()
        collectText(node, text, 0)
        val lower = text.toString().lowercase()
        return callKeywords.any { lower.contains(it) }
    }

    private fun collectText(node: AccessibilityNodeInfo, out: StringBuilder, depth: Int) {
        if (depth > 12) return
        node.text?.let { out.append(it).append(' ') }
        node.contentDescription?.let { out.append(it).append(' ') }
        for (i in 0 until node.childCount) {
            try {
                node.getChild(i)?.let { collectText(it, out, depth + 1) }
            } catch (_: Exception) {
                // Recycled node: skip it instead of crashing.
            }
        }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        // The service is going away: the daemon must not keep
        // recording on a stale flag (it expires in 5 s anyway).
        try {
            DaemonFlags.clearVoipFlag(this)
        } catch (_: Throwable) {
        }
        super.onDestroy()
    }
}
