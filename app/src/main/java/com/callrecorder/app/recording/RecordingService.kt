package com.callrecorder.app.recording

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.Intent
import android.media.AudioManager
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.callrecorder.app.Diagnostics
import com.callrecorder.app.CrashHandler
import com.callrecorder.app.R
import com.callrecorder.app.adb.AdbShellCapture
import com.callrecorder.app.adb.DaemonFlags
import com.callrecorder.app.adb.DaemonManager
import com.callrecorder.app.security.CryptoManager
import com.callrecorder.app.shizuku.ShizukuCapture
import java.io.File
import java.util.UUID

/**
 * Foreground service that does the actual recording.
 *
 * Three capture paths, in order:
 *  1. Built-in ADB (two-sided, no external app): the app pairs once
 *     with its own wireless debugging and runs the capture in the ADB
 *     shell process (UID 2000) via its in-app ADB client — the same
 *     engine as Shizuku, launched with app_process. See
 *     [AdbShellCapture].
 *  2. Shizuku (two-sided): the audio is captured in the ADB shell process
 *     (UID 2000), which holds CAPTURE_AUDIO_OUTPUT /
 *     CAPTURE_VOICE_COMMUNICATION_OUTPUT — the only way to hear the other
 *     party on this phone. SIM = uplink + downlink stereo, VoIP =
 *     microphone + playback capture. See [ShizukuCapture].
 *  3. Mic fallback (one-sided): the MediaRecorder source loop below.
 *     Android blocks VOICE_CALL on many modern Samsung / Xiaomi devices,
 *     so we fall back gracefully. The order depends on the call type,
 *     because the fallbacks behave differently: VOICE_COMMUNICATION
 *     applies acoustic echo cancellation, which deliberately removes the
 *     loudspeaker's output (the other party) from the mic stream — so
 *     speakerphone can never work with it. MIC has no echo cancellation,
 *     so with speakerphone on it hears the other party through the
 *     speaker. Other recorder apps on this phone DO capture both sides,
 *     so as a diagnostic experiment SIM calls also try the hidden
 *     framework sources VOICE_DOWNLINK (3, the other party) and
 *     VOICE_UPLINK (2, the owner's voice) — not in the public SDK, used
 *     here as raw ints. Hence:
 *   SIM calls:  VOICE_CALL → VOICE_DOWNLINK → VOICE_UPLINK → MIC
 *                 → VOICE_COMMUNICATION
 *   VoIP calls: VOICE_CALL → VOICE_COMMUNICATION → MIC (VoIP is tuned
 *                 for VOICE_COMMUNICATION, and speakerphone is not the
 *                 way those calls are normally heard)
 *
 * No beep and no announcement is played (per owner instruction).
 * The service shows only a minimal silent foreground notification to the
 * OWNER of the phone, as Android requires for foreground services.
 */
class RecordingService : Service() {

