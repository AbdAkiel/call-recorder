package com.callrecorder.app.adb

import android.content.Context
import android.util.Base64
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.ByteArrayInputStream
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Security
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date

/**
 * The app's ADB identity: an RSA-2048 key pair plus a self-signed X.509
 * certificate, generated once and kept in EncryptedSharedPreferences.
 *
 * Wireless debugging trusts a key only after the one-time pairing (the
 * 6-digit code), so this identity is the app's permanent credential:
 * after pairing, adbd accepts it on every reconnect without asking
 * again. Losing it (app data cleared) means pairing once more.
 *
 * The certificate is minted with BouncyCastle — the same recipe App
 * Manager / pcsc-rs use for their in-app ADB clients.
 *
 * Provider registration IS required, and it must replace — not just
 * supplement — the platform provider: Android ships its own stripped
 * "BC" provider, and on this device it does not provide SHA256withRSA
 * signing, so every lookup by the name "BC" (KeyPairGenerator,
 * JcaContentSignerBuilder, JcaX509CertificateConverter) fails with
 * "no such algorithm: SHA256WITHRSA for provider BC" unless the
 * bundled provider is installed first. [AdbIdentity.ensureProvider]
 * removes the platform "BC" and inserts the bundled one at position
 * 1, once per process, before any BouncyCastle use.
 */
object AdbIdentity {

    private const val PREFS = "call_recorder_adb"
    private const val KEY_PRIVATE = "adb_private_pkcs8_b64"
    private const val KEY_CERT = "adb_cert_der_b64"

    @Volatile
    private var cached: Pair<PrivateKey, Certificate>? = null

    @Volatile
    private var providerReady = false

    /**
     * Install the bundled BouncyCastle provider as "BC", replacing
     * Android's stripped platform provider of the same name. Must run
     * before any BouncyCastle use (key generation, certificate
     * creation, libadb TLS). Idempotent: runs once per process.
     */
    @Synchronized
    fun ensureProvider() {
        if (providerReady) return
        try {
            // The platform "BC" provider is a cut-down BouncyCastle
            // that does not provide SHA256withRSA signing on this
            // device. Merely adding the bundled provider is not
            // enough: lookups by the name "BC" would still resolve to
            // the platform one, so remove it first.
            Security.removeProvider("BC")
            Security.insertProviderAt(BouncyCastleProvider(), 1)
            providerReady = true
        } catch (t: Throwable) {
            // Registration failed; BC lookups fall back to whatever
            // provider the framework offers (pairing will fail the
            // same way as before, not worse).
            android.util.Log.w("AdbIdentity", "BC provider register failed", t)
        }
    }

    /** Load the stored identity, or generate + store a new one. */
    @Synchronized
    fun get(context: Context): Pair<PrivateKey, Certificate> {
        ensureProvider()
        cached?.let { return it }
        val prefs = encryptedPrefs(context)
        val loaded = try {
            val privB64 = prefs.getString(KEY_PRIVATE, null)
            val certB64 = prefs.getString(KEY_CERT, null)
            if (privB64 != null && certB64 != null) {
                val kf = KeyFactory.getInstance("RSA")
                val priv = kf.generatePrivate(
                    PKCS8EncodedKeySpec(Base64.decode(privB64, Base64.DEFAULT))
                )
                val cert = CertificateFactory.getInstance("X.509")
                    .generateCertificate(
                        ByteArrayInputStream(Base64.decode(certB64, Base64.DEFAULT))
                    )
                priv to cert
            } else null
        } catch (_: Exception) {
            null
        }
        val identity = loaded ?: generate(prefs)
        cached = identity
        return identity
    }

    /** Forget the stored identity (forces a fresh key + re-pairing). */
    fun clear(context: Context) {
        cached = null
        try {
            encryptedPrefs(context).edit()
                .remove(KEY_PRIVATE).remove(KEY_CERT).apply()
        } catch (_: Exception) {
        }
    }

    private fun generate(
        prefs: android.content.SharedPreferences
    ): Pair<PrivateKey, Certificate> {
        ensureProvider()
        val kpg = KeyPairGenerator.getInstance("RSA", "BC")
        kpg.initialize(2048, SecureRandom())
        val kp = kpg.generateKeyPair()
        val now = Date()
        // Ten years: the certificate only has to outlive the pairing.
        val until = Date(now.time + 10L * 365 * 24 * 3600 * 1000)
        val builder = JcaX509v3CertificateBuilder(
            X500Name("CN=Call Recorder"),
            BigInteger(64, SecureRandom()),
            now, until,
            X500Name("CN=Call Recorder"),
            kp.public
        )
        val cert = JcaX509CertificateConverter().setProvider("BC")
            .getCertificate(
                builder.build(
                    JcaContentSignerBuilder("SHA256withRSA")
                        .setProvider("BC").build(kp.private)
                )
            )
        prefs.edit()
            .putString(KEY_PRIVATE, Base64.encodeToString(kp.private.encoded, Base64.NO_WRAP))
            .putString(KEY_CERT, Base64.encodeToString(cert.encoded, Base64.NO_WRAP))
            .apply()
        return kp.private to cert
    }

    private fun encryptedPrefs(context: Context) =
        EncryptedSharedPreferences.create(
            context, PREFS,
            MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
}
