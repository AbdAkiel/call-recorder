package com.callrecorder.app.shizuku

import android.content.Context
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.Process
import androidx.annotation.Keep
import com.callrecorder.app.IShellCapture

/**
 * The UserService that runs inside the Shizuku shell process
 * (UID 2000).
 *
 * Shizuku starts this class in a process owned by the shell user, so
 * the audio capture in [ShellAudioEngine] runs with the shell's
 * permissions — CAPTURE_AUDIO_OUTPUT (VOICE_UPLINK / VOICE_DOWNLINK)
 * and CAPTURE_VOICE_COMMUNICATION_OUTPUT (playback capture) — which
 * no sideloaded app can hold for itself.
 *
 * The constructor dance: Shizuku 13+ instantiates the service with a
 * Context constructor when one exists, otherwise the no-arg one.
 * The no-arg constructor is what AIDL-generated code needs to exist.
 *
 * Every method clears the calling identity first: without it the
 * framework sees our app's UID on the Binder call and the permission
 * checks fail with "createRecord uid 2000 tried to pass itself off
 * as <app uid>".
 *
 * destroy() is the Shizuku UserService destroy transaction. Its code
 * is 16777114 in AIDL (16777115 is the Java constant in the Shizuku
 * library). Shizuku calls it when the service must die; the contract
 * is to exit the process immediately, because on Android 14+ the
 * system kills a UserService process instead of destroying it cleanly.
 */
@Keep
class ShellCaptureService : IShellCapture.Stub {

    private val engine = ShellAudioEngine()

    @Suppress("unused")
    constructor() : super()

    @Suppress("unused")
    constructor(context: Context) : super()

    override fun startCapture(outputFile: ParcelFileDescriptor, mode: Int): Int {
        val token = clearIdentity()
        try {
            return engine.start(outputFile, mode)
        } finally {
            restoreIdentity(token)
        }
    }

    override fun stopCapture(): Long {
        val token = clearIdentity()
        try {
            return engine.stop()
        } finally {
            restoreIdentity(token)
        }
    }

    override fun getState(): Int {
        val token = clearIdentity()
        try {
            return engine.state
        } finally {
            restoreIdentity(token)
        }
    }

    override fun getStatus(): String {
        val token = clearIdentity()
        try {
            return engine.statusLine()
        } finally {
            restoreIdentity(token)
        }
    }

    override fun destroy() {
        Process.killProcess(Process.myPid())
        System.exit(0)
    }

    private fun clearIdentity(): Long {
        val token = android.os.Binder.clearCallingIdentity()
        // Also clear the work source: without it some permission checks
        // still attribute the call to our app's UID. API 31+ only.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                android.os.Binder.clearCallingWorkSource()
            } catch (_: Exception) {
            }
        }
        return token
    }

    private fun restoreIdentity(token: Long) {
        try {
            android.os.Binder.restoreCallingIdentity(token)
        } catch (_: Exception) {
        }
    }
}