    companion object {
        const val ACTION_START = "com.callrecorder.app.START"
        const val ACTION_STOP = "com.callrecorder.app.STOP"
        const val EXTRA_NUMBER = "number"
        const val EXTRA_TYPE = "type"
        const val EXTRA_DISPLAY = "display"

        private const val CHANNEL_ID = "recording_service"
        private const val NOTIF_ID = 1001

        // Hidden MediaRecorder audio sources (framework constants, not in
        // the public SDK): VOICE_UPLINK = 2, VOICE_DOWNLINK = 3.
        private const val VOICE_UPLINK = 2
        private const val VOICE_DOWNLINK = 3

        @Volatile var isRecording = false
            private set
        @Volatile var currentNumber: String? = null
            private set
        @Volatile var currentType: String? = null
            private set

        // Direct reference to the running service (same process). Stopping
        // through it needs no system call at all, so it can never throw the
        // "Not allowed to start service" crash that killed the app when a
        // call ended while the app was in the background.
        @Volatile private var instance: RecordingService? = null

        fun start(context: Context, number: String?, type: String, display: String?) {
            // Already running in this process: hand the new call over directly.
            val running = instance
            if (running != null && !isRecording && !running.startPending) {
                running.number = number
                running.type = type
                running.display = display ?: (number ?: type)
                // Guarded (1.4.1): startRecording() calls
                // startForeground(), which can throw when the service
                // is (re)started from the background — an uncaught
                // throw here crashed the app on the receiver's main
                // thread at the start of a call.
                try {
                    running.startRecording()
                } catch (t: Throwable) {
                    Diagnostics.log(context, "start", "FAILED ${t.javaClass.simpleName}: ${t.message}")
                }
                return
            }
            val intent = Intent(context, RecordingService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_NUMBER, number)
                putExtra(EXTRA_TYPE, type)
                putExtra(EXTRA_DISPLAY, display)
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (e: Exception) {
                // Android 12+ can refuse a foreground-service start from the
                // background. Never let that crash the caller (e.g. the VoIP
                // accessibility service): log it so it can be diagnosed.
                Diagnostics.log(context, "start", "FAILED ${e.javaClass.simpleName}: ${e.message}")
            }
        }

        fun stop(context: Context) {
            // Direct stop first: no system call, no background restriction.
            val running = instance
            if (running != null) {
                running.stopRecording()
                return
            }
            try {
                context.startForegroundService(
                    Intent(context, RecordingService::class.java).apply {
                        action = ACTION_STOP
                    }
                )
            } catch (e: Exception) {
                Diagnostics.log(context, "stop", "FAILED ${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    private var recorder: MediaRecorder? = null
    private var rawFile: File? = null
    private var startedAt = 0L
    private var number: String? = null
    private var type = "SIM"
    private var display = ""
    // Audio source that won the start loop (0 = none yet). Kept so the
    // diagnostics log can name the exact source for every recording.
    private var audioSource = 0
    // True when the winning source is a mic fallback (VOICE_CALL blocked):
    // only the microphone is captured, so the other side is heard only
    // over speakerphone.
    private var micFallback = false
    // True when the shell (Shizuku) capture won the start: both sides are
    // recorded, and stop() must finalize through Shizuku, not MediaRecorder.
    private var shizukuCapture = false

    // Same, for the built-in ADB capture (no external app). See above.
    private var adbCapture = false
    // Capture mode name for the diagnostics log ("shizuku-sim",
    // "shizuku-voip" or "mic").
    private var captureMode = "mic"
    // The start runs on a worker thread (the Shizuku bind can take a few
    // seconds). startPending is true from the moment startRecording() is
    // called until the capture has actually started; stopRequested is set
    // when a stop arrives in that window, so the start thread finalizes
    // the (very short) recording instead of losing it.
    @Volatile var startPending = false
        private set
    @Volatile private var stopRequested = false

    /** What was used to capture this recording, for the diagnostics log. */
    private fun captureLabel(): String =
        if (adbCapture || shizukuCapture) captureMode
        else "${sourceName(audioSource)} ($audioSource)"

    private fun sourceName(source: Int): String = when (source) {
        MediaRecorder.AudioSource.VOICE_CALL -> "VOICE_CALL"
        VOICE_DOWNLINK -> "VOICE_DOWNLINK"
        VOICE_UPLINK -> "VOICE_UPLINK"
        MediaRecorder.AudioSource.VOICE_COMMUNICATION -> "VOICE_COMMUNICATION"
        MediaRecorder.AudioSource.MIC -> "MIC"
        else -> "UNKNOWN"
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        CrashHandler.install(this)
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            when (intent?.action) {
                ACTION_START -> {
                    if (isRecording || startPending) return START_STICKY
                    number = intent.getStringExtra(EXTRA_NUMBER)
                    type = intent.getStringExtra(EXTRA_TYPE) ?: "SIM"
                    display = intent.getStringExtra(EXTRA_DISPLAY) ?: (number ?: type)
                    startRecording()
                }
                ACTION_STOP -> stopRecording()
            }
        } catch (t: Throwable) {
            // A foreground-service start can be refused (e.g. wrong service
            // type, background restrictions). Log it and stop instead of
            // crashing the whole app mid-call.
            Diagnostics.log(this, "service", "onStartCommand FAILED ${t.javaClass.simpleName}: ${t.message}")
            try { stopSelf() } catch (_: Exception) {}
        }
        return START_STICKY
    }

    /**
     * Promote the service to the foreground. Explicit microphone
     * type first — the manifest used to declare
     * "microphone|phoneCall", but the phoneCall type is reserved
     * for the default dialer app, so startForeground() threw for
     * us and crashed the app on every call.
     *
     * (1.4.6) The microphone type also throws SecurityException
     * when the service is (re)started while the app is
     * backgrounded: RECORD_AUDIO is a while-in-use permission, so
     * its app-op is not active then (log 2026-12-26 02:38:45) —
     * and that call's recording was lost. The capture itself runs
     * in the shell (UID 2000), so the app's foreground type does
     * not affect the audio: fall back to the dataSync type
     * (declared in the manifest alongside microphone) and keep
     * recording. A typeless startForeground is the last resort.
     * Nothing here throws to the caller.
     */
    private fun startForegroundSafe() {
        createChannel()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                startForeground(
                    NOTIF_ID, buildNotification(),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                )
                return
            } catch (t: Throwable) {
                Diagnostics.log(
                    this, "start",
                    "fgs microphone type denied (${t.javaClass.simpleName}), " +
                        "using dataSync type (recordAudioGranted=${isRecordAudioGranted()})"
                )
                try {
                    startForeground(
                        NOTIF_ID, buildNotification(),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                    )
                    return
                } catch (t2: Throwable) {
                    Diagnostics.log(
                        this, "start",
                        "fgs dataSync fallback failed (${t2.javaClass.simpleName}: ${t2.message}), trying typeless foreground"
                    )
                }
            }
        }
        try {
            startForeground(NOTIF_ID, buildNotification())
        } catch (t: Throwable) {
            Diagnostics.log(
                this, "start",
                "fgs typeless fallback failed (${t.javaClass.simpleName}: ${t.message})"
            )
        }
    }

    private fun isRecordAudioGranted(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    /** AudioRecordingConfiguration.getClientPackageName() is @hide — it
     *  exists in AOSP but not in the public SDK stubs (compileSdk 34),
     *  so it is read by reflection. AOSP only fills it in for callers
     *  holding MODIFY_AUDIO_ROUTING (signature|privileged — a
     *  sideloaded app cannot hold it), so it comes back "" and is
     *  logged as "?" then; the session id is the fallback identifier
     *  (public API, always present). Never throws. */
    private fun clientPackageName(c: AudioRecordingConfiguration): String {
        return try {
            val m = AudioRecordingConfiguration::class.java.getMethod("getClientPackageName")
            (m.invoke(c) as? String)?.takeIf { it.isNotEmpty() } ?: "?"
        } catch (_: Throwable) {
            "?"
        }
    }

    /** Active recording configurations (API 29+), formatted for the
     *  diagnostics log: package + audio source per config, or
     *  "none". Needs MODIFY_AUDIO_SETTINGS (declared) to see other
     *  apps' configs. Never throws. */
    private fun activeRecordingConfigsLine(context: Context): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return "n/a (api<29)"
        return try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                ?: return "n/a (no AudioManager)"
            val configs = am.activeRecordingConfigurations
            if (configs.isEmpty()) return "none"
            "n=${configs.size} " + configs.joinToString(" ") { c ->
                "[pkg=${clientPackageName(c)} src=${sourceName(c.clientAudioSource)} silenced=${c.isClientSilenced} session=${c.clientAudioSessionId}]"
            }
        } catch (t: Throwable) {
            "error ${t.javaClass.simpleName}: ${t.message}"
        }
    }

