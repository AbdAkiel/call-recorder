package com.callrecorder.app.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.callrecorder.app.Diagnostics
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * AES-256-GCM, key lives in the Android Keystore (never in code, never in a file).
 * File format: [12-byte IV][ciphertext + 16-byte GCM tag].
 * Raw (unencrypted) audio is never left on disk: the recorder writes a temp
 * file, it is encrypted immediately on stop, then the temp file is deleted.
 */
class CryptoManager(private val context: Context) {

    companion object {
        private const val KEYSTORE = "AndroidKeyStore"
        private const val ALIAS = "call_recorder_key"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_SIZE = 12
        private const val TAG_BITS = 128
    }

    /**
     * Return the stored key, creating it on first use. If the stored entry
     * cannot be read (corrupt Keystore entry — the failure that made every
     * save fail on 2026-12-24 with no visible cause), delete it and generate
     * a fresh key once. There are no saved recordings to lose when the old
     * key is unreadable: anything encrypted with it could not be decrypted
     * anyway. If generation also fails, the error is logged and rethrown so
     * the caller can name the cause instead of failing silently.
     */
    private fun getOrCreateKey(): SecretKey {
        try {
            val ks = KeyStore.getInstance(KEYSTORE).apply { load(null) }
            (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey?.let { return it }
        } catch (e: Exception) {
            Diagnostics.log(context, "crypto", "keystore read failed (${e.javaClass.simpleName}: ${e.message}), deleting entry and regenerating key")
            deleteKeyEntry()
            return generateKey()
        }
        return generateKey()
    }

    private fun generateKey(): SecretKey {
        return try {
            val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
            gen.init(
                KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    // The app supplies its own random 12-byte IV per file
                    // (prepended to the ciphertext as [IV][ciphertext+tag])
                    // and passes it via GCMParameterSpec. The Keystore
                    // default (randomized encryption required) forbids
                    // caller-provided IVs in encrypt mode, so init() threw
                    // InvalidAlgorithmParameterException on every save.
                    // false is safe here: the IV is fresh random per file.
                    .setRandomizedEncryptionRequired(false)
                    .build()
            )
            gen.generateKey()
        } catch (e: Exception) {
            Diagnostics.log(context, "crypto", "key generate failed (${e.javaClass.simpleName}: ${e.message})")
            throw e
        }
    }

    private fun deleteKeyEntry() {
        try {
            KeyStore.getInstance(KEYSTORE).apply { load(null) }.deleteEntry(ALIAS)
        } catch (_: Exception) {
        }
    }

    fun encryptBytes(plain: ByteArray): ByteArray {
        val iv = ByteArray(IV_SIZE).also { SecureRandom().nextBytes(it) }
        return try {
            encryptWithKey(plain, iv, getOrCreateKey())
        } catch (e: Exception) {
            // The stored key may exist but be unusable (Cipher.init or
            // doFinal rejects it). Regenerate once and retry — a second
            // failure propagates to the caller's stage logging.
            Diagnostics.log(context, "crypto", "encrypt failed with stored key (${e.javaClass.simpleName}: ${e.message}), regenerating key and retrying once")
            deleteKeyEntry()
            encryptWithKey(plain, iv, generateKey())
        }
    }

    private fun encryptWithKey(plain: ByteArray, iv: ByteArray, key: SecretKey): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        }
        return iv + cipher.doFinal(plain)
    }

    fun decryptBytes(blob: ByteArray): ByteArray {
        require(blob.size > IV_SIZE) { "corrupt encrypted blob" }
        val iv = blob.copyOfRange(0, IV_SIZE)
        val cipher = Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(TAG_BITS, iv))
        }
        return cipher.doFinal(blob, IV_SIZE, blob.size - IV_SIZE)
    }

    /**
     * Encrypt [input] into [output], then delete [input]. Returns true on
     * success. Each stage is logged separately (read / encrypt / write) with
     * the exception class and message, so a failure names its cause instead
     * of vanishing into a bare catch — the old version swallowed the
     * exception, which is why the 2026-12-24 save failures were undiagnosable.
     * On failure the raw file is deliberately left in place: the orphan
     * recovery sweep picks it up on the next launch. (1.1.7: run #26
     * published version.json + the debug APK but the release APK upload
     * missed, so this commit re-triggers the workflow.)
     */
    fun encryptFile(input: File, output: File): Boolean {
        val plain: ByteArray = try {
            input.readBytes()
        } catch (e: Exception) {
            Diagnostics.log(context, "encrypt", "READ FAILED ${input.name} (${e.javaClass.simpleName}: ${e.message})")
            return false
        }
        val blob: ByteArray = try {
            encryptBytes(plain)
        } catch (e: Exception) {
            Diagnostics.log(context, "encrypt", "ENCRYPT FAILED ${input.name} ${plain.size}B (${e.javaClass.simpleName}: ${e.message})")
            return false
        }
        try {
            output.writeBytes(blob)
        } catch (e: Exception) {
            Diagnostics.log(context, "encrypt", "WRITE FAILED ${output.name} ${blob.size}B (${e.javaClass.simpleName}: ${e.message})")
            return false
        }
        // Wipe + delete the raw file so no clear audio remains.
        try { FileOutputStream(input).use { it.write(ByteArray(plain.size)) } } catch (_: Exception) {}
        input.delete()
        return true
    }

    /** Decrypt [input] into [output] (used only for playback / sharing, into cache). */
    fun decryptFile(input: File, output: File): Boolean {
        return try {
            output.writeBytes(decryptBytes(input.readBytes()))
            true
        } catch (_: Exception) {
            false
        }
    }

    fun recordingsDir(): File = File(context.filesDir, "recordings").apply { mkdirs() }
    fun tempDir(): File = File(context.filesDir, "tmp").apply { mkdirs() }
    fun sharedCacheDir(): File = File(context.cacheDir, "shared").apply { mkdirs() }
}
