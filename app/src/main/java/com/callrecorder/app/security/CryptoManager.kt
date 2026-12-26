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
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

// File-level constants (1.4.4 fix): the build reported
// `Unresolved reference 'Companion'` for this file, so the
// companion object is gone — the constants live at file scope
// now. Same values, same visibility (private to this file).
private const val KEYSTORE = "AndroidKeyStore"
private const val ALIAS = "call_recorder_key"
private const val TRANSFORMATION = "AES/GCM/NoPadding"
private const val IV_SIZE = 12
private const val TAG_BITS = 128

// Streaming self-test guard (1.4.5): run once per process.
private val streamingSelfTestDone = AtomicBoolean(false)

/** First index where two arrays differ; -1 when identical; the
 *  common length when one is a prefix of the other. Shared with
 *  the round-trip check in RecordingImporter. */
internal fun firstDiffIndex(a: ByteArray, b: ByteArray): Int {
    val n = minOf(a.size, b.size)
    for (i in 0 until n) if (a[i] != b[i]) return i
    return if (a.size == b.size) -1 else n
}

/**
 * AES-256-GCM, key lives in the Android Keystore (never in code, never in a file).
 * File format: [12-byte IV][ciphertext + 16-byte GCM tag].
 * Raw (unencrypted) audio is never left on disk: the recorder writes a temp
 * file, it is encrypted immediately on stop, then the temp file is deleted.
 */
