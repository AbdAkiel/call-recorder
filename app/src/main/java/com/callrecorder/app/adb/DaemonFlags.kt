package com.callrecorder.app.adb

import android.content.Context
import java.io.File

/**
 * The flag-file bridge between the app and the persistent daemon
 * (1.4.2). The daemon cannot see the app's memory, and the app
 * cannot write to /data/local/tmp (shell-owned), so the two sides
 * talk through tiny timestamped files:
 *
 * - `callrec-voip-active`: the app's AccessibilityService refreshes
 *   it every ~2 s while a real VoIP call screen is present (with the
 *   app name), and clears it when the call screen goes away. The
 *   daemon records a VoIP call ONLY while this flag is fresh
 *   (< 5 s) AND AudioManager.mode is MODE_IN_COMMUNICATION. The
 *   mode alone never triggers a recording any more: it is also set
 *   by voice notes and messages and lingers after calls, which is
 *   why 1.4.0 recorded conversations with no call present.
 * - `callrec-app-recording`: while the app itself is capturing (any
 *   path — live ADB, Shizuku or mic fallback) a beacon thread
 *   refreshes it every ~2 s. The daemon never starts a recording
 *   while it is fresh, and yields (discards its partial file) if it
 *   appears mid-call — so a call is never recorded twice. It goes
 *   stale 5 s after the app stops (or the process dies), so a dead
 *   app can never block the daemon for long.
 *
 * Each flag is written to two locations: the app's external files
 * dir (always writable by the app, readable by the shell user) and
 * /data/local/tmp (which the daemon pre-creates world-writable at
 * startup, since the app cannot create files there). The daemon
 * reads both and takes the freshest timestamp. Every method here
 * is best-effort and never throws.
 */
object DaemonFlags {

    const val PACKAGE_NAME = "com.callrecorder.app"
    const val VOIP_FLAG_NAME = "callrec-voip-active"
    const val APP_REC_FLAG_NAME = "callrec-app-recording"
    const val STOP_FLAG_NAME = "callrec-daemon.stop"
    const val TMP_DIR = "/data/local/tmp"
    const val VOIP_FLAG_TMP = "$TMP_DIR/$VOIP_FLAG_NAME"
    const val APP_REC_FLAG_TMP = "$TMP_DIR/$APP_REC_FLAG_NAME"

    /** A flag older than this is dead, whatever it says. */
    const val FLAG_FRESH_MS = 5_000L

    private const val VOIP_REFRESH_MS = 2_000L
    private const val BEACON_INTERVAL_MS = 2_000L

    /** Where the daemon looks for the app's external files dir. */
    private val extRoots = listOf(
        "/sdcard/Android/data/$PACKAGE_NAME/files",
        "/storage/emulated/0/Android/data/$PACKAGE_NAME/files"
    )

    data class FlagReading(val app: String?, val timestampMs: Long)

    // ---- app side: write ----

    private fun externalFlagFile(context: Context?, name: String): File? {
        return try {
            val dir = context?.getExternalFilesDir(null) ?: return null
            File(dir, name)
        } catch (_: Throwable) {
            null
        }
    }

    /** Write [content] to every location the daemon reads. */
    fun writeFlag(context: Context?, name: String, content: String) {
        try {
            externalFlagFile(context, name)?.writeText(content)
        } catch (_: Throwable) {
        }
        try {
            File("$TMP_DIR/$name").writeText(content)
        } catch (_: Throwable) {
            // Direct write failed: the app cannot CREATE files in
            // /data/local/tmp (the directory is not writable by the
            // app UID), so the flag only exists when the daemon
            // pre-created it world-writable at its startup. When
            // ADB is already connected, write it through the shell
            // instead — the shell owns the directory, so this always
            // lands. The status check below is a cheap flag read,
            // so a flag write never triggers a connect attempt
            // (the beacon runs every 2 s — a connect attempt there
            // would spam the log and stall the thread).
            try {
                if (context != null &&
                    AdbShellCapture.status(context) == AdbShellCapture.STATUS_CONNECTED
                ) {
                    val escaped = content.replace("'", "'\\''")
                    AdbShellCapture.runShellText(
                        context,
                        "printf '%s' '$escaped' > $TMP_DIR/$name; chmod 666 $TMP_DIR/$name",
                        10_000
                    )
                }
            } catch (_: Throwable) {
            }
        }
    }

