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
 * - stops the daemon on request (stop file, then a kill by pid
 *   as a fallback if the process is still alive) and VERIFIES it
 *   is gone — the old stop only wrote the file and hoped;
 * - reports daemon state for the Settings page (running/not
 *   running, last heartbeat) — readable directly from the
 *   world-readable heartbeat file, without ADB.
 *
 * 1.4.4 — the file-based state turned out to be blind: the app
 * reads the heartbeat/.rec files directly, but those reads can
 * fail under SELinux, so the app reported alive=false minutes
 * after a successful start (2026-12-25 23:31 log) and the
 * Settings row then offered no Stop at all (it only believes
 * RUNNING). [probeDaemon] asks the shell itself whether the
 * daemon process is alive (pid from the lock file, /proc +
 * cmdline check) — the shell can always read its own files, so
 * the probe is the ground truth whenever ADB is connected. The
 * status row and the stop action use it; the cheap file read is
 * only the fallback when ADB is down.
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
    enum class StartResult { ALREADY_RUNNING, STARTED, NO_ADB, FAILED, DISABLED }

    /** Outcome of a daemon stop attempt (1.4.4). STOP_REQUESTED
     *  means the stop file was written but the process could not be
     *  verified gone (no ADB to ask the shell) — the daemon sees
     *  the file within ~2 s and exits on its own. */
    enum class StopResult { STOPPED, STOP_REQUESTED, NO_ADB, FAILED }

    /** Ground truth about the daemon process, from the shell (1.4.4). */
    data class DaemonProbe(
        val processAlive: Boolean,
        val pid: Long,
        val recording: Boolean,
        /** Last heartbeat timestamp (ms), 0 when unreadable. */
        val heartbeatMs: Long,
        /** Every DaemonMain process found by the /proc scan (1.4.5):
         *  the lock-file pid alone can miss a stale daemon, so the
         *  probe reports all of them. */
        val daemonPids: List<Long> = emptyList()
    )

    // The user can stop the daemon from Settings (1.4.4): a stop
    // must stick, so the auto-start on every ADB connect must not
    // undo it right away. The Start button sets this back to true.
    private const val PREFS_DAEMON = "call_recorder_daemon"
    private const val KEY_DAEMON_ENABLED = "daemon_enabled"

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_DAEMON, Context.MODE_PRIVATE)
            .getBoolean(KEY_DAEMON_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_DAEMON, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_DAEMON_ENABLED, enabled).apply()
    }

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
     * Ground truth about the daemon process, asked of the shell
     * itself (1.4.4). The file-based status() above reads the
     * heartbeat/.rec files directly from the app process — but
     * those reads can fail under SELinux, so the app can report
     * alive=false while a daemon is running and holding the audio
     * sources (the 2026-12-25 23:31 log: start issued with
     * connectTls ok, yet alive=false at live start, and the live
     * recording came out silent). The shell (UID 2000) can always
     * read its own files and /proc, so one shell command settles
     * it: the pid from the lock file, whether /proc/<pid> exists
     * AND its cmdline is our DaemonMain (so a recycled pid is
     * never mistaken for the daemon), whether the .rec flag
     * exists, and the heartbeat content. Null when ADB is not
     * connected — the status check below is a cheap flag read,
     * so a probe never triggers a connect attempt.
     */
    fun probeDaemon(context: Context): DaemonProbe? {
        return try {
            if (AdbShellCapture.status(context) != AdbShellCapture.STATUS_CONNECTED) return null
            // 1.4.5: the lock-file pid is NOT the whole truth. A
            // daemon started by an earlier version — or a second
            // instance from the 8-in-one-second starts of 1.4.1 —
            // can be alive while its pid is not in the lock file,
            // so the old probe reported pid=0 while a daemon held
            // the audio sources. Scan /proc for EVERY process whose
            // cmdline is our DaemonMain. The [M] trick keeps grep
            // from matching its own argv (and the probe shell's own
            // cmdline, which contains this command text): the
            // pattern matches "DaemonMain" but the literal text in
            // the command is "Daemon[M]ain". $$ / $PPID are excluded
            // too, so the probe shell itself is never reported.
            val out = AdbShellCapture.runShellText(
                context,
                "pids=$(for d in /proc/[0-9]*; do pid=\${d#/proc/}; " +
                    "if [ \"\$pid\" = \"\$\$\" ] || [ \"\$pid\" = \"\$PPID\" ]; then continue; fi; " +
                    "if grep -q 'com.callrecorder.app.shell.Daemon[M]ain' \$d/cmdline 2>/dev/null; then echo -n \"\$pid \"; fi; done); " +
                    "lockpid=$(cat $LOCK_FILE 2>/dev/null); alive=0; " +
                    "if [ -n \"\$lockpid\" ] && [ -d /proc/\$lockpid ] && grep -q 'com.callrecorder.app.shell.Daemon[M]ain' /proc/\$lockpid/cmdline 2>/dev/null; then alive=1; fi; " +
                    "if [ -n \"\$pids\" ]; then alive=1; fi; " +
                    "rec=0; [ -f $REC_FLAG_FILE ] && rec=1; " +
                    "hb=$(cat $HB_FILE 2>/dev/null); " +
                    "echo \"daemon-probe alive=\$alive lockpid=\$lockpid rec=\$rec hb=\$hb pids=\$pids\"",
                15_000
            ) ?: return null
            val alive = Regex("alive=(\\d)").find(out)?.groupValues?.get(1) == "1"
            val pid = Regex("lockpid=(\\d+)").find(out)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            val rec = Regex("rec=(\\d)").find(out)?.groupValues?.get(1) == "1"
            val hb = Regex("hb=(\\d+)").find(out)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            val pidsText = Regex("pids=([0-9 ]*)").find(out)?.groupValues?.get(1) ?: ""
            val pids = pidsText.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
                .mapNotNull { it.toLongOrNull() }
            DaemonProbe(alive, pid, rec, hb, pids)
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Daemon status, preferring the shell probe when ADB is
     * connected (1.4.4) and falling back to the heartbeat file
     * read when it is not. The process being alive is the ground
     * truth; the heartbeat timestamp comes from the shell-read
     * file, so the "last seen" time is real even when the app
     * cannot read the file directly.
     */
    fun refreshStatus(context: Context): DaemonStatus {
        return try {
            val probe = probeDaemon(context)
            if (probe != null) {
                if (probe.processAlive) DaemonStatus(DaemonState.RUNNING, probe.heartbeatMs)
                else DaemonStatus(DaemonState.NOT_RUNNING, probe.heartbeatMs)
            } else {
                status()
            }
        } catch (_: Throwable) {
            status()
        }
    }

    /**
     * True when the daemon is currently recording a call. Prefers
     * the shell probe when ADB is connected (1.4.4) — the old
     * file-only check below can be blind when the app cannot read
     * the daemon's .rec flag, and a blind "false" at call start
     * let the app start a live capture on top of a daemon that was
     * already holding the sources. Falls back to the file check
     * when there is no ADB connection to ask.
     */
    fun isDaemonRecording(context: Context? = null): Boolean {
        if (context != null) {
            try {
                val probe = probeDaemon(context)
                if (probe != null) return probe.processAlive && probe.recording
            } catch (_: Throwable) {
            }
        }
        return isDaemonRecordingFile()
    }

    /** File-only recording check (see [isDaemonRecording]): the .rec
     *  flag exists AND the heartbeat is fresh. The freshness check
     *  guards against a stale flag left behind by a killed daemon.
     *  Used by RecordingService to stand down instead of starting a
     *  live capture of the same call. */
    private fun isDaemonRecordingFile(): Boolean {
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
    fun ensureStarted(context: Context, recordAll: Boolean, force: Boolean = false): StartResult {
        // The user stopped the daemon from Settings (1.4.4): do not
        // auto-start it again on the next ADB connect. The Start
        // button re-enables it first.
        if (!isEnabled(context)) return StartResult.DISABLED
        if (isRunning()) return StartResult.ALREADY_RUNNING
        // Throttle (1.4.2): a start was issued recently and the
        // heartbeat has not appeared yet — do not launch another
        // daemon. The timestamp is set before issuing (to close the
        // race between concurrent resumes) and cleared again if the
        // start itself fails, so a failed start can be retried at once.
        // A MANUAL Start (force=true, the Settings button) bypasses
        // the throttle (1.4.5): the user pressed the button, so the
        // daemon must actually start. The old code returned
        // ALREADY_RUNNING here without launching anything, so after
        // a Stop the Start button did nothing for up to 60 s and
        // looked dead (2026-12-26 report).
        val now = System.currentTimeMillis()
        if (!force) {
            synchronized(this) {
                if (now - lastStartIssuedMs < START_THROTTLE_MS) {
                    return StartResult.ALREADY_RUNNING
                }
                lastStartIssuedMs = now
            }
        } else {
            synchronized(this) { lastStartIssuedMs = now }
        }
        AdbConnectionManager.init(context)
        if (!AdbShellCapture.ensureConnected(context)) {
            Diagnostics.log(context, "daemon", "start skipped, no ADB connection")
            synchronized(this) { lastStartIssuedMs = 0L }
            return StartResult.NO_ADB
        }
        // Authoritative alive check (1.4.5): the file-based
        // isRunning() above can be blind under SELinux, and the
        // lock-file pid can miss an orphan daemon — ask the shell
        // for every DaemonMain process before launching another.
        // A duplicate daemon would hold the audio sources and
        // silence the live capture.
        try {
            val probe = probeDaemon(context)
            if (probe != null && probe.processAlive) {
                Diagnostics.log(context, "daemon", "start skipped, daemon already running (pids=${probe.daemonPids})")
                return StartResult.ALREADY_RUNNING
            }
        } catch (_: Throwable) {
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
     * Stop the daemon and VERIFY it is gone (1.4.4). The old stop
     * only wrote the stop file, slept a fixed 10 s, and ran its
     * kill fallback only when the (possibly blind) heartbeat read
     * still said RUNNING — so with an unreadable heartbeat the
     * kill never ran and nothing proved the process was gone,
     * while the Settings row offered no Stop at all because it
     * only believed RUNNING.
     *
     * With ADB: ask the shell for the truth first; write the stop
     * file (the daemon finalizes any recording in progress and
     * exits); poll the probe for the process to die; if it is
     * still alive, kill by pid — re-checking the cmdline first so
     * a recycled pid is never killed — and poll again; report
     * whether the process is actually gone.
     *
     * Without ADB: the daemon pre-creates its stop file
     * world-writable at startup, so the app can write the stop
     * request directly (content, not just existence — see
     * DaemonRunner). The daemon polls it every 2 s and exits;
     * verification then happens on the next status refresh, when
     * the heartbeat goes stale.
     */
    fun stopDaemon(context: Context): StopResult {
        // No ADB: direct stop-file write (see above). The file only
        // exists when a daemon created it at startup; without it
        // there is no channel to the daemon at all.
        if (AdbShellCapture.status(context) != AdbShellCapture.STATUS_CONNECTED) {
            return try {
                val f = File(STOP_FILE)
                if (!f.exists()) {
                    Diagnostics.log(context, "daemon", "stop skipped, no ADB connection and no stop file")
                    return StopResult.NO_ADB
                }
                f.writeText("stop\n")
                Diagnostics.log(context, "daemon", "stop file written directly (no ADB to verify)")
                StopResult.STOP_REQUESTED
            } catch (_: Throwable) {
                Diagnostics.log(context, "daemon", "stop skipped, no ADB connection")
                StopResult.NO_ADB
            }
        }
        val before = probeDaemon(context)
        if (before != null && !before.processAlive) {
            // Nothing running — clear a stale stop file so the next
            // start is not blocked by it, and report stopped.
            AdbShellCapture.runShellText(context, "rm -f $STOP_FILE", 10_000)
            Diagnostics.log(context, "daemon", "stop: no daemon process running")
            return StopResult.STOPPED
        }
        AdbShellCapture.runShellText(context, "printf 'stop\\n' > $STOP_FILE", 10_000)
        Diagnostics.log(context, "daemon", "stop requested via shell")
        // Poll for the process to die (stop file + finalize, ~2 s cadence).
        var i = 0
        while (i < 8) {
            try {
                Thread.sleep(1000)
            } catch (_: Throwable) {
            }
            val p = probeDaemon(context) ?: break
            if (!p.processAlive) {
                Diagnostics.log(context, "daemon", "stop verified: process gone")
                return StopResult.STOPPED
            }
            i++
        }
        // Still alive: kill EVERY DaemonMain process (1.4.5) — not
        // just the lock-file pid. A stale daemon from an earlier
        // version (or a second instance from the 8-in-one-second
        // starts) can be alive while its pid is not in the lock
        // file, so killing only the lock pid left it holding the
        // audio sources. Each pid is re-checked by cmdline before
        // the kill, so a recycled pid is never killed. Then poll again.
        val pids = probeDaemon(context)?.daemonPids.orEmpty()
        if (pids.isNotEmpty()) {
            val pidList = pids.joinToString(" ")
            AdbShellCapture.runShellText(
                context,
                "for p in $pidList; do if [ -d /proc/\$p ] && grep -q 'com.callrecorder.app.shell.Daemon[M]ain' /proc/\$p/cmdline 2>/dev/null; then kill \$p; fi; done; echo killed",
                10_000
            )
            Diagnostics.log(context, "daemon", "stop fallback: killed ${pids.size} daemon process(es) pids=$pidList")
            var j = 0
            while (j < 5) {
                try {
                    Thread.sleep(1000)
                } catch (_: Throwable) {
                }
                val p = probeDaemon(context)
                if (p != null && !p.processAlive) {
                    Diagnostics.log(context, "daemon", "stop verified after kill: process gone")
                    return StopResult.STOPPED
                }
                j++
            }
        }
        val after = probeDaemon(context)
        if (after == null) {
            Diagnostics.log(context, "daemon", "stop requested but unverified (ADB lost)")
            return StopResult.STOP_REQUESTED
        }
        if (!after.processAlive) {
            Diagnostics.log(context, "daemon", "stop verified: process gone")
            return StopResult.STOPPED
        }
        Diagnostics.log(context, "daemon", "stop FAILED: daemon still alive pids=${after.daemonPids} lockpid=${after.pid}")
        return StopResult.FAILED
    }

    /**
     * Kill daemon processes whose pid is NOT the lock-file pid
     * (1.4.5): orphans from earlier versions (before the verified
     * stop existed) or second instances from the 8-in-one-second
     * starts. The legitimate daemon — the one whose pid is in the
     * lock file — is left alone. When there is no lock file at all
     * (lockpid=0), every DaemonMain process is an orphan: a running
     * daemon always writes its lock file at startup. Runs on app
     * start when ADB is available (MainActivity resume after
     * connect) and before a manual Start, so a stale daemon can
     * never survive into the next call and hold the audio sources
     * while the probe reports pid=0. Returns how many were killed.
     */
    fun killOrphanDaemons(context: Context): Int {
        return try {
            if (AdbShellCapture.status(context) != AdbShellCapture.STATUS_CONNECTED) return 0
            val probe = probeDaemon(context) ?: return 0
            val orphans = probe.daemonPids.filter { it != probe.pid }
            if (orphans.isEmpty()) return 0
            val pidList = orphans.joinToString(" ")
            AdbShellCapture.runShellText(
                context,
                "for p in $pidList; do if [ -d /proc/\$p ] && grep -q 'com.callrecorder.app.shell.Daemon[M]ain' /proc/\$p/cmdline 2>/dev/null; then kill \$p; fi; done; echo killed",
                10_000
            )
            val after = probeDaemon(context)
            val remaining = after?.daemonPids.orEmpty().filter { it != probe.pid }
            val killed = orphans.size - remaining.size
            Diagnostics.log(context, "daemon", "killed $killed orphan daemon process(es) (pids=$pidList, remaining=${remaining.size}, lockpid=${probe.pid})")
            killed
        } catch (_: Throwable) {
            0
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
