package com.callrecorder.app.shell

import android.content.Context
import android.media.AudioManager
import android.os.ParcelFileDescriptor
import android.os.Process
import android.telephony.TelephonyManager
import com.callrecorder.app.adb.DaemonFlags
import com.callrecorder.app.shizuku.FakeShellContext
import com.callrecorder.app.shizuku.ShellAudioEngine
import com.callrecorder.app.shizuku.ShellWorkarounds
import com.callrecorder.app.shizuku.ShizukuCapture
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import org.json.JSONObject

/**
 * The persistent recorder daemon (1.4.0).
 *
 * Runs in a shell process (UID 2000) that was detached from its
 * ADB session — see [DaemonMain] — so it keeps running after
 * Wi-Fi goes off, which is exactly when the live ADB capture
 * cannot start. It watches call state itself and records with
 * the same [ShellAudioEngine] the live path uses:
 *
 * - SIM calls: TelephonyManager call state (OFFHOOK = a call is
 *   active). If getCallState() throws (permission), it falls back
 *   to parsing `dumpsys telephony.registry` output, and if that
 *   fails too SIM detection is off (logged) while VoIP detection
 *   keeps working. RINGING alone never starts a recording, and a
 *   recording stops within ~2 s of the state leaving OFFHOOK.
 * - VoIP calls: ONLY while the app confirms a real VoIP call is
 *   active — the app's AccessibilityService refreshes the
 *   `callrec-voip-active` flag (see DaemonFlags) every ~2 s while
 *   a VoIP call screen is present, and the daemon also requires
 *   AudioManager.mode == MODE_IN_COMMUNICATION. The mode alone
 *   must never trigger a recording (1.4.2): it is also set by
 *   voice notes and messages and lingers after calls, which is why
 *   1.4.0 recorded conversations with no call present. If the
 *   flag is stale or missing, no VoIP recording happens.
 *
 * A recording goes to a seekable temp file in /data/local/tmp and
 * is finalized as callrec-daemon-<startedAt>.m4a with a .meta
 * sidecar (startedAt, endedAt, mode, bytes) when the call ends.
 * The app collects finalized files the next time ADB is
 * available. Files older than 7 days are pruned by the app on
 * fetch.
 *
 * Coordination with the live capture: the live shell
 * (ShellMain) creates /data/local/tmp/callrec-live.lock while
 * capturing. The daemon never starts a recording while that
 * file exists, checks it again right after starting the
 * engine, and yields (stops and discards its partial file) if
 * it appears mid-call — so a call is never recorded twice.
 * The same rule covers the app's own captures (mic fallback
 * included): while the app is recording it refreshes the
 * `callrec-app-recording` flag (see DaemonFlags) every ~2 s,
 * and the daemon never starts while that flag is fresh and
 * yields if it appears mid-call. The app, in turn, stands down
 * when the daemon is recording (see DaemonManager.isDaemonRecording)
 * and re-checks that before falling back to the mic, so the
 * daemon's two-sided recording wins over the mic when it is
 * already running.
 *
 * Liveness is visible without ADB: the heartbeat file and the
 * recording flag are world-readable, so the app can check them
 * directly. The daemon writes its heartbeat every ~30 s.
 *
 * The app writes /data/local/tmp/callrec-daemon.cfg
 * (recordAll=0/1) while ADB is up; the daemon reads it on every
 * poll and does not record while recordAll=0. Excluded numbers
 * cannot be honoured here — the daemon never learns the number
 * — so daemon recordings are all-calls while the toggle is on.
 * The daemon stops itself when /data/local/tmp/callrec-daemon.stop
 * has CONTENT (written by the app via a shell command, or directly
 * — the daemon pre-creates the file world-writable at startup, so
 * the app can write it even without ADB; an empty pre-created file
 * is not a stop request). See [DaemonManager.stopDaemon].
 *
 * 1.4.4 — the app could not see the daemon at all (heartbeat/.rec
 * reads can fail under SELinux), so the Settings row offered no
 * Stop and the app's "daemon is recording" check could be blind.
 * The daemon now answers through the shell instead: see
 * [DaemonManager.probeDaemon].
 *
 * If the system kills the daemon (reboot, memory pressure) the
 * heartbeat goes stale and the app restarts it the next time ADB
 * is available. A recording left half-finished by a killed
 * daemon has no .meta file, so fetch skips it and the 7-day
 * prune removes it.
 */
object DaemonRunner {