    /** Clear the flag: delete the external copy, empty the tmp copy
     *  (the app cannot delete files in /data/local/tmp, but it can
     *  truncate a world-writable one). */
    fun clearFlag(context: Context?, name: String) {
        try {
            externalFlagFile(context, name)?.delete()
        } catch (_: Throwable) {
        }
        try {
            val f = File("$TMP_DIR/$name")
            if (f.exists()) f.writeText("")
        } catch (_: Throwable) {
        }
    }

    @Volatile
    private var lastVoipWriteMs = 0L

    /** Refresh the VoIP flag while a call screen is present. Throttled
     *  to one write per 2 s — the accessibility service fires far
     *  more often than that. */
    fun refreshVoipFlag(context: Context, appName: String) {
        val now = System.currentTimeMillis()
        if (now - lastVoipWriteMs < VOIP_REFRESH_MS) return
        lastVoipWriteMs = now
        writeFlag(context, VOIP_FLAG_NAME, "app=$appName\nts=$now\n")
    }

    fun clearVoipFlag(context: Context) = clearFlag(context, VOIP_FLAG_NAME)

    // ---- app side: "the app is recording" beacon ----

    @Volatile
    private var beaconRunning = false

    /** Refresh the app-recording flag every 2 s while [isActive]
     *  holds, then clear it. Only one beacon runs at a time. */
    fun startAppRecordingBeacon(context: Context, isActive: () -> Boolean) {
        synchronized(this) {
            if (beaconRunning) return
            beaconRunning = true
        }
        Thread({
            try {
                while (isActive()) {
                    writeFlag(
                        context, APP_REC_FLAG_NAME,
                        "ts=${System.currentTimeMillis()}\n"
                    )
                    Thread.sleep(BEACON_INTERVAL_MS)
                }
            } catch (_: Throwable) {
            } finally {
                synchronized(this) { beaconRunning = false }
                clearFlag(context, APP_REC_FLAG_NAME)
            }
        }, "app-rec-beacon").start()
    }

    fun clearAppRecordingFlag(context: Context) = clearFlag(context, APP_REC_FLAG_NAME)

    // ---- daemon side: read ----

    /** The freshest reading of [name] across all locations, or null
     *  when nothing is fresh. Lines are "k=v" with a ts=<ms> line;
     *  a torn or empty read is treated as "no flag". */
    fun readFlag(name: String, maxAgeMs: Long = FLAG_FRESH_MS): FlagReading? {
        val candidates = ArrayList<File>()
        candidates += File("$TMP_DIR/$name")
        for (root in extRoots) candidates += File("$root/$name")
        var best: FlagReading? = null
        val now = System.currentTimeMillis()
        for (f in candidates) {
            try {
                if (!f.exists()) continue
                val text = f.readText()
                var app: String? = null
                var ts = 0L
                for (line in text.lines()) {
                    val l = line.trim()
                    if (l.startsWith("app=")) app = l.removePrefix("app=").trim()
                    if (l.startsWith("ts=")) ts = l.removePrefix("ts=").trim().toLongOrNull() ?: 0L
                }
                if (ts <= 0L || now - ts > maxAgeMs) continue
                if (best == null || ts > best.timestampMs) best = FlagReading(app, ts)
            } catch (_: Throwable) {
            }
        }
        return best
    }

    /** Create the /data/local/tmp flag file world-writable and empty
     *  (the daemon runs as shell and owns the directory; the app
     *  cannot create files there, but it can write a 0666 file).
     *  Called by the daemon at startup. A timestamp left from a
     *  previous run is truncated so it can never read as a live call. */
    fun ensureTmpFlagFile(name: String) {
        try {
            val f = File("$TMP_DIR/$name")
            if (!f.exists()) f.createNewFile()
            f.setReadable(true, false)
            f.setWritable(true, false)
            if (f.length() > 0) f.writeText("")
        } catch (_: Throwable) {
        }
    }

    /** Create a /data/local/tmp file world-writable WITHOUT
     *  truncating it (1.4.4): the daemon pre-creates its stop file
     *  this way at startup, so the app can write a stop request
     *  directly without ADB. The stop signal is file CONTENT (see
     *  DaemonRunner.stopRequested), so an empty pre-created file is
     *  not a stop request — truncating here would cancel a stop
     *  request written just before the daemon started. */
    fun ensureTmpFile(name: String) {
        try {
            val f = File("$TMP_DIR/$name")
            if (!f.exists()) f.createNewFile()
            f.setReadable(true, false)
            f.setWritable(true, false)
        } catch (_: Throwable) {
        }
    }
}
