package com.callrecorder.app

import android.content.Context
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Records uncaught crashes into the diagnostics log (1.4.1).
 *
 * 1.4.0 added a crash the diagnostics log never showed: every new
 * code path was wrapped in `catch (_: Exception)`, so an exception
 * was always logged — but a `java.lang.Error` (out of memory, stack
 * overflow, a missing class) is not an Exception, and an uncaught
 * exception on a worker thread (e.g. the recording start/stop
 * threads) never reached the log either. The next crash therefore
 * arrives with no stack trace at all, and the cause cannot be named.
 *
 * This handler is installed once per process (from MainActivity and
 * from RecordingService — the service can start while the activity
 * never ran). On any uncaught throwable, on any thread, it appends
 * the timestamp, thread name and the full stack trace to the same
 * diagnostics.txt the user shares from Settings, then chains to the
 * previous default handler, so the system still shows the crash
 * dialog and the process still dies — crashes are recorded, never
 * swallowed.
 */
object CrashHandler {

    private val installed = AtomicBoolean(false)

    @Volatile
    private var appContext: Context? = null

    fun install(context: Context) {
        appContext = context.applicationContext
        if (!installed.compareAndSet(false, true)) return
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                writeCrash(thread, throwable)
            } catch (_: Throwable) {
            }
            if (previous != null) {
                previous.uncaughtException(thread, throwable)
            } else {
                // No previous handler (should not happen — the runtime
                // installs one): end the process the way it would.
                try {
                    android.os.Process.killProcess(android.os.Process.myPid())
                } catch (_: Throwable) {
                }
                System.exit(10)
            }
        }
    }

    private fun writeCrash(thread: Thread, t: Throwable) {
        val ctx = appContext ?: return
        try {
            val dir = File(ctx.cacheDir, "shared").apply { mkdirs() }
            val f = File(dir, "diagnostics.txt")
            if (f.exists() && f.length() > 200 * 1024L) f.writeText("")
            val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
            val sw = StringWriter()
            t.printStackTrace(PrintWriter(sw))
            f.appendText(
                "[$ts] CRASH on thread ${thread.name}: " +
                    "${t.javaClass.name}: ${t.message}\n$sw\n"
            )
        } catch (_: Throwable) {
        }
    }
}
