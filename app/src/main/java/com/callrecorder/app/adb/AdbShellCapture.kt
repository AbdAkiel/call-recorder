package com.callrecorder.app.adb

import android.content.Context
import com.callrecorder.app.Diagnostics
import io.github.muntashirakon.adb.AdbPairingRequiredException
import io.github.muntashirakon.adb.AdbStream
import java.io.File
import java.io.FileOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Two-sided recording through the app's own built-in ADB client.
 *
 * How it works, end to end:
 * 1. Once: the user pairs the app with the phone's wireless debugging
 *    (Settings → Developer options → Wireless debugging → "Pair device
 *    with pairing code", 6-digit code). [pair] finds the pairing
 *    service over mDNS and runs the SPAKE2/TLS handshake through
 *    libadb-android; adbd then trusts our key permanently.
 * 2. Every call: [ensureConnected] reconnects to adbd over TLS.
 *    It tries the loopback endpoint 127.0.0.1:5555 first (1.3.8,
 *    the LADB pattern — adbd listens there whenever wireless
 *    debugging is on, even with Wi-Fi off), then the mDNS-discovered
 *    connect service, then port 5555 on the paired Wi-Fi host.
 *    No second app is involved at any point.
 * 3. Capture: the app opens an `adb shell` stream and runs the
 *    recording engine inside the shell process with
 *    `CLASSPATH=<apk> app_process /system/bin ...ShellMain` — the
 *    classic scrcpy/Shizuku pattern. The shell user (UID 2000) holds
 *    CAPTURE_AUDIO_OUTPUT / CAPTURE_VOICE_COMMUNICATION_OUTPUT, so
 *    the same [ShellAudioEngine] code that ran under Shizuku works
 *    here unchanged. The encoded .m4a is streamed back over a
 *    loopback socket into the app's temp file, and the app then
 *    encrypts it through the exact same path as a normal recording.
 *
 * The shell process is stopped by writing "stop" to its stdin; it
 * finalizes the file, prints its status line and exits.
 *
 * All blocking calls run on the caller's (worker) thread; nothing
 * here touches the main thread.
 */
object AdbShellCapture {

    const val STATUS_NOT_PAIRED = 0
    const val STATUS_PAIRED = 1
    const val STATUS_CONNECTED = 2

    const val MODE_SIM = 1
    const val MODE_VOIP = 2

    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val CONNECT_TIMEOUT_CALL_MS = 6_000
    // 1.4.7: raised from 5 s — the engine's source probe adds ~2 s
    // before READY, and the first-block wait inside start() can add
    // up to 3 s more, so a slow probe would otherwise trip this wait
    // and report a start timeout for a shell that was about to be
    // ready. The mic fallback is a last resort anyway, so waiting a
    // few seconds longer for the real capture costs nothing.
    private const val SHELL_READY_TIMEOUT_MS = 10_000L
    private const val AUDIO_SOCKET_TIMEOUT_MS = 5_000
    // Stop waits for the shell to finalize the file and stream it back.
    // A long call's file is big and engine.stop() alone can take ~10 s
    // (capture/encoder thread joins), so the old single 10 s wait raced
    // the shell: on timeout the app closed the audio socket while the
    // shell was still finalizing/streaming, and the recording came back
    // 0 bytes with no DONE line. Two phases now: "stop" over the shell
    // stream, then — if nothing arrives — closing the shell stream
    // (stdin EOF, which ShellMain treats as "stop") while the audio
    // socket stays open so the file can still arrive.
    private const val STOP_TIMEOUT_MS = 20_000L
    private const val STOP_TIMEOUT_PHASE2_MS = 20_000L

    const val ERR_NOT_PAIRED = -21
    const val ERR_CONNECT = -22
    const val ERR_LAUNCH = -23
    const val ERR_NO_AUDIO = -24
    const val ERR_START_TIMEOUT = -25

    /** Result of start(): success carries the mode that was started. */
    sealed class StartResult {
        data class Ok(val mode: Int) : StartResult()
        data class Failed(val errorCode: Int, val detail: String) : StartResult()
    }

    /** Result of pair(): success means paired AND connected. */
    data class PairOutcome(val ok: Boolean, val detail: String)

    @Volatile
    private var connected = false

    @Volatile
    private var lastDetail: String? = null

    @Volatile
    private var lastShellLine: String? = null

    /**
     * The shell's DONE line (1.4.4): it carries the silence counts
     * (blocks/silentOwn/silentOther) computed by the shell from raw
     * PCM. It is printed just before the shell closes the audio
     * socket, so the drain thread often has not read it yet when
     * stop() returns — the stop log then showed only "READY" and
     * the next log could not say whether the capture was silent.
     * stop() waits briefly for it (see below).
     */
    @Volatile
    private var lastDoneLine: String? = null

    /**
     * The shell's REC-CONFIGS line (1.4.6): the active recording
     * configurations the shell saw at engine start, before its own
     * records opened. Stored separately because lastShellLine is
     * overwritten by READY right after.
     */
    @Volatile
    private var lastRecConfigs: String? = null

    /**
     * The shell's source-probe and capture-source lines (1.4.7):
     * which audio source, if any, still carries call audio, and
     * which plan the engine selected. Same reason as REC-CONFIGS:
     * lastShellLine is overwritten by READY right after.
     */
    @Volatile
    private var lastSourceProbe: String? = null

    @Volatile
    private var lastCaptureSource: String? = null

    // Active capture session (one call at a time).
    @Volatile
    private var stream: AdbStream? = null

    @Volatile
    private var audioSocket: Socket? = null

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var readerDone = CountDownLatch(1)

    private val bytesWritten = AtomicLong(0)
    private var currentMode = 0

    // Stop diagnostics (1.3.7): the 1.3.6 log could not say whether the
    // shell died mid-call or the stop never reached it — bytes=0, no
    // DONE line, last shell line still READY. These timestamps name it
    // next time: when the shell's stdout closed, when the audio reader
    // hit EOF and with how many bytes, and what stop() itself saw.
    @Volatile
    private var captureStartMs = 0L

    @Volatile
    private var shellExitedAtMs = 0L

    @Volatile
    private var audioEofAtMs = 0L

    @Volatile
    private var audioEofBytes = 0L

    @Volatile
    private var lastStopReport: String? = null

    /** Human-readable mode name for the diagnostics log. */
    fun modeName(mode: Int): String = when (mode) {
        MODE_SIM -> "adb-sim"
        MODE_VOIP -> "adb-voip"
        else -> "mic"
    }

    /** Cached status for the setup checklist (cheap, no network). */
    fun status(context: Context): Int {
        if (!AdbConnectionManager.isPaired(context)) return STATUS_NOT_PAIRED
        // The connection can drop silently (Wi-Fi off, adbd restart),
        // so check the real state, not just our cached flag.
        return if (connected && AdbConnectionManager.isConnected()) STATUS_CONNECTED
        else STATUS_PAIRED
    }

    /** Short shell status line for the diagnostics log (may be null). */
    fun shellStatus(): String? = lastShellLine

    /** The shell's DONE line with the silence counts (1.4.4), or null
     *  when the drain thread has not read it yet. Prefer this over
     *  [shellStatus] in the stop log: shellStatus is usually still
     *  "READY" at that point. */
    fun shellDoneLine(): String? = lastDoneLine

    /** The shell's REC-CONFIGS line (1.4.6), or null when the shell
     *  has not printed one yet. */
    fun shellRecConfigs(): String? = lastRecConfigs

    /** The shell's "source probe: ..." line (1.4.7), or null when the
     *  shell has not printed one yet (VoIP mode prints none). */
    fun shellSourceProbe(): String? = lastSourceProbe

    /** The shell's "capture source selected: ..." line (1.4.7), or
     *  null when the shell has not printed one yet. */
    fun shellCaptureSource(): String? = lastCaptureSource

    /** Human-readable detail of the last failure (may be null). */
    fun lastDetail(): String? = lastDetail

    /**
     * One-time pairing with the phone's wireless debugging.
     * The caller must have opened "Pair device with pairing code" in
     * the Wireless debugging settings, so the pairing service is
     * advertised and [code] is the 6-digit code on screen. Blocking;
     * call on a worker thread. On success the app is paired AND
     * connected, so recording can start at once.
     *
     * [manualEndpoint] bypasses mDNS discovery entirely: the pairing
     * sheet shows the IP address and port next to the code, and the
     * user can type them in. Use it whenever discovery fails — the
     * pairing service is advertised only while the pairing sheet is
     * in the foreground, so by the time the user returns to this app
     * the advertisement is usually already gone.
     */
    fun pair(
        context: Context,
        code: String,
        manualEndpoint: AdbDiscovery.Endpoint? = null
    ): PairOutcome {
        AdbConnectionManager.init(context)
        val endpoint = manualEndpoint ?: run {
            val (found, report) = AdbDiscovery.findPairing(context)
            Diagnostics.log(
                context, "adb-pair",
                "discovery rounds=${report.rounds} found=${report.servicesFound} " +
                    "resolveFailures=${report.resolveFailures} " +
                    "errors=${report.discoveryErrors} " +
                    "elapsedMs=${report.elapsedMs}" +
                    (found?.let { " -> ${it.host}:${it.port}" } ?: " -> none")
            )
            found
        } ?: return PairOutcome(false, "pairing service not found")
        if (manualEndpoint != null) {
            Diagnostics.log(
                context, "adb-pair",
                "manual endpoint ${endpoint.host}:${endpoint.port}"
            )
        }
        val hosts = listOf(endpoint.host, "127.0.0.1").distinct()
        var lastError: String? = null
        for (host in hosts) {
            try {
                if (!AdbConnectionManager.pair(host, endpoint.port, code)) {
                    lastError = "pairing rejected"
                    continue
                }
                AdbConnectionManager.setPaired(context, true)
                AdbConnectionManager.setPairedHost(context, host)
                return if (ensureConnected(context)) {
                    Diagnostics.log(context, "adb-pair", "paired via $host:${endpoint.port}")
                    PairOutcome(true, "paired")
                } else {
                    PairOutcome(false, lastDetail ?: "paired but connect failed")
                }
            } catch (t: Throwable) {
                lastError = "${t.javaClass.simpleName}: ${t.message}"
            }
        }
        Diagnostics.log(context, "adb-pair", "failed: ${lastError ?: "pairing failed"}")
        return PairOutcome(false, lastError ?: "pairing failed")
    }

    /**
     * Connect to adbd when paired. Returns true when the connection
     * is (now) up. A failed connect clears the connected flag; a
     * pairing-required failure also clears the paired flag, so the
     * setup row asks for pairing again.
     *
     * The connect step is logged (tag "adb-connect"): libadb's
     * connectTls discovers the `_adb-tls-connect` service itself, so
     * a bare "connect failed" used to say nothing about where it
     * stopped. Every attempt now leaves one line behind.
     */
    @Synchronized
    fun ensureConnected(context: Context, timeoutMs: Int = CONNECT_TIMEOUT_MS): Boolean {
        AdbConnectionManager.init(context)
        // connectTls returns false when a connection is already up, so
        // check the real state first instead of trusting our flag.
        if (connected && AdbConnectionManager.isConnected()) return true
        connected = false
        if (!AdbConnectionManager.isPaired(context)) {
            lastDetail = "not paired"
            Diagnostics.log(context, "adb-connect", "not paired (pair first)")
            return false
        }
        // Loopback first (1.3.8): adbd's TLS connect service listens
        // on 127.0.0.1:5555 whenever wireless debugging is on — the
        // LADB pattern. It needs no Wi-Fi radio and no mDNS, so
        // recording keeps working with Wi-Fi off. A refused
        // connection is instant on loopback and only logs; the
        // Wi-Fi paths below run after it.
        if (tryLoopback(context)) return true
        return try {
            val ok = AdbConnectionManager.connectTls(context, timeoutMs.toLong())
            connected = ok
            if (ok) {
                val host = try {
                    AdbConnectionManager.hostAddress
                } catch (_: Throwable) {
                    null
                }
                // Persist the host of every successful connect, not just
                // pairing: the phone changes Wi-Fi networks (the 1.3.6
                // log went 192.168.178.52 -> 192.168.0.157) and the 5555
                // fallback is useless without a host to try.
                if (host != null) AdbConnectionManager.setPairedHost(context, host)
                Diagnostics.log(
                    context, "adb-connect",
                    "connectTls ok" + (host?.let { " host=$it" } ?: "")
                )
                true
            } else {
                lastDetail = "connect failed"
                Diagnostics.log(
                    context, "adb-connect",
                    "connectTls returned false — trying 5555 fallback"
                )
                connectFallback5555(context)
            }
        } catch (e: AdbPairingRequiredException) {
            AdbConnectionManager.setPaired(context, false)
            connected = false
            lastDetail = "pairing required"
            Diagnostics.log(
                context, "adb-connect",
                "pairing required — paired flag cleared, pair again"
            )
            false
        } catch (t: Throwable) {
            connected = false
            lastDetail = "${t.javaClass.simpleName}: ${t.message}"
            Diagnostics.log(
                context, "adb-connect",
                "connectTls threw $lastDetail — trying 5555 fallback"
            )
            connectFallback5555(context)
        }
    }

    /**
     * Loopback connect (1.3.8): 127.0.0.1:5555 with the paired
     * identity. adbd listens there whenever wireless debugging is
     * on, even with Wi-Fi off, so this is the path that keeps
     * recording working without a network. A refused connection is
     * instant on loopback; any failure only logs and lets the
     * Wi-Fi paths run after it.
     */
    private fun tryLoopback(context: Context): Boolean {
        return try {
            val ok = AdbConnectionManager.connect("127.0.0.1", 5555)
            connected = ok
            if (ok) {
                Diagnostics.log(context, "adb-connect", "loopback 127.0.0.1:5555 ok")
            } else {
                Diagnostics.log(context, "adb-connect", "loopback 127.0.0.1:5555 refused")
            }
            ok
        } catch (e: AdbPairingRequiredException) {
            AdbConnectionManager.setPaired(context, false)
            connected = false
            lastDetail = "pairing required"
            Diagnostics.log(
                context, "adb-connect",
                "loopback pairing required — paired flag cleared, pair again"
            )
            false
        } catch (t: Throwable) {
            connected = false
            Diagnostics.log(
                context, "adb-connect",
                "loopback threw ${t.javaClass.simpleName}: ${t.message}"
            )
            false
        }
    }

    /**
     * Last resort when the mDNS-discovered TLS connect service is
     * unreachable: try the legacy TCP port 5555 on the host the
     * pairing succeeded on. Only ever runs after connectTls failed,
     * and only logs its outcome — it cannot make a working connect
     * worse.
     */
    private fun connectFallback5555(context: Context): Boolean {
        val host = AdbConnectionManager.pairedHost(context)
        if (host == null) {
            Diagnostics.log(context, "adb-connect", "5555 fallback skipped (no paired host)")
            return false
        }
        return try {
            val ok = AdbConnectionManager.connect(host, 5555)
            connected = ok
            if (ok) {
                Diagnostics.log(context, "adb-connect", "5555 fallback ok via $host:5555")
            } else {
                lastDetail = "connect failed (5555 fallback refused)"
                Diagnostics.log(
                    context, "adb-connect",
                    "5555 fallback via $host:5555 refused"
                )
            }
            ok
        } catch (t: Throwable) {
            lastDetail = "${t.javaClass.simpleName}: ${t.message} (5555 fallback)"
            Diagnostics.log(context, "adb-connect", "5555 fallback threw $lastDetail")
            false
        }
    }

    /**
     * Run a short shell command and return its stdout text (null when
     * the shell could not be opened). Used by the daemon manager
     * (1.4.0) for heartbeat checks, file listings and control files.
     * The command must terminate on its own; the wait is capped at
     * [timeoutMs] and the stream is closed on timeout. Blocking; call
     * on a worker thread.
     */
    fun runShellText(context: Context, cmd: String, timeoutMs: Long = 15_000): String? {
        AdbConnectionManager.init(context)
        if (!ensureConnected(context)) return null
        val stream = try {
            AdbConnectionManager.openStream("shell:$cmd")
        } catch (_: Throwable) {
            return null
        }
        val out = StringBuilder()
        val done = CountDownLatch(1)
        Thread({
            try {
                val reader = stream.openInputStream().bufferedReader()
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    out.append(line).append('\n')
                }
            } catch (_: Throwable) {
            } finally {
                done.countDown()
            }
        }, "adb-shell-text").apply { isDaemon = true; start() }
        try {
            done.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
        }
        try {
            stream.close()
        } catch (_: Throwable) {
        }
        return out.toString()
    }

    /** Size in bytes of a file in the shell (via `stat`), or null. */
    fun remoteFileSize(context: Context, remotePath: String): Long? {
        val out = runShellText(context, "stat -c %s $remotePath", 10_000) ?: return null
        return out.trim().toLongOrNull()
    }

    /**
     * Download a file from the shell (`cat`) into [localFile].
     * Returns true only when the download is complete: the byte
     * count matches [expectedSize] (when known) and the file starts
     * with an MP4 "ftyp" box — a shell error message (e.g. "No such
     * file") would fail both checks instead of being imported as a
     * recording. Blocking; call on a worker thread.
     */
    fun fetchShellFile(
        context: Context,
        remotePath: String,
        localFile: File,
        expectedSize: Long
    ): Boolean {
        AdbConnectionManager.init(context)
        if (!ensureConnected(context)) return false
        val stream = try {
            AdbConnectionManager.openStream("shell:cat $remotePath")
        } catch (_: Throwable) {
            return false
        }
        var bytes = 0L
        var ok = false
        try {
            java.io.FileOutputStream(localFile).use { out ->
                val input = stream.openInputStream()
                val buf = ByteArray(8192)
                var n: Int
                while (input.read(buf).also { n = it } >= 0) {
                    out.write(buf, 0, n)
                    bytes += n
                }
                out.flush()
            }
            ok = bytes > 0 && (expectedSize <= 0 || bytes == expectedSize) &&
                isMp4(localFile)
        } catch (_: Throwable) {
            ok = false
        } finally {
            try {
                stream.close()
            } catch (_: Throwable) {
            }
        }
        if (!ok) {
            try {
                localFile.delete()
            } catch (_: Throwable) {
            }
        }
        return ok
    }

    /** True when the file starts with an MP4 ftyp box. */
    private fun isMp4(file: File): Boolean {
        return try {
            val head = ByteArray(8)
            java.io.FileInputStream(file).use { it.read(head) }
            head.size >= 8 && head[4] == 'f'.code.toByte() &&
                head[5] == 't'.code.toByte() && head[6] == 'y'.code.toByte() &&
                head[7] == 'p'.code.toByte()
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Start a shell capture into [outputFile] (the app's temp file).
     * The shell process streams the finished .m4a back over a
     * loopback socket. Returns [StartResult.Ok] with the mode, or
     * [StartResult.Failed] — the caller must fall back (Shizuku, then
     * mic) on failure. Blocking; call on a worker thread.
     */
    @Synchronized
    fun start(context: Context, outputFile: File, mode: Int): StartResult {
        AdbConnectionManager.init(context)
        if (!AdbConnectionManager.isPaired(context)) {
            return StartResult.Failed(ERR_NOT_PAIRED, "not paired")
        }
        if (!ensureConnected(context, CONNECT_TIMEOUT_CALL_MS)) {
            return StartResult.Failed(ERR_CONNECT, lastDetail ?: "connect failed")
        }
        cleanupSession()
        val server = try {
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        } catch (e: Exception) {
            return StartResult.Failed(ERR_LAUNCH, "audio socket: ${e.message}")
        }
        serverSocket = server
        val audioPort = server.localPort
        val apk = context.applicationInfo.sourceDir
        // app_process runs our ShellMain as the shell user; the class
        // comes from our own APK (world-readable base.apk).
        val cmd = "CLASSPATH=\"$apk\" app_process /system/bin " +
            "com.callrecorder.app.shell.ShellMain $audioPort $mode"
        val adbStream = openShellWithRetry(context, cmd)
            ?: run {
                cleanupSession()
                return StartResult.Failed(ERR_LAUNCH, lastDetail ?: "open shell failed")
            }
        stream = adbStream
        currentMode = mode
        bytesWritten.set(0)
        readerDone = CountDownLatch(1)
        lastShellLine = null
        lastDoneLine = null
        lastRecConfigs = null
        lastSourceProbe = null
        lastCaptureSource = null
        captureStartMs = 0L
        shellExitedAtMs = 0L
        audioEofAtMs = 0L
        audioEofBytes = 0L
        lastStopReport = null
        val readyLatch = CountDownLatch(1)
        val readyOk = AtomicBoolean(false)
        val errLine = arrayOfNulls<String>(1)
        Thread({ drainShell(adbStream, readyLatch, readyOk, errLine) }, "adb-shell-drain")
            .apply { isDaemon = true; start() }
        // The shell process connects its audio socket once it starts.
        val accepted: Socket? = try {
            server.soTimeout = AUDIO_SOCKET_TIMEOUT_MS
            server.accept()
        } catch (_: Throwable) {
            null
        }
        if (accepted == null) {
            cleanupSession()
            return StartResult.Failed(
                ERR_NO_AUDIO,
                "shell did not connect audio socket" +
                    (errLine[0]?.let { ": $it" } ?: "")
            )
        }
        audioSocket = accepted
        Thread({ readAudio(accepted, outputFile) }, "adb-audio-reader")
            .apply { isDaemon = true; start() }
        // The shell prints READY once the engine is capturing, or ERR.
        val ready = try {
            readyLatch.await(SHELL_READY_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
            false
        }
        if (!ready || !readyOk.get()) {
            cleanupSession()
            // Diagnostic (1.3.5): the shell's ERR line now names the
            // failing stage + exception — log it here so the next
            // diagnostics log from the user carries it.
            val detail = errLine[0] ?: "shell capture did not report READY"
            Diagnostics.log(context, "adb-shell", "start failed mode=${modeName(mode)}: $detail")
            return StartResult.Failed(ERR_START_TIMEOUT, detail)
        }
        captureStartMs = System.currentTimeMillis()
        return StartResult.Ok(mode)
    }

    /**
     * Stop the shell capture and finalize the file. Returns encoded
     * bytes written, or 0 when nothing arrived.
     *
     * Two phases (1.3.7): the 1.3.6 log showed a 105-minute adb-sim
     * call coming back 0 bytes with no DONE line — the file either
     * never left the shell (shell died mid-call, or "stop" never
     * reached it) or the old single 10 s wait expired while the shell
     * was still finalizing/streaming, and cleanupSession() then closed
     * the audio socket under the transfer. Phase 1 waits for the
     * normal path; phase 2 closes only the shell stream — stdin EOF,
     * which ShellMain treats as "stop" — while the audio socket stays
     * open so the finished file can still arrive.
     *
     * Runs on a worker thread now (RecordingService dispatches the
     * stop there): the two phases can take up to 40 s in the worst
     * case, and the stop used to run on the main thread, where a long
     * block ANRs the call-ended receiver.
     */
    @Synchronized
    fun stop(): Long {
        val s = stream
        if (s == null && currentMode == 0) return 0
        val stopStartedAt = System.currentTimeMillis()
        val shellExitedBeforeStop = shellExitedAtMs
        var stopSent = false
        try {
            s?.openOutputStream()?.apply {
                write("stop\n".toByteArray())
                flush()
            }
            stopSent = s != null
        } catch (_: Throwable) {
        }
        var phase = 1
        var done = try {
            readerDone.await(STOP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
            false
        }
        val shellAliveAtStop = shellExitedAtMs == 0L
        if (!done) {
            // The "stop" may never have reached the shell (dead
            // AdbStream): closing the shell stream gives the shell
            // stdin EOF, which ShellMain treats as "stop". The audio
            // socket stays open — closing it here is what lost the
            // 1.3.6 recording.
            phase = 2
            try {
                s?.close()
            } catch (_: Throwable) {
            }
            done = try {
                readerDone.await(STOP_TIMEOUT_PHASE2_MS, TimeUnit.MILLISECONDS)
            } catch (_: Throwable) {
                false
            }
        }
        val bytes = bytesWritten.get()
        // The DONE line (with the shell's silence counts) is printed
        // just before the shell closes the audio socket, so the
        // drain thread often has not read it yet when stop() returns
        // — the stop log then showed only "READY" and the next log
        // could not say whether the capture was silent (1.4.4).
        // Wait briefly for it; the stop already waited up to 40 s,
        // so 2 s more is nothing.
        var waitedMs = 0
        while (lastDoneLine == null && waitedMs < 2000) {
            try {
                Thread.sleep(100)
            } catch (_: Throwable) {
                break
            }
            waitedMs += 100
        }
        lastStopReport = "stopSent=$stopSent phase=$phase done=$done " +
            "shellAliveAtStop=$shellAliveAtStop " +
            "shellEofAt=${formatSinceStart(shellExitedBeforeStop)} " +
            "audioEofAt=${formatSinceStart(audioEofAtMs)} " +
            "audioEofBytes=$audioEofBytes bytes=$bytes " +
            (lastDoneLine?.let { "doneLine=$it " } ?: "") +
            "elapsedMs=${System.currentTimeMillis() - stopStartedAt}"
        cleanupSession()
        currentMode = 0
        return bytes
    }

    /** Seconds since capture start, or "-" when the event never fired. */
    private fun formatSinceStart(atMs: Long): String =
        if (atMs == 0L || captureStartMs == 0L) "-" else "${(atMs - captureStartMs) / 1000}s"

    /** Detail of the last stop() for the diagnostics log (may be null). */
    fun stopReport(): String? = lastStopReport

    /** True when a shell capture is currently running. */
    fun isCapturing(): Boolean = stream != null && currentMode != 0

    /** Open the shell stream, retrying once after a reconnect. */
    private fun openShellWithRetry(context: Context, cmd: String): AdbStream? {
        return try {
            AdbConnectionManager.openStream("shell:$cmd")
        } catch (t: Throwable) {
            // The connection may have gone stale (Wi-Fi flap, adbd
            // restart). Reconnect once and retry the open.
            connected = false
            lastDetail = "${t.javaClass.simpleName}: ${t.message}"
            if (!ensureConnected(context)) return null
            try {
                AdbConnectionManager.openStream("shell:$cmd")
            } catch (t2: Throwable) {
                connected = false
                lastDetail = "${t2.javaClass.simpleName}: ${t2.message}"
                null
            }
        }
    }

    /** Reads the shell's stdout: READY / ERR / DONE status lines. */
    private fun drainShell(
        stream: AdbStream,
        readyLatch: CountDownLatch,
        readyOk: AtomicBoolean,
        errLine: Array<String?>
    ) {
        try {
            val reader = stream.openInputStream().bufferedReader()
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                val text = line!!.trim()
                if (text.isEmpty()) continue
                lastShellLine = text
                if (text.startsWith("DONE")) lastDoneLine = text
                if (text.startsWith("REC-CONFIGS ")) {
                    lastRecConfigs = text.removePrefix("REC-CONFIGS ").trim()
                }
                if (text.startsWith("source probe:")) {
                    lastSourceProbe = text
                }
                if (text.startsWith("capture source selected:")) {
                    lastCaptureSource = text
                }
                when {
                    text == "READY" -> {
                        readyOk.set(true)
                        readyLatch.countDown()
                    }
                    text.startsWith("ERR") -> {
                        errLine[0] = text
                        readyLatch.countDown()
                    }
                }
            }
        } catch (_: Throwable) {
        } finally {
            // EOF (shell exited): never leave start() waiting. Record
            // when the shell's stdout closed (1.3.7): a mid-call time
            // means the shell died during the call; a time at stop
            // means it was alive until the end.
            if (shellExitedAtMs == 0L) shellExitedAtMs = System.currentTimeMillis()
            readyLatch.countDown()
        }
    }

    /** Streams the .m4a bytes from the shell into the temp file. */
    private fun readAudio(socket: Socket, outputFile: File) {
        try {
            FileOutputStream(outputFile).use { out ->
                val input = socket.getInputStream()
                val buf = ByteArray(8192)
                var n: Int
                while (input.read(buf).also { n = it } >= 0) {
                    out.write(buf, 0, n)
                    bytesWritten.addAndGet(n.toLong())
                }
                out.flush()
            }
        } catch (_: Throwable) {
        } finally {
            // Diagnostic (1.3.7): when the audio reader hit EOF and
            // with how many bytes — a mid-call EOF with 0 bytes means
            // the shell died during the call; an EOF at stop time with
            // the full file means the transfer worked.
            audioEofAtMs = System.currentTimeMillis()
            audioEofBytes = bytesWritten.get()
            readerDone.countDown()
        }
    }

    private fun cleanupSession() {
        try {
            stream?.close()
        } catch (_: Throwable) {
        }
        stream = null
        try {
            audioSocket?.close()
        } catch (_: Throwable) {
        }
        audioSocket = null
        try {
            serverSocket?.close()
        } catch (_: Throwable) {
        }
        serverSocket = null
    }
}
