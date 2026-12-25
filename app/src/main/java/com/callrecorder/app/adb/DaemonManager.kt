package com.callrecorder.app.adb

import android.content.Context
import com.callrecorder.app.Diagnostics
import com.callrecorder.app.recording.RecordingImporter
import java.io.File
import org.json.JSONObject

/**
 * The app side of the persistent recorder daemon (1.4.0).
 *
 * The daemon (see DaemonRunner, running detached in a shell
 * process) records calls while Wi-Fi is off and writes finished
 * recordings to /data/local/tmp as callrec-daemon-<startedAt>.m4a
 * with a .meta sidecar. This manager:
 *
 * - starts the daemon whenever ADB is available and the daemon
 *   is not alive (stale/missing heartbeat), and writes the
 *   recordAll config file so the daemon knows the toggle state;
 * - stops the daemon on request (writes the stop file, then a
 *   kill as a fallback if the heartbeat is still fresh);
 * - reports daemon state for the Settings page (running/not
 *   running, last heartbeat) — readable directly from the
 *   world-readable heartbeat file, without ADB;
 * - fetches finalized daemon recordings whenever ADB is
 *   available (on MainActivity resume after connect): streams
 *   each .m4a back via `cat`, validates it (MP4 ftyp + size),
 *   imports it through RecordingImporter (same encryption and
 *   list path as live captures), deletes the fetched remote
 *   files, prunes daemon files older than 7 days, and pulls the
 *   daemon log tail into Diagnostics.
 *
 * The daemon is best-effort: if the system kills it, the
 * heartbeat goes stale and the app restarts it the next time ADB
 * is available. Every method here is non-fatal — when the daemon
 * or ADB is absent the app keeps working on the live paths and
 * nothing here throws.
 */
object DaemonManager {

    const val TMP_DIR = "/data/local/tmp"
    const val HB_FILE = "$TMP_DIR/callrec-daemon.hb"
    const val LOG_FILE = "$TMP_DIR/callrec-daemon.log"
    const val LOCK_FILE = "$TMP_DIR/callrec-daemon.lock"
    const val REC_FLAG_FILE = "$TMP_DIR/callrec-daemon.rec"
    const val STOP_FILE = "$TMP_DIR/callrec-daemon.stop"
    const val CFG_FILE = "$TMP_DIR/callrec-daemon.cfg"
    const val FILE_PREFIX = "callrec-daemon-"

    /** Heartbeat older than this means the daemon is dead. */
    const val HEARTBEAT_STALE_MS = 90_000L
    private const val PRUNE_DAYS = 7
    private const val MAX_REMOTE_FILES_PER_FETCH = 20

    /**
     * Do not issue another daemon start within this window (1.4.2):
     * the heartbeat takes seconds to appear after a launch, so
     * isRunning() stays false and every resume re-issued the start
     * — 8 times in one second in the 2026-12-25 log. The
     * single-instance lock would have rejected the duplicates
     * anyway, but the log spam hid the real state.
     */
    private const val START_THROTTLE_MS = 60_000L
    @Volatile
    private var lastStartIssuedMs = 0L

    /**
     * Prune old daemon files at most once per process (1.4.2): the
     * old code logged "pruned daemon files older than 7 days" on
     * every resume after connect.
     */
    @Volatile
    private var prunedThisLaunch = false

    enum class DaemonState { RUNNING, NOT_RUNNING, UNKNOWN }

    /** Outcome of a daemon start attempt (1.4.1): the UI tells the
     *  user which one happened instead of failing silently. */
    enum class StartResult { ALREADY_RUNNING, STARTED, NO_ADB, FAILED }

    data class DaemonStatus(
        val state: DaemonState,
        /** Last heartbeat timestamp (ms), 0 when never seen. */
        val lastHeartbeatMs: Long
    )

    /** Parse "pid=.. hb=<ms> state=.." from a heartbeat file's content. */
    private fun parseHeartbeat(text: String): Long {
        val m = Regex("hb=(\\d+)").find(text) ?: return 0L
        return m.groupValues[1].toLongOrNull() ?: 0L
    }

    /**
     * Daemon status, read from the world-readable heartbeat file
     * directly (no ADB needed). UNKNOWN when the file cannot be
     * read at all (e.g. permissions) — the app treats that as
     * "not running" for start purposes, but the UI shows it as
     * unknown rather than guessing.
     */
    fun status(): DaemonStatus {
        return try {
            val f = File(HB_FILE)
            if (!f.exists()) return DaemonStatus(DaemonState.NOT_RUNNING, 0L)
            val hb = parseHeartbeat(f.readText())
            if (hb <= 0L) return DaemonStatus(DaemonState.UNKNOWN, 0L)
            val age = System.currentTimeMillis() - hb
            if (age < HEARTBEAT_STALE_MS) {
                DaemonStatus(DaemonState.RUNNING, hb)
            } else {
                DaemonStatus(DaemonState.NOT_RUNNING, hb)
            }
        } catch (_: Throwable) {
            DaemonStatus(DaemonState.UNKNOWN, 0L)
        }
    }