    private fun startRecording() {
        startForegroundSafe()
        startedAt = System.currentTimeMillis()
        rawFile = File(CryptoManager(this).tempDir(), UUID.randomUUID().toString() + ".m4a")
        startPending = true
        stopRequested = false
        // Tell the daemon the app is about to capture (1.4.3): the
        // beacon used to start only in finishStart(), after the live
        // shell was fully up — the daemon polls every 2 s and saw
        // OFFHOOK with no lock and no beacon during the seconds the
        // shell takes to launch, started its own engine and grabbed
        // the uplink/downlink sources, so the live capture read
        // silence for the whole call (1.4.2 log: 473/473 silent
        // blocks on both channels, leftOk/rightOk true). Starting
        // the beacon here closes that window: the daemon sees it
        // before its next poll. The lambda covers the whole attempt
        // (startPending until finishStart, then isRecording).
        try {
            DaemonFlags.startAppRecordingBeacon(this) { isRecording || startPending }
        } catch (t: Throwable) {
            Diagnostics.log(this, "start", "beacon FAILED ${t.javaClass.simpleName}: ${t.message}")
        }
        // The Shizuku bind can take a few seconds and the shell capture
        // start up to ~3 s. Never block the caller (CallReceiver / the
        // VoIP service, both on the main thread) on it — an ANR there
        // would kill the recording before it starts.
        Thread({ startRecordingInBackground() }, "rec-start").start()
    }