class CryptoManager(private val context: Context) {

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
            val entry = ks.getEntry(ALIAS, null)
            if (entry == null) {
                // No key yet (first use): generate one.
                return generateKey()
            }
            val key = (entry as? KeyStore.SecretKeyEntry)?.secretKey
            if (key != null) return key
            // 1.4.5: an entry exists but it is not a usable secret
            // key. The old code fell through to generateKey() here
            // with no log and no delete — a silent key replacement
            // between an encrypt and a decrypt would make every
            // stored file undecryptable (and the round-trip check
            // fail) with nothing in the log naming it. Say so.
            Diagnostics.log(context, "crypto", "keystore entry unusable (${entry.javaClass.simpleName}), deleting and regenerating key")
            deleteKeyEntry()
            return generateKey()
        } catch (e: Exception) {
            Diagnostics.log(context, "crypto", "keystore read failed (${e.javaClass.simpleName}: ${e.message}), deleting entry and regenerating key")
            deleteKeyEntry()
            return generateKey()
        }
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
     * success. Streams in 64 KB chunks: the old version read the whole
     * file into memory (input.readBytes() + doFinal on the full array),
     * so an 83 MB orphan needed >250 MB of heap and died with
     * OutOfMemoryError on every launch (2026-12-25 log: 44/83/57 MB
     * allocations, heap limit 256 MB). Streaming keeps memory bounded
     * (~64 KB) no matter the file size. The output format is unchanged:
     * [12-byte IV][ciphertext + 16-byte GCM tag], so existing decrypt
     * code reads it as before. On failure the raw file is deliberately
     * left in place: the orphan recovery sweep picks it up on the next
     * launch. (1.1.7: run #26 published version.json + the debug APK
     * but the release APK upload missed, so this commit re-triggers
     * the workflow.)
     */
    fun encryptFile(input: File, output: File): Boolean {
        val iv = ByteArray(IV_SIZE).also { SecureRandom().nextBytes(it) }
        val ok = try {
            encryptFileStream(input, output, iv, getOrCreateKey())
        } catch (e: Exception) {
            // The stored key may exist but be unusable (Cipher.init or
            // doFinal rejects it). Regenerate once and retry from the
            // start — the stream re-reads the input, and the partial
            // output is deleted first.
            Diagnostics.log(context, "encrypt", "ENCRYPT FAILED ${input.name} (${e.javaClass.simpleName}: ${e.message}), regenerating key and retrying once")
            try { output.delete() } catch (_: Exception) {}
            deleteKeyEntry()
            try {
                encryptFileStream(input, output, iv, generateKey())
            } catch (e2: Exception) {
                Diagnostics.log(context, "encrypt", "ENCRYPT FAILED ${input.name} (${e2.javaClass.simpleName}: ${e2.message})")
                false
            }
        }
        if (!ok) return false
        // Wipe + delete the raw file so no clear audio remains. The
        // wipe is chunked too: the old code allocated one zero array
        // the size of the whole file — the same OOM for a long call.
        try {
            val wipeBuf = ByteArray(64 * 1024)
            FileOutputStream(input).use { out ->
                var remaining = input.length()
                while (remaining > 0) {
                    val n = minOf(wipeBuf.size.toLong(), remaining).toInt()
                    out.write(wipeBuf, 0, n)
                    remaining -= n
                }
            }
        } catch (_: Exception) {
        }
        input.delete()
        return true
    }

    /** One streaming pass: [input] -> [output] with [iv] and [key]. */
    private fun encryptFileStream(input: File, output: File, iv: ByteArray, key: SecretKey): Boolean {
        val cipher = Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        }
        FileInputStream(input).use { fis ->
            FileOutputStream(output).use { fos ->
                fos.write(iv)
                val buf = ByteArray(64 * 1024)
                var n: Int
                while (fis.read(buf).also { n = it } >= 0) {
                    val out = cipher.update(buf, 0, n)
                    if (out != null && out.isNotEmpty()) fos.write(out)
                }
                val tail = cipher.doFinal()
                if (tail != null && tail.isNotEmpty()) fos.write(tail)
            }
        }
        return true
    }

    /** Decrypt [input] into [output] (used only for playback / sharing, into cache). Streams in 64 KB chunks for the same reason as [encryptFile]: a long recording must not be held whole in memory. */
    fun decryptFile(input: File, output: File): Boolean {
        return try {
            FileInputStream(input).use { fis ->
                val iv = ByteArray(IV_SIZE)
                var read = 0
                while (read < IV_SIZE) {
                    val n = fis.read(iv, read, IV_SIZE - read)
                    if (n < 0) return false
                    read += n
                }
                val cipher = Cipher.getInstance(TRANSFORMATION).apply {
                    init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(TAG_BITS, iv))
                }
                FileOutputStream(output).use { fos ->
                    val buf = ByteArray(64 * 1024)
                    var n: Int
                    while (fis.read(buf).also { n = it } >= 0) {
                        val out = cipher.update(buf, 0, n)
                        if (out != null && out.isNotEmpty()) fos.write(out)
                    }
                    val tail = cipher.doFinal()
                    if (tail != null && tail.isNotEmpty()) fos.write(tail)
                }
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Decrypt only the first [maxBytes] of plaintext from [input]
     * (1.4.4 round-trip check). The GCM tag is only verified at
     * doFinal, which a truncated decrypt never reaches — so this
     * cannot prove integrity — but it DOES prove the streaming
     * encrypt wrote the right IV/ciphertext: a broken encrypt
     * (wrong IV, wrong cipher init, swapped chunks) decrypts to
     * garbage instead of the raw prefix. Returns null on any
     * failure. Reads in 64 KB chunks; never holds the whole file.
     */
    fun decryptPrefix(input: File, maxBytes: Int): ByteArray? {
        return try {
            FileInputStream(input).use { fis ->
                val iv = ByteArray(IV_SIZE)
                var read = 0
                while (read < IV_SIZE) {
                    val n = fis.read(iv, read, IV_SIZE - read)
                    if (n < 0) return null
                    read += n
                }
                val cipher = Cipher.getInstance(TRANSFORMATION).apply {
                    init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(TAG_BITS, iv))
                }
                val out = ByteArray(maxBytes)
                var produced = 0
                val buf = ByteArray(64 * 1024)
                // 'n' is the byte count from fis.read(buf) (bytes read, -1 at EOF).
                // It is always overwritten by the read in the loop condition
                // before any use in the body, but kotlinc's definite-assignment
                // analysis rejects it here: the '&&' short-circuit means the
                // assignment is not provably executed. Initialise to 0.
                var n: Int = 0
                while (produced < maxBytes && fis.read(buf).also { n = it } >= 0) {
                    val plain = cipher.update(buf, 0, n) ?: continue
                    val take = minOf(plain.size, maxBytes - produced)
                    plain.copyInto(out, produced, 0, take)
                    produced += take
                }
                out.copyOf(produced)
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Streaming self-test (1.4.5): encrypt a known 200 KB pattern
     * with the streaming file path and decrypt it back (prefix +
     * full file), once per process. The 1.4.4 round-trip check
     * failed on-device with code that reads correct — this names
     * whether the streaming crypto itself is broken (self-test
     * fails) or only the import path is (self-test passes, real
     * check fails). Logs the result with lengths + first-diff.
     */
    fun verifyStreamingRoundTrip(): Boolean {
        if (!streamingSelfTestDone.compareAndSet(false, true)) return true
        val size = 200_000
        val pattern = ByteArray(size) { i -> ((i * 31 + 7) and 0xFF).toByte() }
        val raw = File(context.cacheDir, "crypto-selftest.raw")
        val enc = File(context.cacheDir, "crypto-selftest.enc")
        val dec = File(context.cacheDir, "crypto-selftest.dec")
        return try {
            FileOutputStream(raw).use { it.write(pattern) }
            if (!encryptFile(raw, enc)) {
                Diagnostics.log(context, "crypto", "self-test: streaming round-trip FAIL (encrypt failed)")
                return false
            }
            val prefix = decryptPrefix(enc, 64 * 1024)
            val prefixOk = prefix != null && prefix.contentEquals(pattern.copyOf(64 * 1024))
            val prefixDiff = if (prefix != null) firstDiffIndex(prefix, pattern.copyOf(64 * 1024)) else -1
            val fullOk = decryptFile(enc, dec) && dec.exists() &&
                dec.length() == size.toLong() && dec.readBytes().contentEquals(pattern)
            val ok = prefixOk && fullOk
            Diagnostics.log(
                context, "crypto",
                "self-test: streaming round-trip ${if (ok) "OK" else "FAIL"} " +
                    "(prefixOk=$prefixOk prefixLen=${prefix?.size ?: -1} firstDiff=$prefixDiff fullOk=$fullOk)"
            )
            ok
        } catch (e: Exception) {
            Diagnostics.log(context, "crypto", "self-test: streaming round-trip FAIL (${e.javaClass.simpleName}: ${e.message})")
            false
        } finally {
            try { raw.delete() } catch (_: Exception) {}
            try { enc.delete() } catch (_: Exception) {}
            try { dec.delete() } catch (_: Exception) {}
        }
    }

    fun recordingsDir(): File = File(context.filesDir, "recordings").apply { mkdirs() }
    fun tempDir(): File = File(context.filesDir, "tmp").apply { mkdirs() }
    fun sharedCacheDir(): File = File(context.cacheDir, "shared").apply { mkdirs() }
}