    const val TMP_DIR = "/data/local/tmp"
    const val HB_FILE = "$TMP_DIR/callrec-daemon.hb"
    const val LOG_FILE = "$TMP_DIR/callrec-daemon.log"
    const val LOCK_FILE = "$TMP_DIR/callrec-daemon.lock"
    const val LIVE_LOCK_FILE = "$TMP_DIR/callrec-live.lock"
    const val REC_FLAG_FILE = "$TMP_DIR/callrec-daemon.rec"
    const val STOP_FILE = "$TMP_DIR/callrec-daemon.stop"
    const val CFG_FILE = "$TMP_DIR/callrec-daemon.cfg"
    const val FILE_PREFIX = "callrec-daemon-"

    private const val POLL_MS = 2000L
    private const val HEARTBEAT_MS = 30_000L
    private const val HEARTBEAT_STALE_MS = 90_000L
    private const val START_RETRY_MS = 10_000L
    // Grace before starting a recording (1.4.3): do not start the
    // engine the moment a call appears. The app sets its
    // app-recording beacon at the start of a live capture attempt,
    // but the daemon's poll can land in the milliseconds before
    // that write — and starting first grabs the uplink/downlink
    // sources, so the live capture then reads silence for the whole
    // call (1.4.2: 473/473 silent blocks). Waiting until the call
    // has been continuously active for GRACE_MS lets any live
    // capture announce itself (beacon + live lock) first. A
    // daemon-only call (Wi-Fi off) therefore starts ~3 s late and
    // loses its first seconds — that beats a totally silent live
    // recording.
    private const val GRACE_MS = 3000L
    private const val MAX_LOG_BYTES = 64 * 1024L

    private val tsFormat = SimpleDateFormat("HH:mm:ss", Locale.US)

    private fun ts(): String = tsFormat.format(Date())

    /** Append one line to the daemon log (best-effort, capped). */
    @Synchronized
    fun logLine(msg: String) {
        try {
            val f = File(LOG_FILE)
            if (f.exists() && f.length() > MAX_LOG_BYTES) f.delete()
            FileOutputStreamAppend(f, "[${ts()}] $msg\n")
        } catch (_: Exception) {
        }
    }

    private fun FileOutputStreamAppend(f: File, text: String) {
        java.io.FileOutputStream(f, true).use { it.write(text.toByteArray(Charsets.UTF_8)) }
    }

    /** Make a file world-readable so the app can check it without ADB. */
    private fun worldReadable(f: File) {
        try {
            f.setReadable(true, false)
        } catch (_: Exception) {
        }
    }