    fun isRunning(): Boolean = status().state == DaemonState.RUNNING

    /**
     * True when the daemon is currently recording a call: the .rec
     * flag exists AND the heartbeat is fresh. The freshness check
     * guards against a stale flag left behind by a killed daemon.
     * Used by RecordingService to stand down instead of starting a
     * live capture of the same call.
     */
    fun isDaemonRecording(): Boolean {
        return try {
            if (!File(REC_FLAG_FILE).exists()) return false
            isRunning()
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Start the daemon if it is not already alive. Called whenever
     * ADB is available (MainActivity resume after connect) and from
     * the manual start button in Settings. Best-effort: returns
     * which outcome happened, so the UI can say it plainly instead
     * of failing silently (1.4.1 — the 1.4.0 button only logged
     * "start skipped" while the user kept tapping it with Wi-Fi
     * off). The daemon itself logs whether it actually started;
     * the heartbeat proves it.
     *
     * The launch detaches the shell process: stdio is redirected
     * and the command runs in the background, so the process is
     * reparented to init and survives the ADB session ending and
     * Wi-Fi going off. The app's own APK path is used as the
     * classpath (same pattern as the live capture).
     */
    fun ensureStarted(context: Context, recordAll: Boolean): StartResult {
        if (isRunning()) return StartResult.ALREADY_RUNNING
        // Throttle (1.4.2): a start was issued recently and the
        // heartbeat has not appeared yet — do not launch another
        // daemon. The timestamp is set before issuing (to close the
        // race between concurrent resumes) and cleared again if the
        // start itself fails, so a failed start can be retried at once.
        val now = System.currentTimeMillis()
        synchronized(this) {
            if (now - lastStartIssuedMs < START_THROTTLE_MS) {
                return StartResult.ALREADY_RUNNING
            }
            lastStartIssuedMs = now
        }
        AdbConnectionManager.init(context)
        if (!AdbShellCapture.ensureConnected(context)) {
            Diagnostics.log(context, "daemon", "start skipped, no ADB connection")
            synchronized(this) { lastStartIssuedMs = 0L }
            return StartResult.NO_ADB
        }
        // The daemon reads this while ADB is up; it defaults to
        // recording when the file is absent.
        try {
            AdbShellCapture.runShellText(
                context,
                "printf 'recordAll=${if (recordAll) 1 else 0}\\n' > $CFG_FILE",
                10_000
            )
        } catch (_: Throwable) {
        }
        // Remove a stale stop file left by a previous stop.
        try {
            AdbShellCapture.runShellText(context, "rm -f $STOP_FILE", 10_000)
        } catch (_: Throwable) {
        }
        val apk = context.applicationInfo.sourceDir
        // Detach: stdio redirected and the command backgrounded, so
        // the launching shell exits at once and this process is
        // reparented to init — the same pattern the Shizuku server
        // uses to survive its ADB session. No `nohup`: the redirect
        // and backgrounding are the detach, and one less dependency
        // means one less way the launch can fail. The heartbeat file
        // proves on the next Diagnostics log whether it survived.
        val cmd = "CLASSPATH=\"$apk\" app_process /system/bin " +
            "com.callrecorder.app.shell.DaemonMain " +
            "</dev/null >>$LOG_FILE 2>&1 &"
        val out = AdbShellCapture.runShellText(context, cmd, 10_000)
        if (out == null) {
            Diagnostics.log(context, "daemon", "start failed, shell unavailable")
            synchronized(this) { lastStartIssuedMs = 0L }
            return StartResult.FAILED
        }
        Diagnostics.log(context, "daemon", "start issued (recordAll=$recordAll)")
        return StartResult.STARTED
    }

    /**
     * Stop the daemon: write the stop file (the daemon finalizes
     * any recording in progress, cleans up and exits), then, if
     * the heartbeat is still fresh after a short wait, kill the
     * daemon pid as a fallback. Never throws.
     */
    fun stopDaemon(context: Context) {
        AdbConnectionManager.init(context)
        if (!AdbShellCapture.ensureConnected(context)) {
            Diagnostics.log(context, "daemon", "stop skipped, no ADB connection")
            return
        }
        AdbShellCapture.runShellText(context, "touch $STOP_FILE", 10_000)
        Diagnostics.log(context, "daemon", "stop requested")
        // Give the daemon up to ~10 s to exit cleanly, then kill
        // by pid if the heartbeat is still fresh.
        try {
            Thread.sleep(10_000)
        } catch (_: Throwable) {
        }
        if (isRunning()) {
            val lockText = AdbShellCapture.runShellText(context, "cat $LOCK_FILE", 10_000)
            val pid = lockText?.trim()?.toLongOrNull()
            if (pid != null) {
                AdbShellCapture.runShellText(context, "kill $pid", 10_000)
                Diagnostics.log(context, "daemon", "stop fallback: killed pid=$pid")
            }
        }
    }

    /**
     * Fetch finalized daemon recordings and prune old daemon
     * files. Call whenever ADB is available (MainActivity resume
     * after connect). Runs on the caller's thread — call it from a
     * worker thread. Never throws; every step logs to Diagnostics.
     */
    fun fetchRecordings(context: Context) {
        AdbConnectionManager.init(context)
        if (!AdbShellCapture.ensureConnected(context)) return
        val listing = AdbShellCapture.runShellText(
            context,
            "ls -1 $TMP_DIR/$FILE_PREFIX*.m4a 2>/dev/null",
            15_000
        ) ?: return
        val files = listing.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (files.isEmpty()) {
            pruneOldFiles(context)
            return
        }
        var fetched = 0
        var skipped = 0
        for (remote in files.take(MAX_REMOTE_FILES_PER_FETCH)) {
            try {
                val metaText = AdbShellCapture.runShellText(
                    context, "cat $remote.meta 2>/dev/null", 10_000
                )
                val meta = try {
                    metaText?.let { JSONObject(it) }
                } catch (_: Throwable) {
                    null
                }
                if (meta == null) {
                    // No .meta means the daemon was killed mid-call
                    // or the recording is still being written.
                    skipped++
                    continue
                }
                val startedAt = meta.optLong("startedAt", 0L)
                val endedAt = meta.optLong("endedAt", 0L)
                val mode = meta.optInt("mode", 1)
                val expectedBytes = meta.optLong("bytes", -1L)
                if (startedAt <= 0L || endedAt <= startedAt) {
                    skipped++
                    continue
                }
                val size = AdbShellCapture.remoteFileSize(context, remote) ?: -1L
                if (size <= 0L) {
                    skipped++
                    continue
                }
                val local = File(context.cacheDir, "daemon-${startedAt}.m4a")
                val ok = AdbShellCapture.fetchShellFile(context, remote, local, size)
                if (!ok) {
                    skipped++
                    continue
                }
                val type = if (mode == 2) "VoIP" else "SIM"
                val durationMs = endedAt - startedAt
                val imported = RecordingImporter.importRaw(
                    context = context,
                    rawFile = local,
                    startedAt = startedAt,
                    durationMs = durationMs,
                    type = type,
                    phoneNumber = "",
                    displayName = "",
                    sourceLabel = "daemon"
                )
                if (imported) {
                    // The import consumed the local file; drop the
                    // remote copy so it is never fetched twice.
                    AdbShellCapture.runShellText(context, "rm -f $remote $remote.meta", 10_000)
                    fetched++
                } else if (local.exists()) {
                    // Import failed but the bytes are still here:
                    // hand the local file to the orphan sweep (it
                    // recovers .m4a files from the app's tmp dir on
                    // the next launch) and drop the remote copy.
                    try {
                        val orphan = File(
                            com.callrecorder.app.security.CryptoManager(context).tempDir(),
                            "daemon-$startedAt.m4a"
                        )
                        local.copyTo(orphan, overwrite = true)
                        orphan.setLastModified(startedAt)
                        local.delete()
                    } catch (_: Throwable) {
                    }
                    AdbShellCapture.runShellText(context, "rm -f $remote $remote.meta", 10_000)
                    skipped++
                } else {
                    // The local file was consumed but the import
                    // still failed; nothing left to recover.
                    AdbShellCapture.runShellText(context, "rm -f $remote $remote.meta", 10_000)
                    skipped++
                }
            } catch (_: Throwable) {
                skipped++
            }
        }
        Diagnostics.log(
            context, "daemon",
            "fetch: $fetched imported, $skipped skipped, ${files.size} files listed"
        )
        pruneOldFiles(context)
        pullDaemonLog(context)
    }

    /** Delete daemon recordings older than [PRUNE_DAYS] days. Runs at
     *  most once per process (1.4.2) — fetch runs on every resume. */
    private fun pruneOldFiles(context: Context) {
        if (prunedThisLaunch) return
        prunedThisLaunch = true
        val out = AdbShellCapture.runShellText(
            context,
            "find $TMP_DIR -maxdepth 1 -name '$FILE_PREFIX*.m4a' -mtime +$PRUNE_DAYS -delete " +
                "-o -name '$FILE_PREFIX*.meta' -mtime +$PRUNE_DAYS -delete; " +
                "echo done",
            15_000
        )
        if (out != null) {
            Diagnostics.log(context, "daemon", "pruned daemon files older than $PRUNE_DAYS days")
        }
    }

    /** Copy the daemon's own log tail into Diagnostics for the user to share. */
    private fun pullDaemonLog(context: Context) {
        val tail = AdbShellCapture.runShellText(
            context, "tail -n 40 $LOG_FILE 2>/dev/null", 15_000
        ) ?: return
        if (tail.isBlank()) return
        Diagnostics.log(context, "daemon-log", tail.trim().take(4000))
    }
}
