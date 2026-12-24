package com.callrecorder.app.shizuku

import android.annotation.SuppressLint
import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import android.os.Process
import androidx.annotation.Keep
import androidx.annotation.RequiresApi

/**
 * A Context that identifies the caller as com.android.shell (UID 2000).
 *
 * AudioRecord and AudioPolicy check the calling identity when they are
 * created. The shell process runs our code, but without this wrapper
 * the framework sees our app's UID (the UID the APK is installed
 * under) and the permission checks fail with "createRecord uid 2000
 * tried to pass itself off as <app uid>". Presenting the shell
 * identity makes the checks pass, which is the whole point of
 * running in the shell process.
 *
 * Only the identity methods are overridden; everything else delegates
 * to the framework's system Context.
 */
@SuppressLint("PrivateApi")
@Keep
class FakeShellContext private constructor() :
    ContextWrapper(ShellWorkarounds.getSystemContext()) {

    companion object {
        /** The standard Android shell package name. */
        const val PACKAGE_NAME = "com.android.shell"

        private val instance: FakeShellContext by lazy { FakeShellContext() }

        fun get(): FakeShellContext = instance
    }

    override fun getPackageName(): String = PACKAGE_NAME

    override fun getOpPackageName(): String = PACKAGE_NAME

    /**
     * Android 12+ needs an AttributionSource for AudioRecord.Builder.
     * Identify as the shell UID, not the app UID.
     */
    @RequiresApi(Build.VERSION_CODES.S)
    override fun getAttributionSource(): AttributionSource {
        return AttributionSource.Builder(Process.SHELL_UID)
            .setPackageName(PACKAGE_NAME)
            .build()
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    @Suppress("unused")
    override fun getDeviceId(): Int = Context.DEVICE_ID_DEFAULT

    override fun getApplicationContext(): Context = this

    override fun createPackageContext(packageName: String, flags: Int): Context = this
}