    /** True when another daemon instance is alive (lock pid exists in /proc). */
    private fun anotherDaemonAlive(): Boolean {
        return try {
            val lock = File(LOCK_FILE)
            if (!lock.exists()) return false
            val pid = lock.readText().trim().toLongOrNull() ?: return false
            File("/proc/$pid").exists()
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Pids of other DaemonMain processes (excluding this one), by
     * scanning /proc cmdlines directly (1.4.5). The lock file alone
     * cannot see them: when several daemons raced past the lock
     * check at startup (8 starts in one second, 1.4.1 log), only
     * the last writer's pid ended up in the lock file and the
     * others kept running invisible — holding the audio sources
     * while the app's probe reported pid=0. A second instance must
     * never start at all.
     */
    private fun otherDaemonPids(): List<Long> {
        val self = Process.myPid().toLong()
        val out = ArrayList<Long>()
        return try {
            val proc = File("/proc")
            val entries = proc.listFiles() ?: return out
            for (e in entries) {
                val pid = e.name.toLongOrNull() ?: continue
                if (pid == self) continue
                try {
                    val text = String(File(e, "cmdline").readBytes(), Charsets.UTF_8)
                    if (text.contains("com.callrecorder.app.shell.DaemonMain")) out.add(pid)
                } catch (_: Exception) {
                }
            }
            out
        } catch (_: Exception) {
            out
        }
    }

    /** Current call state, or null when it cannot be read. */
    private fun readSimState(tm: TelephonyManager?): Int? {
        if (tm == null) return null
        return try {
            tm.callState
        } catch (_: SecurityException) {
            null
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Fallback SIM state from `dumpsys telephony.registry` when
     * TelephonyManager refuses (permission). Parses the first
     * "mCallState=N" line (0 idle, 1 ringing, 2 offhook).
     */
    private fun readSimStateDumpsys(): Int? {
        return try {
            val proc = Runtime.getRuntime().exec(arrayOf("dumpsys", "telephony.registry"))
            val out = proc.inputStream.bufferedReader().readText()
            try {
                proc.waitFor()
            } catch (_: Exception) {
            }
            val idx = out.indexOf("mCallState=")
            if (idx < 0) return null
            val digit = out.getOrNull(idx + "mCallState=".length) ?: return null
            if (!digit.isDigit()) return null
            digit.digitToInt()
        } catch (_: Exception) {
            null
        }
    }

    /** Entry point, called from Java [DaemonMain] — hence static. */
    @JvmStatic
    fun run() {
        if (anotherDaemonAlive()) {
            logLine("daemon already running, exiting")
            return
        }
        // 1.4.5: also refuse when another DaemonMain process exists
        // even without a lock file (see otherDaemonPids) — the lock
        // check alone let duplicates start.
        val others = otherDaemonPids()
        if (others.isNotEmpty()) {
            logLine("another daemon already running (pids=$others), exiting")
            return
        }
        val myPid = Process.myPid()
        try {
            File(LOCK_FILE).writeText("$myPid")
        } catch (_: Exception) {
        }
        // Pre-create the flag files world-writable and empty (1.4.2):
        // the app cannot create files in /data/local/tmp, but it can
        // write a 0666 file the daemon made. The VoIP flag is how the
        // app tells the daemon a real VoIP call is active; the
        // app-recording flag is how the app tells it not to start.
        DaemonFlags.ensureTmpFlagFile(DaemonFlags.VOIP_FLAG_NAME)
        DaemonFlags.ensureTmpFlagFile(DaemonFlags.APP_REC_FLAG_NAME)
        // Pre-create the stop file world-writable (1.4.4, no truncation):
        // the app writes the stop request directly into it even
        // without ADB. The stop signal is file CONTENT (see
        // stopRequested below), so the empty pre-created file is not
        // a stop request.
        DaemonFlags.ensureTmpFile(DaemonFlags.STOP_FLAG_NAME)
        logLine("daemon started pid=$myPid")

        // Same bootstrap as the live shell: without a system Context
        // the audio APIs and TelephonyManager cannot be reached.
        val ctx: Context? = try {
            ShellWorkarounds.apply()
            val shellContext = FakeShellContext.get()
            if (shellContext.baseContext == null) {
                logLine("daemon no system context: ${ShellWorkarounds.lastDetail}")
                cleanupOnExit()
                return
            }
            shellContext
        } catch (t: Throwable) {
            logLine("daemon bootstrap failed: ${t.javaClass.simpleName}: ${t.message}")
            cleanupOnExit()
            return
        }

        val tm = try {
            ctx?.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
        } catch (_: Exception) {
            null
        }
        val am = try {
            ctx?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        } catch (_: Exception) {
            null
        }
        if (tm == null && am == null) {
            logLine("daemon no telephony/audio service, exiting")
            cleanupOnExit()
            return
        }

        var simUnavailableLogged = false
        var dumpsysUnavailableLogged = false
        var lastHeartbeatMs = 0L
        var lastDumpsysMs = 0L
        var firstSeenCallAtMs = 0L
        var engine: ShellAudioEngine? = null
        var recMode = 0
        var recFile: File? = null
        var recPfd: ParcelFileDescriptor? = null
        var recStartedAt = 0L
        var nextRetryAtMs = 0L

        fun writeHeartbeat(state: String) {
            try {
                val f = File(HB_FILE)
                f.writeText("pid=$myPid hb=${System.currentTimeMillis()} state=$state\n")
                worldReadable(f)
            } catch (_: Exception) {
            }
            lastHeartbeatMs = System.currentTimeMillis()
        }

        fun setRecFlag(on: Boolean) {
            try {
                val f = File(REC_FLAG_FILE)
                if (on) {
                    f.writeText("pid=$myPid startedAt=$recStartedAt mode=$recMode\n")
                    worldReadable(f)
                } else {
                    f.delete()
                }
            } catch (_: Exception) {
            }
        }

        fun recordAllEnabled(): Boolean {
            return try {
                val cfg = File(CFG_FILE)
                if (!cfg.exists()) return true
                val text = cfg.readText()
                !text.contains("recordAll=0")
            } catch (_: Exception) {
                true
            }
        }

        fun liveLockPresent(): Boolean = File(LIVE_LOCK_FILE).exists()

        /** Stop requested when the stop file has CONTENT (1.4.4):
         *  the daemon pre-creates the file empty at startup so the
         *  app can write it directly without ADB — an empty file is
         *  not a stop request. */
        fun stopRequested(): Boolean = try {
            val f = File(STOP_FILE)
            f.exists() && f.length() > 0
        } catch (_: Exception) {
            false
        }

        /** Finalize the current recording (if any) and write its .meta. */
        fun finalizeRecording(discard: Boolean) {
            val eng = engine
            val file = recFile
            val pfd = recPfd
            val mode = recMode
            val started = recStartedAt
            engine = null
            recFile = null
            recPfd = null
            setRecFlag(false)
            if (eng == null || file == null) return
            val endedAt = System.currentTimeMillis()
            val bytes = try {
                eng.stop()
            } catch (_: Exception) {
                -1L
            }
            try {
                pfd?.close()
            } catch (_: Exception) {
            }
            if (discard) {
                try {
                    file.delete()
                } catch (_: Exception) {
                }
                logLine("daemon discarded partial ${file.name} (live capture took over)")
                return
            }
            try {
                val meta = JSONObject().apply {
                    put("startedAt", started)
                    put("endedAt", endedAt)
                    put("mode", mode)
                    put("bytes", bytes)
                }
                val metaFile = File("$TMP_DIR/$FILE_PREFIX$started.meta")
                metaFile.writeText(meta.toString())
                worldReadable(metaFile)
            } catch (_: Exception) {
            }
            // Transition log (1.4.2): proves in the next diagnostics
            // log that the daemon only records during real calls.
            val kind = if (mode == ShizukuCapture.MODE_VOIP) "voip" else "sim"
            logLine(
                "daemon $kind call ended duration=${endedAt - started}ms bytes=$bytes"
            )
            logLine(
                "daemon finalized ${file.name} mode=$mode " +
                    "duration=${endedAt - started}ms bytes=$bytes"
            )
        }

        /** True when the app itself is currently capturing (mic, live
         *  ADB or Shizuku): it refreshes this flag every ~2 s while
         *  recording. The daemon must not start a second recording
         *  of the same call, and yields if the flag appears mid-call. */
        fun appRecordingActive(): Boolean {
            return try {
                DaemonFlags.readFlag(DaemonFlags.APP_REC_FLAG_NAME) != null
            } catch (_: Throwable) {
                false
            }
        }

        /** Start a recording for the given mode; false when it failed.
         *  [trigger] names what proved a call is active right now
         *  (logged, so the next diagnostics log shows the trigger). */
        fun startRecording(mode: Int, now: Long, trigger: String): Boolean {
            if (liveLockPresent() || appRecordingActive()) return false
            val file = File("$TMP_DIR/$FILE_PREFIX$now.m4a")
            val eng = ShellAudioEngine()
            val pfd = try {
                ParcelFileDescriptor.open(
                    file,
                    ParcelFileDescriptor.MODE_READ_WRITE
                        or ParcelFileDescriptor.MODE_CREATE
                        or ParcelFileDescriptor.MODE_TRUNCATE
                )
            } catch (e: Exception) {
                logLine("daemon open temp failed: ${e.javaClass.simpleName}: ${e.message}")
                return false
            }
            val rc = try {
                eng.start(pfd, mode)
            } catch (t: Throwable) {
                logLine("daemon engine start threw: ${t.javaClass.simpleName}: ${t.message}")
                -99
            }
            if (rc != 0) {
                val detail = eng.stageError ?: eng.contextError
                logLine("daemon engine start failed rc=$rc ${detail ?: ""}")
                try {
                    pfd.close()
                } catch (_: Exception) {
                }
                try {
                    file.delete()
                } catch (_: Exception) {
                }
                return false
            }
            // Re-check the live lock right after starting: a live
            // capture may have begun in the milliseconds between the
            // check above and the engine start. Same for the app's
            // own capture flag.
            if (liveLockPresent() || appRecordingActive()) {
                try {
                    eng.stop()
                } catch (_: Exception) {
                }
                try {
                    pfd.close()
                } catch (_: Exception) {
                }
                try {
                    file.delete()
                } catch (_: Exception) {
                }
                logLine("daemon yielded to live capture right after start")
                return false
            }
            engine = eng
            recMode = mode
            recFile = file
            recPfd = pfd
            recStartedAt = now
            setRecFlag(true)
            val kind = if (mode == ShizukuCapture.MODE_VOIP) "voip" else "sim"
            logLine("daemon $kind call started ($trigger) file=${file.name}")
            logLine("daemon recording started mode=$mode file=${file.name}")
            return true
        }

        writeHeartbeat("idle")
        while (true) {
            try {
                if (stopRequested()) {
                    logLine("daemon stop file seen, exiting")
                    finalizeRecording(discard = false)
                    cleanupOnExit()
                    return
                }
                val now = System.currentTimeMillis()
                if (now - lastHeartbeatMs >= HEARTBEAT_MS) {
                    writeHeartbeat(if (engine != null) "recording" else "idle")
                }

                if (!recordAllEnabled()) {
                    // Recording is off: finalize anything running and
                    // wait. The toggle is written by the app while ADB
                    // is up; the daemon only reads it.
                    if (engine != null) finalizeRecording(discard = false)
                    Thread.sleep(POLL_MS)
                    continue
                }

                // --- call state ---
                // SIM (strict): OFFHOOK only. RINGING never starts a
                // recording, and the recording stops within ~2 s of
                // the state leaving OFFHOOK. When TelephonyManager
                // is unavailable the dumpsys fallback is polled every
                // 2 s while recording (so the stop stays prompt) and
                // every 10 s while idle; the old 30 s cadence could
                // have kept recording 30 s past the end of a call.
                var simState = readSimState(tm)
                if (simState == null) {
                    if (!simUnavailableLogged) {
                        logLine("daemon TelephonyManager.getCallState unavailable, trying dumpsys fallback")
                        simUnavailableLogged = true
                    }
                    val dumpsysIntervalMs = if (engine != null) POLL_MS else 10_000L
                    if (now - lastDumpsysMs >= dumpsysIntervalMs) {
                        lastDumpsysMs = now
                        simState = readSimStateDumpsys()
                        if (simState == null && !dumpsysUnavailableLogged) {
                            logLine("daemon dumpsys fallback unavailable, SIM detection off")
                            dumpsysUnavailableLogged = true
                        }
                    }
                }
                val simActive = simState == TelephonyManager.CALL_STATE_OFFHOOK
                // VoIP (1.4.2): the app's AccessibilityService refreshes
                // the flag every ~2 s while a real VoIP call screen is
                // present. The flag alone is not enough — the audio
                // mode must also be IN_COMMUNICATION — and the mode
                // alone is never enough: voice notes and messages set
                // it too, and it lingers after calls.
                val voipFlag = try {
                    DaemonFlags.readFlag(DaemonFlags.VOIP_FLAG_NAME)
                } catch (_: Throwable) {
                    null
                }
                val voipActive = !simActive && voipFlag != null && try {
                    am?.mode == AudioManager.MODE_IN_COMMUNICATION
                } catch (_: Exception) {
                    false
                }

                if (engine != null) {
                    // Yield to a live capture that started after us,
                    // or to the app's own capture (mic fallback): the
                    // app has the call, so our partial file is discarded.
                    if (liveLockPresent() || appRecordingActive()) {
                        finalizeRecording(discard = true)
                        Thread.sleep(POLL_MS)
                        continue
                    }
                    val stillActive = if (recMode == ShizukuCapture.MODE_SIM) simActive else voipActive
                    if (!stillActive) {
                        finalizeRecording(discard = false)
                    }
                } else if (now >= nextRetryAtMs) {
                    if (simActive || voipActive) {
                        // Grace (1.4.3): only start once the call
                        // has been continuously active for GRACE_MS
                        // and the lock/beacon are still absent — see
                        // the GRACE_MS comment above. Reset when the
                        // call ends so the next call waits its own
                        // grace.
                        if (firstSeenCallAtMs == 0L) firstSeenCallAtMs = now
                        if (now - firstSeenCallAtMs >= GRACE_MS) {
                            if (simActive) {
                                if (!startRecording(ShizukuCapture.MODE_SIM, now, "sim-offhook")) {
                                    nextRetryAtMs = now + START_RETRY_MS
                                }
                            } else if (voipActive) {
                                val voipApp = voipFlag?.app ?: "?"
                                if (!startRecording(ShizukuCapture.MODE_VOIP, now, "voip-flag app=$voipApp")) {
                                    nextRetryAtMs = now + START_RETRY_MS
                                }
                            }
                        }
                    } else {
                        firstSeenCallAtMs = 0L
                    }
                }
                Thread.sleep(POLL_MS)
            } catch (t: Throwable) {
                // Never let the daemon loop die on a transient error:
                // log it and keep watching. A fatal bootstrap failure
                // already exits above; this is the steady-state guard.
                try {
                    logLine("daemon loop error: ${t.javaClass.simpleName}: ${t.message}")
                } catch (_: Exception) {
                }
                try {
                    Thread.sleep(POLL_MS)
                } catch (_: InterruptedException) {
                    return
                }
            }
        }
    }

    /** Remove the daemon's own files (not recordings) on exit. */
    private fun cleanupOnExit() {
        try {
            File(LOCK_FILE).delete()
        } catch (_: Exception) {
        }
        try {
            File(HB_FILE).delete()
        } catch (_: Exception) {
        }
        try {
            File(REC_FLAG_FILE).delete()
        } catch (_: Exception) {
        }
        try {
            File(STOP_FILE).delete()
        } catch (_: Exception) {
        }
    }
}
