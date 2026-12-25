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
 * The same engine also runs under raw `app_process` for the built-in
 * ADB path, where the situation is worse: there is no ActivityThread
 * at all (RuntimeInit never creates one for a plain class main) and
 * no Looper on the main thread (ActivityThread's constructor needs
 * one for its Handler). [createActivityThread] therefore bootstraps
 * via `ActivityThread.systemMain()` first — the system server's own
 * entry point — and ShellMain prepares the main Looper beforehand.
 *
 * Every step here is best-effort: a failure is swallowed, recorded in
 * [lastDetail], and the caller decides from the capture result
 * whether recording worked.
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi")
object ShellWorkarounds {

    /** Detail of the last bootstrap failure, for the diagnostics log. */
    @Volatile
    var lastDetail: String? = null
        private set

    private fun short(t: Throwable): String {
        val s = "${t.javaClass.simpleName}: ${t.message}"
        return s.replace('\n', ' ').take(200)
    }

    private val activityThreadClass: Class<*> by lazy {
        Class.forName("android.app.ActivityThread")
    }

    private val activityThread: Any? by lazy {
        try {
            val current = activityThreadClass.getDeclaredMethod("currentActivityThread")
            current.isAccessible = true
            current.invoke(null) ?: createActivityThread()
        } catch (t: Throwable) {
            lastDetail = "currentActivityThread: ${short(t)}"
            createActivityThread()
        }
    }

    private fun createActivityThread(): Any? {
        // First try the proper bootstrap: systemMain() creates the
        // thread AND attaches it as the system thread, which creates
        // the system Context (and the ConfigurationController). This
        // is what the system server does. A bare ActivityThread built
        // with the no-arg constructor has no system Context at all —
        // under Shizuku that did not matter (the process already had
        // a bound ActivityThread), but under raw app_process it is
        // the whole game: without a system Context the engine fails
        // with ERR_NO_CONTEXT (-1).
        try {
            val systemMain = activityThreadClass.getDeclaredMethod("systemMain")
            systemMain.isAccessible = true
            val thread = systemMain.invoke(null)
            if (thread != null) return thread
            lastDetail = "systemMain returned null"
        } catch (t: Throwable) {
            lastDetail = "systemMain: ${short(t)}"
        }
        // Fall back to a bare thread. This needs a Looper on the
        // current thread (ActivityThread's constructor creates a
        // Handler) — ShellMain prepares one before starting the
        // engine; without it this throws too.
        return try {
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
            instance
        } catch (t: Throwable) {
            lastDetail = "new ActivityThread: ${short(t)}"
            null
        }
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
        val thread = activityThread ?: return null
        // The thread's own accessor lazily creates the system Context
        // via ContextImpl.createSystemContext.
        try {
            val method = activityThreadClass.getDeclaredMethod("getSystemContext")
            method.isAccessible = true
            val ctx = method.invoke(thread) as? Context
            if (ctx != null) return ctx
            lastDetail = "getSystemContext returned null"
        } catch (t: Throwable) {
            lastDetail = "getSystemContext: ${short(t)}"
        }
        // Direct fallback: build the system Context ourselves.
        return try {
            val contextImplClass = Class.forName("android.app.ContextImpl")
            val create = contextImplClass.getDeclaredMethod(
                "createSystemContext", activityThreadClass
            )
            create.isAccessible = true
            create.invoke(null, thread) as? Context
        } catch (t: Throwable) {
            lastDetail = "createSystemContext: ${short(t)}"
            null
        }
    }

    /**
     * Pretend the process is bound as com.android.shell, so permission
     * checks that look at the bound package see the shell identity.
     */
    private fun fillAppInfo() {
        val thread = activityThread ?: return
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
                set(thread, bindData)
            }
        } catch (t: Throwable) {
            lastDetail = "fillAppInfo: ${short(t)}"
        }
    }

    /** Attach a stub Application wrapping our fake shell Context. */
    private fun fillAppContext() {
        val thread = activityThread ?: return
        try {
            val app = Instrumentation.newApplication(
                Application::class.java, FakeShellContext.get()
            )
            activityThreadClass.getDeclaredField("mInitialApplication").apply {
                isAccessible = true
                set(thread, app)
            }
        } catch (t: Throwable) {
            lastDetail = "fillAppContext: ${short(t)}"
        }
    }

    /** Android 12+ needs a ConfigurationController or audio APIs can crash. */
    private fun fillConfigurationController() {
        val thread = activityThread ?: return
        try {
            val controllerClass = Class.forName("android.app.ConfigurationController")
            val internalClass = Class.forName("android.app.ActivityThreadInternal")
            val controller = controllerClass
                .getDeclaredConstructor(internalClass).apply { isAccessible = true }
                .newInstance(thread)
            activityThreadClass.getDeclaredField("mConfigurationController").apply {
                isAccessible = true
                set(thread, controller)
            }
        } catch (t: Throwable) {
            lastDetail = "fillConfigurationController: ${short(t)}"
        }
    }
}
