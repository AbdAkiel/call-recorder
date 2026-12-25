package com.callrecorder.app.adb

import android.content.Context
import android.os.Build
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import java.security.PrivateKey
import java.security.cert.Certificate
import java.util.concurrent.TimeUnit

/**
 * Singleton ADB connection to this phone's own wireless debugging.
 *
 * libadb-android (MuntashirAkon) does the protocol: RSA authentication,
 * TLS 1.3, SPAKE2 pairing and the shell service. This class only owns
 * the identity ([AdbIdentity]) and the paired flag.
 *
 * The connection is to the device itself (loopback / its own Wi-Fi
 * address), never to another machine. Pairing is the one-time step
 * where adbd learns to trust our key; afterwards [ensureConnected]
 * reconnects without asking again (as long as wireless debugging is
 * on — the loopback endpoint 127.0.0.1:5555 works even with Wi-Fi
 * off, 1.3.8).
 *
 * No second app is involved: this is the built-in ADB path, the
 * self-contained alternative to Shizuku.
 */
object AdbConnectionManager : AbsAdbConnectionManager() {

    private const val PREFS_STATE = "call_recorder_adb_state"
    private const val KEY_PAIRED = "paired"

    @Volatile
    private var appContext: Context? = null

    init {
        setApi(Build.VERSION.SDK_INT)
        setTimeout(10, TimeUnit.SECONDS)
    }

    /** Must be called once with any Context before connecting. */
    fun init(context: Context) {
        if (appContext == null) appContext = context.applicationContext
        // Install the bundled BouncyCastle provider before libadb
        // does any TLS/cert work: the platform "BC" provider does not
        // provide SHA256withRSA signing on this device.
        AdbIdentity.ensureProvider()
    }

    override fun getPrivateKey(): PrivateKey =
        AdbIdentity.get(requireContext()).first

    override fun getCertificate(): Certificate =
        AdbIdentity.get(requireContext()).second

    override fun getDeviceName(): String = "Call Recorder"

    private fun requireContext(): Context =
        appContext ?: throw IllegalStateException("AdbConnectionManager not initialised")

    /** True once the one-time pairing succeeded (persists across reboots). */
    fun isPaired(context: Context): Boolean =
        context.getSharedPreferences(PREFS_STATE, Context.MODE_PRIVATE)
            .getBoolean(KEY_PAIRED, false)

    fun setPaired(context: Context, paired: Boolean) {
        context.getSharedPreferences(PREFS_STATE, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_PAIRED, paired).apply()
    }

    /** Wi-Fi host the pairing succeeded on — fallback endpoint for reconnects. */
    private const val KEY_PAIRED_HOST = "paired_host"

    fun pairedHost(context: Context): String? =
        context.getSharedPreferences(PREFS_STATE, Context.MODE_PRIVATE)
            .getString(KEY_PAIRED_HOST, null)

    fun setPairedHost(context: Context, host: String) {
        context.getSharedPreferences(PREFS_STATE, Context.MODE_PRIVATE)
            .edit().putString(KEY_PAIRED_HOST, host).apply()
    }
}
