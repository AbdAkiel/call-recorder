package com.callrecorder.app.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.ParcelFileDescriptor
import com.callrecorder.app.BuildConfig
import com.callrecorder.app.IShellCapture
import rikka.shizuku.Shizuku
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * App-side manager for the Shizuku shell capture service.
 *
 * This is the only part of the Shizuku integration that runs in the
 * app process. It binds the [ShellCaptureService] UserService (which
 * Shizuku runs as the shell user, UID 2000) and hands it a file
 * descriptor to write the finished .m4a into. The app never sees raw
 * audio from the shell process; the shell writes the encoded file
 * straight into the app's temp file, and the app then encrypts it
 * through the exact same path as a normal recording.
 *
 * The mic-side MediaRecorder path stays the fallback: whenever
 * Shizuku is not installed, not running, or the shell capture fails
 * to start, the caller falls back to it and the user still gets a
 * recording.
 *
 * Status codes (for the setup checklist):
 *   0 = Shizuku is not available (not installed / not running)
 *   1 = Shizuku is running, shell service is bound and ready
 *   2 = Shizuku is running, but the shell service could not bind
 */
object ShizukuCapture {

    const val STATUS_UNAVAILABLE = 0
    const val STATUS_READY = 1
    const val STATUS_BIND_FAILED = 2

    const val MODE_SIM = 1
    const val MODE_VOIP = 2

    private const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
    private const val TAG = "callrecorder-shell"
    private const val PROCESS_SUFFIX = "shizuku"
    private const val BIND_TIMEOUT_SECONDS = 10L
    private const val REQUEST_CODE = 1001

    /** Result of start(): success carries the mode that was started. */
    sealed class StartResult {
        data class Ok(val mode: Int) : StartResult()
        data class Failed(val errorCode: Int, val detail: String) : StartResult()
    }

    private val service = AtomicReference<IShellCapture?>(null)
    private var currentMode = 0

    @Volatile
    private var lastStatusDetail: String? = null

    fun isShizukuInstalled(context: Context): Boolean {
        return try {
            context.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }
    }

    fun isShizukuRunning(): Boolean {
        return try {
            Shizuku.pingBinder()
        } catch (_: Exception) {
            false
        }
    }

    /** Human-readable detail for the diagnostics log (may be null). */
    fun lastStatusDetail(): String? = lastStatusDetail

    /**
     * The current status for the setup checklist. Binding is only
     * attempted when Shizuku is running, so this call is cheap when
     * it is not.
     */
    fun status(context: Context): Int {
        if (!isShizukuInstalled(context) || !isShizukuRunning()) return STATUS_UNAVAILABLE
        if (service.get() != null) return STATUS_READY
        return if (ensureBound()) STATUS_READY else STATUS_BIND_FAILED
    }

    /** True when a shell capture is currently running. */
    fun isCapturing(): Boolean = service.get() != null && currentMode != 0

    /** The mode of the running capture (MODE_SIM / MODE_VOIP), or 0. */
    fun captureMode(): Int = currentMode

    /** Human-readable mode name for the diagnostics log. */
    fun modeName(mode: Int): String = when (mode) {
        MODE_SIM -> "shizuku-sim"
        MODE_VOIP -> "shizuku-voip"
        else -> "mic"
    }

    /**
     * Start a shell capture into [outputFile] (an already-open file in
     * the app's temp directory). Binds the service if needed. Returns
     * [StartResult.Ok] with the mode, or [StartResult.Failed] — the
     * caller must fall back to mic recording on failure.
     */
    fun start(outputFile: File, mode: Int): StartResult {
        if (!ensureBound()) {
            return StartResult.Failed(
                ShellAudioEngine.ERR_START_TIMEOUT,
                "shell service bind failed"
            )
        }
        val svc = service.get()
            ?: return StartResult.Failed(
                ShellAudioEngine.ERR_START_TIMEOUT,
                "shell service is null after bind"
            )
        return try {
            // MODE_CREATE: the temp file does not exist yet — the shell
            // process creates it through this descriptor.
            ParcelFileDescriptor.open(
                outputFile,
                ParcelFileDescriptor.MODE_READ_WRITE or
                    ParcelFileDescriptor.MODE_CREATE or
                    ParcelFileDescriptor.MODE_TRUNCATE
            ).use { pfd ->
                val code = svc.startCapture(pfd, mode)
                if (code == 0) {
                    currentMode = mode
                    StartResult.Ok(mode)
                } else {
                    val detail = runCatching { svc.getStatus() }.getOrNull()
                        ?: "error $code"
                    lastStatusDetail = detail
                    StartResult.Failed(code, detail)
                }
            }
        } catch (e: Exception) {
            lastStatusDetail = e.message
            StartResult.Failed(ShellAudioEngine.ERR_READ, e.message ?: "exception")
        }
    }

    /**
     * Stop the shell capture and finalize the file. Returns encoded
     * bytes written, or a negative error code.
     */
    fun stop(): Long {
        val svc = service.get() ?: return -1
        currentMode = 0
        return try {
            svc.stopCapture()
        } catch (e: Exception) {
            lastStatusDetail = e.message
            -1
        }
    }

    /** Short shell status line for the diagnostics log (may be null). */
    fun shellStatus(): String? {
        return try {
            service.get()?.getStatus()
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Bind the UserService if it is not already bound. Returns true
     * when the service is usable afterwards. Times out after
     * [BIND_TIMEOUT_SECONDS] seconds instead of hanging the caller.
     */
    fun ensureBound(): Boolean {
        if (service.get() != null) return true
        if (!isShizukuRunning()) return false
        if (!checkPermission()) return false
        val latch = CountDownLatch(1)
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                service.set(IShellCapture.Stub.asInterface(binder))
                latch.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName) {
                service.set(null)
                currentMode = 0
            }
        }
        val args = Shizuku.UserServiceArgs(
            ComponentName(
                BuildConfig.APPLICATION_ID,
                ShellCaptureService::class.java.name
            )
        )
            .daemon(false)
            .tag(TAG)
            .version(BuildConfig.VERSION_CODE)
            .processNameSuffix(PROCESS_SUFFIX)
            .debuggable(BuildConfig.DEBUG)
        try {
            Shizuku.bindUserService(args, connection)
        } catch (_: Exception) {
            return false
        }
        val bound = try {
            latch.await(BIND_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } catch (_: Exception) {
            false
        }
        if (!bound) {
            try {
                Shizuku.unbindUserService(args, connection, true)
            } catch (_: Exception) {
            }
        }
        return bound && service.get() != null
    }

    /**
     * Returns true when Shizuku's permission is granted, requesting it
     * (which shows Shizuku's own permission prompt) when it is not.
     * The prompt is handled by Shizuku; the result arrives through
     * the [Shizuku.OnRequestPermissionResultListener] registered by
     * the app. If permission is not yet granted this returns false
     * and the caller should treat Shizuku as unavailable for now.
     */
    private fun checkPermission(): Boolean {
        return try {
            if (Shizuku.isPreV11()) {
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
            } else {
                if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                    true
                } else {
                    Shizuku.requestPermission(REQUEST_CODE)
                    false
                }
            }
        } catch (_: Exception) {
            false
        }
    }

    init {
        // Keep the service reference honest if the shell process dies
        // or the Shizuku daemon restarts (a restart kills every
        // UserService, so a reference bound under the old daemon is
        // dead even though it is non-null).
        try {
            Shizuku.addBinderReceivedListener {
                service.set(null)
                currentMode = 0
            }
            Shizuku.addBinderDeadListener {
                service.set(null)
                currentMode = 0
            }
        } catch (_: Exception) {
        }
    }
}
