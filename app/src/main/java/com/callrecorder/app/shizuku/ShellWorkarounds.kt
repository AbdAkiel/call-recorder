package com.callrecorder.app.shizuku

import android.annotation.SuppressLint
import android.app.Application
import android.app.Instrumentation
import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build

/**
 * Makes the Shizuku shell process look like a valid application process
 * to the Android framework.
 *
 * The UserService process is not a normal app process: it has no bound
 * application, no initial Application object and no configuration
 * controller. System audio APIs (AudioRecord, AudioPolicy) query those
 * and crash or refuse to work without them. The fix, pioneered by
 * scrcpy's server and used by every Shizuku call recorder, is to build
 * the missing pieces by reflection and to present the process as
 * com.android.shell (UID 2000) instead of our app's UID.
 *
 * Every step here is best-effort: a failure is swallowed, and the
 * caller decides from the capture result whether recording worked.
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi")
object ShellWorkarounds {

    private val activityThreadClass: Class<*> by lazy {
        Class.forName("android.app.ActivityThread")
    }

    private val activityThread: Any by lazy {
        try {
            val current = activityThreadClass.getDeclaredMethod("currentActivityThread")
            current.isAccessible = true
            current.invoke(null) ?: createActivityThread()
        } catch (_: Throwable) {
            createActivityThread()
        }
    }

    private fun createActivityThread(): Any {
        val constructor = activityThreadClass.getDeclaredConstructor()
        constructor.isAccessible = true
        val instance = constructor.newInstance()
        try {
            activityThreadClass.getDeclaredField("sCurrentActivityThread").apply {
                isAccessible = true
                set(null, instance)
            }
        } catch (_: Throwable) {
        }
        try {
            activityThreadClass.getDeclaredField("mSystemThread").apply {
                isAccessible = true
                setBoolean(instance, true)
            }
        } catch (_: Throwable) {
        }
        return instance
    }

    /** Run all workarounds once, before any audio API is touched. */
    fun apply() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            fillConfigurationController()
        }
        if (!Build.BRAND.equals("ONYX", ignoreCase = true)) {
            fillAppInfo()
        }
        fillAppContext()
    }

    /** The framework's global system Context, or null if reflection failed. */
    fun getSystemContext(): Context? {
        return try {
            val method = activityThreadClass.getDeclaredMethod("getSystemContext")
            method.isAccessible = true
            method.invoke(activityThread) as? Context
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Pretend the process is bound as com.android.shell, so permission
     * checks that look at the bound package see the shell identity.
     */
    private fun fillAppInfo() {
        try {
            val bindDataClass = Class.forName("android.app.ActivityThread\$AppBindData")
            val bindData = bindDataClass.getDeclaredConstructor().apply {
                isAccessible = true
            }.newInstance()
            val appInfo = ApplicationInfo().apply {
                packageName = FakeShellContext.PACKAGE_NAME
            }
            bindDataClass.getDeclaredField("appInfo").apply {
                isAccessible = true
                set(bindData, appInfo)
            }
            activityThreadClass.getDeclaredField("mBoundApplication").apply {
                isAccessible = true
                set(activityThread, bindData)
            }
        } catch (_: Throwable) {
        }
    }

    /** Attach a stub Application wrapping our fake shell Context. */
    private fun fillAppContext() {
        try {
            val app = Instrumentation.newApplication(
                Application::class.java, FakeShellContext.get()
            )
            activityThreadClass.getDeclaredField("mInitialApplication").apply {
                isAccessible = true
                set(activityThread, app)
            }
        } catch (_: Throwable) {
        }
    }

    /** Android 12+ needs a ConfigurationController or audio APIs can crash. */
    private fun fillConfigurationController() {
        try {
            val controllerClass = Class.forName("android.app.ConfigurationController")
            val internalClass = Class.forName("android.app.ActivityThreadInternal")
            val controller = controllerClass
                .getDeclaredConstructor(internalClass).apply { isAccessible = true }
                .newInstance(activityThread)
            activityThreadClass.getDeclaredField("mConfigurationController").apply {
                isAccessible = true
                set(activityThread, controller)
            }
        } catch (_: Throwable) {
        }
    }
}
