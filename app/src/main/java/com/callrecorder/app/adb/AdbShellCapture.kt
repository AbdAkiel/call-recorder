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
 * 2. Every call: [ensureConnected] reconnects to adbd over TLS
 *    (auto-discovery of the connect port, which changes on every
 *    toggle). No second app is involved at any point.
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
    private const val SHELL_READY_TIMEOUT_MS = 5_000L
    private const val AUDIO_SOCKET_TIMEOUT_MS = 5_000
    private const val STOP_TIMEOUT_MS = 10_000L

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
        return try {
            val ok = AdbConnectionManager.connectTls(context, timeoutMs.toLong())
            connected = ok
            if (ok) {
                val host = try {
                    AdbConnectionManager.hostAddress
                } catch (_: Exception) {
                    null
                }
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
        val readyLatch = CountDownLatch(1)
        val readyOk = AtomicBoolean(false)
        val errLine = arrayOfNulls<String>(1)
        Thread({ drainShell(adbStream, readyLatch, readyOk, errLine) }, "adb-shell-drain")
            .apply { isDaemon = true; start() }
        // The shell process connects its audio socket once it starts.
        val accepted: Socket? = try {
            server.soTimeout = AUDIO_SOCKET_TIMEOUT_MS
            server.accept()
        } catch (_: Exception) {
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
        } catch (_: Exception) {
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
        return StartResult.Ok(mode)
    }

    /**
     * Stop the shell capture and finalize the file. Returns encoded
     * bytes written, or 0 when nothing arrived.
     */
    @Synchronized
    fun stop(): Long {
        val s = stream
        try {
            s?.openOutputStream()?.apply {
                write("stop\n".toByteArray())
                flush()
            }
        } catch (_: Exception) {
        }
        try {
            readerDone.await(STOP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
        }
        val bytes = bytesWritten.get()
        cleanupSession()
        currentMode = 0
        return bytes
    }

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
        } catch (_: Exception) {
        } finally {
            // EOF (shell exited): never leave start() waiting.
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
        } catch (_: Exception) {
        } finally {
            readerDone.countDown()
        }
    }

    private fun cleanupSession() {
        try {
            stream?.close()
        } catch (_: Exception) {
        }
        stream = null
        try {
            audioSocket?.close()
        } catch (_: Exception) {
        }
        audioSocket = null
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
    }
}