    /**
     * Tries the shell captures first (built-in ADB, then Shizuku —
     * both two-sided); falls back to the mic-side MediaRecorder loop
     * when neither is available or the shell capture fails. Runs on a
     * worker thread.
     */
    private fun startRecordingInBackground() {
        val raw = rawFile ?: run { startPending = false; stopSelf(); return }
        // 0) Daemon (1.4.0): if the persistent daemon is already
        // recording this call (it started while Wi-Fi was off), stand
        // down — the daemon's file is fetched later. This is the
        // app-side half of the no-double-recording rule; the daemon
        // also yields to a live capture via the live lock, so a call
        // is never recorded twice from either side.
        if (DaemonManager.isDaemonRecording(this)) {
            Diagnostics.log(this, "start", "daemon is recording this call, standing down")
            try {
                raw.delete()
            } catch (_: Exception) {
            }
            startPending = false
            stopSelf()
            return
        }
        // Diagnostic (1.4.3, extended 1.4.4): whether the daemon was
        // holding audio when this live capture started — the 1.4.2
        // silent calls were the daemon's engine grabbing the sources
        // first. The file-based rec/alive can be blind (the app may
        // not be able to read the daemon's heartbeat/.rec files), so
        // the probe asks the shell for the truth whenever ADB is
        // connected; "n/a" means there was no ADB connection to ask.
        try {
            val probe = DaemonManager.probeDaemon(this)
            val rec = probe?.let { it.processAlive && it.recording }
                ?: DaemonManager.isDaemonRecording()
            val alive = probe?.let { it.processAlive } ?: DaemonManager.isRunning()
            val probeText = probe?.let {
                "alive=${it.processAlive} pid=${it.pid} rec=${it.recording} " +
                    "hbAgeMs=${if (it.heartbeatMs > 0) System.currentTimeMillis() - it.heartbeatMs else -1}"
            } ?: "n/a"
            Diagnostics.log(
                this, "start",
                "daemon state at live start: rec=$rec alive=$alive probe=$probeText"
            )
        } catch (_: Throwable) {
        }
        // Diagnostic (1.4.6): who else is recording RIGHT NOW, before
        // our shell opens its records. 1.3.7 is silent on this phone
        // too, so the holder is in the device state, not our code —
        // Samsung's built-in recorder is the prime suspect. The app
        // holds MODIFY_AUDIO_SETTINGS, so this returns every app's
        // configs, not just our own. appMicOpen proves the app
        // itself holds no recorder at this point (the mic fallback
        // only runs after both shell paths fail).
        try {
            Diagnostics.log(
                this, "start",
                "active rec configs at live start: ${activeRecordingConfigsLine(this)} (appMicOpen=${recorder != null})"
            )
        } catch (_: Throwable) {
        }
        // 1) Built-in ADB (two-sided, no external app): try only when
        // the user paired it; anything that throws falls through to
        // Shizuku, so a broken ADB attempt can never kill recording.
        val mode = if (type == "SIM") ShizukuCapture.MODE_SIM else ShizukuCapture.MODE_VOIP
        try {
            when (val result = AdbShellCapture.start(this, raw, mode)) {
                is AdbShellCapture.StartResult.Ok -> {
                    adbCapture = true
                    captureMode = AdbShellCapture.modeName(result.mode)
                    Diagnostics.log(this, "start", "recording $type call, source $captureMode (two-sided, built-in ADB)")
                    AdbShellCapture.shellRecConfigs()?.let {
                        Diagnostics.log(this, "start", "shell active rec configs: $it")
                    }
                    // Diagnostic (1.4.7): the shell's source probe —
                    // which audio source, if any, still carries call
                    // audio on this phone, and which plan the engine
                    // selected. Null when the shell printed none.
                    AdbShellCapture.shellSourceProbe()?.let {
                        Diagnostics.log(this, "start", it)
                    }
                    AdbShellCapture.shellCaptureSource()?.let {
                        Diagnostics.log(this, "start", it)
                    }
                    finishStart()
                    return
                }
                is AdbShellCapture.StartResult.Failed -> {
                    Diagnostics.log(
                        this, "start",
                        "adb ${AdbShellCapture.modeName(mode)} failed (${result.errorCode}): ${result.detail} — trying Shizuku"
                    )
                }
            }
        } catch (t: Throwable) {
            Diagnostics.log(
                this, "start",
                "adb ${AdbShellCapture.modeName(mode)} threw (${t.javaClass.simpleName}: ${t.message}) — trying Shizuku"
            )
        }
        // 2) Shizuku (two-sided) — only when the shell service is reachable.
        // Also guarded: a throwing Shizuku attempt must never kill the
        // mic fallback below (this was the 1.2.0 silent-file bug).
        try {
            when (val result = ShizukuCapture.start(raw, mode)) {
                is ShizukuCapture.StartResult.Ok -> {
                    shizukuCapture = true
                    captureMode = ShizukuCapture.modeName(result.mode)
                    Diagnostics.log(this, "start", "recording $type call, source $captureMode (two-sided)")
                    finishStart()
                    return
                }
                is ShizukuCapture.StartResult.Failed -> {
                    Diagnostics.log(
                        this, "start",
                        "shizuku ${ShizukuCapture.modeName(mode)} failed (${result.errorCode}): ${result.detail} — falling back to mic"
                    )
                }
            }
        } catch (t: Throwable) {
            Diagnostics.log(
                this, "start",
                "shizuku ${ShizukuCapture.modeName(mode)} threw (${t.javaClass.simpleName}: ${t.message}) — falling back to mic"
            )
        }
        // 2b) Re-check the daemon before the mic fallback (1.4.2): the
        // ADB attempt above takes seconds when Wi-Fi is off, and the
        // daemon polls call state every 2 s — it has usually started
        // the (two-sided) recording by now. Starting the mic as well
        // would record the same call twice. If the daemon did not
        // start, the mic is still the only option and we take it.
        if (DaemonManager.isDaemonRecording(this)) {
            Diagnostics.log(this, "start", "daemon is recording this call, standing down")
            try {
                raw.delete()
            } catch (_: Exception) {
            }
            startPending = false
            stopSelf()
            return
        }
        // 3) Mic fallback: try sources in order until one starts without
        // throwing. SIM calls try the hidden VOICE_DOWNLINK / VOICE_UPLINK
        // sources first (after VOICE_CALL): other recorder apps capture
        // both sides on this phone, and these are the sources they
        // classically use. This build only proves which side each one
        // captures — a recording may contain only one side. MIC stays
        // before VOICE_COMMUNICATION (echo cancellation strips the
        // speaker from it); VoIP keeps VOICE_COMMUNICATION second.
        val sources = if (type == "SIM") {
            listOf(
                MediaRecorder.AudioSource.VOICE_CALL,
                VOICE_DOWNLINK,
                VOICE_UPLINK,
                MediaRecorder.AudioSource.MIC,
                MediaRecorder.AudioSource.VOICE_COMMUNICATION
            )
        } else {
            listOf(
                MediaRecorder.AudioSource.VOICE_CALL,
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                MediaRecorder.AudioSource.MIC
            )
        }
        var started = false
        for (source in sources) {
            var rec: MediaRecorder? = null
            try {
                rec = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    MediaRecorder(this)
                } else {
                    @Suppress("DEPRECATION") MediaRecorder()
                }
                rec.setAudioSource(source)
                rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                rec.setAudioEncodingBitRate(128_000)
                rec.setAudioSamplingRate(44100)
                rec.setOutputFile(raw.absolutePath)
                rec.prepare()
                rec.start()
                recorder = rec
                audioSource = source
                started = true
                break
            } catch (e: Exception) {
                // Release the recorder that just failed, not the (null) field.
                try { rec?.release() } catch (_: Exception) {}
                Diagnostics.log(this, "start", "source $source failed: ${e.javaClass.simpleName}")
            }
        }
        if (!started) {
            Diagnostics.log(this, "start", "FAILED all audio sources for $type call")
            startPending = false
            stopSelf()
            return
        }
        Diagnostics.log(this, "start", "recording $type call, source ${sourceName(audioSource)} ($audioSource)")
        // Mic fallback (VOICE_CALL blocked): remind the owner during the
        // call that speakerphone is what lets the other side be heard.
        if (audioSource != MediaRecorder.AudioSource.VOICE_CALL) {
            micFallback = true
            updateNotification()
        }
        finishStart()
    }

    /**
     * Common tail of both start paths: mark the recording as running.
     * If a stop arrived while the start was still in progress, finalize
     * the (very short) recording right away instead of losing it.
     */
    @Synchronized
    private fun finishStart() {
        startPending = false
        isRecording = true
        currentNumber = number
        currentType = type
        // Tell the daemon the app is capturing (1.4.2): it refreshes
        // this flag every 2 s while the recording runs, so the daemon
        // never starts a second recording of the same call — and yields
        // if it appears mid-call. The flag goes stale 5 s after the
        // app stops, so a dead app cannot block the daemon for long.
        try {
            DaemonFlags.startAppRecordingBeacon(this) { isRecording }
        } catch (t: Throwable) {
            Diagnostics.log(this, "start", "beacon FAILED ${t.javaClass.simpleName}: ${t.message}")
        }
        if (stopRequested) {
            stopRequested = false
            // Guarded (1.4.1): this runs on the recording start
            // worker thread, and a throw in the stop path used to be
            // uncaught there — killing the whole app at the end of a
            // call that ended while the start was still in progress.
            try {
                stopRecordingInner()
            } catch (t: Throwable) {
                Diagnostics.log(this, "stop", "FAILED ${t.javaClass.simpleName}: ${t.message}")
                isRecording = false
                try { stopSelf() } catch (_: Exception) {}
            }
        }
    }

    /** Toasts must be posted to the main thread: stopRecordingInner can
     * run on the start worker thread (see finishStart). */
    private fun showToast(resId: Int, duration: Int) {
        Handler(Looper.getMainLooper()).post {
            try {
                Toast.makeText(this, getString(resId), duration).show()
            } catch (_: Exception) {
            }
        }
    }

    private fun stopRecording() {
        // Finalizing an ADB shell capture can take tens of seconds
        // (engine stop + streaming a long call's file back), so the
        // stop wait is two phases now (see AdbShellCapture.stop). Never
        // block the caller on that: CallReceiver.onReceive and
        // onStartCommand both run on the main thread, and a long block
        // there ANRs — and an ANR mid-stop loses the recording anyway.
        // Mic/Shizuku stops are instant, so they keep the
        // synchronous path.
        val run = {
            try {
                stopRecordingInner()
            } catch (t: Throwable) {
                Diagnostics.log(this, "stop", "FAILED ${t.javaClass.simpleName}: ${t.message}")
                isRecording = false
                try { stopSelf() } catch (_: Exception) {}
            }
        }
        if (adbCapture) Thread(run, "rec-stop").start() else run()
    }

    @Synchronized
    private fun stopRecordingInner() {
        if (!isRecording) {
            // A call that ended before the start thread finished: do not
            // stop the service now — the start thread finalizes the (very
            // short) recording as soon as the capture has started.
            if (startPending) {
                stopRequested = true
                return
            }
            stopSelf()
            return
        }
        val duration = System.currentTimeMillis() - startedAt
        if (adbCapture) {
            // Finalize the file in the shell process first: only then is
            // the .m4a complete and ready to encrypt.
            val bytes = AdbShellCapture.stop()
            // 1.4.4: prefer the shell's DONE line (with the silence
            // counts) over the generic status — the old line usually
            // showed only "READY" because the drain thread had not
            // read the DONE line yet when stop() returned.
            val shellStatus = AdbShellCapture.shellDoneLine()
                ?: AdbShellCapture.shellStatus()
            val stopReport = AdbShellCapture.stopReport()
            Diagnostics.log(
                this, "stop",
                "adb $captureMode stopped, bytes=$bytes" +
                    if (shellStatus != null) ", $shellStatus" else "" +
                    if (stopReport != null) " [$stopReport]" else ""
            )
        } else if (shizukuCapture) {
            // Finalize the file in the shell process first: only then is
            // the .m4a complete and ready to encrypt.
            val bytes = ShizukuCapture.stop()
            val shellStatus = ShizukuCapture.shellStatus()
            Diagnostics.log(
                this, "stop",
                "shizuku $captureMode stopped, bytes=$bytes" +
                    if (shellStatus != null) ", $shellStatus" else ""
            )
        } else {
            try { recorder?.stop() } catch (_: Exception) {}
            try { recorder?.release() } catch (_: Exception) {}
            recorder = null
        }
        isRecording = false
        currentNumber = null
        currentType = null
        // The app is no longer capturing: clear the beacon flag at once
        // (the beacon thread also clears it on exit) so the daemon can
        // record the next call without waiting for the 5 s staleness.
        try {
            DaemonFlags.clearAppRecordingFlag(this)
        } catch (_: Throwable) {
        }

        // Encrypt immediately, delete the raw file. Only keep recordings
        // longer than 2 seconds (avoids empty files from missed calls).
        // The save itself lives in RecordingImporter so daemon recordings
        // fetched later take exactly the same path (same log lines, same
        // encryption, same list). A failed import leaves the raw file in
        // place for the orphan sweep; a discarded one is already gone.
        val raw = rawFile
        if (raw != null) {
            val saved = RecordingImporter.importRaw(
                this, raw, startedAt, duration, type,
                number ?: "", display, captureLabel()
            )
            if (saved) {
                showToast(R.string.toast_rec_saved, Toast.LENGTH_SHORT)
            } else if (raw.exists() && duration > 2000) {
                showToast(R.string.toast_rec_failed, Toast.LENGTH_LONG)
            }
        }
        rawFile = null
        audioSource = 0
        shizukuCapture = false
        adbCapture = false
        captureMode = "mic"
        micFallback = false
        startPending = false
        stopRequested = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, "Recording", NotificationManager.IMPORTANCE_LOW
            ).apply { description = "Call Recorder service" }
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Call Recorder")
            .setContentText(
                if (micFallback) "Recording in progress — speakerphone on captures the other side"
                else "Recording in progress"
            )
            .setSmallIcon(R.mipmap.ic_launcher)
            .setOngoing(true)
            .setSilent(true)
            .build()

    private fun updateNotification() {
        try {
            getSystemService(NotificationManager::class.java)?.notify(NOTIF_ID, buildNotification())
        } catch (_: Exception) {}
    }

    override fun onDestroy() {
        if (isRecording || startPending) stopRecording()
        if (instance === this) instance = null
        super.onDestroy()
    }
}
