package com.callrecorder.app.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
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

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return gen.generateKey()
    }

    fun encryptBytes(plain: ByteArray): ByteArray {
        val iv = ByteArray(IV_SIZE).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.ENCRYPT_MODE, getOrCreateKey(), GCMParameterSpec(TAG_BITS, iv))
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

    /** Encrypt [input] into [output], then delete [input]. Returns true on success. */
    fun encryptFile(input: File, output: File): Boolean {
        return try {
            val plain = input.readBytes()
            output.writeBytes(encryptBytes(plain))
            // Wipe + delete the raw file so no clear audio remains.
            try { FileOutputStream(input).use { it.write(ByteArray(plain.size)) } } catch (_: Exception) {}
            input.delete()
            true
        } catch (_: Exception) {
            false
        }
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
