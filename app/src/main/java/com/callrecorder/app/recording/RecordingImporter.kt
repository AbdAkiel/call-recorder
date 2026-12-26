package com.callrecorder.app.recording

import android.content.Context
import com.callrecorder.app.Diagnostics
import com.callrecorder.app.security.CryptoManager
import com.callrecorder.app.security.firstDiffIndex
import java.io.File
import java.util.UUID

/**
 * The one save path for a finished raw .m4a: encrypt it, add it
 * to the repository and log the result. Used by
 * [RecordingService] (live / Shizuku / mic captures) and by
 * [com.callrecorder.app.adb.DaemonManager] (daemon recordings
 * fetched later) alike, so a daemon recording ends up in the
 * list exactly like a live one.
 *
 * Behaviour, kept identical to the old inline code in
 * RecordingService: recordings of 2 s or less are discarded,
 * an empty or missing raw file is discarded, and a failed
 * encryption leaves the raw file in place (the orphan sweep in
 * MainActivity recovers it later) — the log never claims a save
 * that did not happen.
 */
object RecordingImporter {

    /**
     * Import [rawFile] as a recording. Returns true on success.
     * [sourceLabel] names the capture in the diagnostics log
     * (e.g. "adb-sim", "shizuku-sim", "MIC (1)", "daemon").
     *
     * The whole import is guarded (1.4.1): an unexpected throw
     * here used to escape to the caller — and on the recording
     * start thread (RecordingService.finishStart) there is no
     * catch around the stop path, so one throw killed the whole
     * app at the end of a call. A failed import now only logs.
     */
    fun importRaw(
        context: Context,
        rawFile: File,
        startedAt: Long,
        durationMs: Long,
        type: String,
        phoneNumber: String,
        displayName: String,
        sourceLabel: String
    ): Boolean {
        return try {
            importRawInner(
                context, rawFile, startedAt, durationMs,
                type, phoneNumber, displayName, sourceLabel
            )
        } catch (t: Throwable) {
            Diagnostics.log(
                context, "stop",
                "import FAILED $type recording (${t.javaClass.simpleName}: ${t.message}), source $sourceLabel"
            )
            false
        }
    }

    private fun importRawInner(
        context: Context,
        rawFile: File,
        startedAt: Long,
        durationMs: Long,
        type: String,
        phoneNumber: String,
        displayName: String,
        sourceLabel: String
    ): Boolean {
        if (!rawFile.exists() || rawFile.length() == 0L || durationMs <= 2000) {
            try {
                rawFile.delete()
            } catch (_: Exception) {
            }
            Diagnostics.log(
                context, "stop",
                "discarded $type recording, ${durationMs}ms, source $sourceLabel"
            )
            return false
        }
        val crypto = CryptoManager(context)
        val encName = RecordingRepository(context).newFileName()
        val encFile = File(crypto.recordingsDir(), encName)
        val rawSize = try {
            rawFile.length()
        } catch (_: Exception) {
            -1L
        }
        // Round-trip check (1.4.4): capture the raw prefix BEFORE
        // encryptFile — it wipes and deletes the raw file — then
        // compare it with the decrypted prefix of the stored file.
        // The 1.4.2 streaming encrypt was never proven on-device;
        // a mismatch names it as the cause in the next log.
        // 1.4.5: read the prefix fully — a single read() is not
        // guaranteed to fill the buffer, and a short prefix would
        // fail the round-trip check even with correct crypto.
        val rawPrefix: ByteArray? = try {
            val buf = ByteArray(64 * 1024)
            java.io.FileInputStream(rawFile).use { fis ->
                var read = 0
                while (read < buf.size) {
                    val n = fis.read(buf, read, buf.size - read)
                    if (n < 0) break
                    read += n
                }
                if (read <= 0) byteArrayOf() else buf.copyOf(read)
            }
        } catch (_: Exception) {
            null
        }
        // 1.4.5: prove the streaming crypto on a known input once
        // per process (see CryptoManager.verifyStreamingRoundTrip).
        crypto.verifyStreamingRoundTrip()
        if (crypto.encryptFile(rawFile, encFile)) {
            try {
                val decrypted = crypto.decryptPrefix(encFile, 64 * 1024)
                val ok = rawPrefix != null && decrypted != null &&
                    decrypted.contentEquals(rawPrefix)
                // 1.4.5: name HOW it mismatches — lengths and the
                // first differing byte. A length shortfall points at
                // the streaming chunking; a diff at offset 0 at the
                // IV/key; a diff later at a chunk boundary.
                val firstDiff = if (rawPrefix != null && decrypted != null) {
                    firstDiffIndex(rawPrefix, decrypted)
                } else -1
                Diagnostics.log(
                    context, "save",
                    "decrypt round-trip prefix ${if (ok) "OK" else "MISMATCH"} for $encName " +
                        "(rawLen=${rawPrefix?.size ?: -1} decLen=${decrypted?.size ?: -1} firstDiff=$firstDiff)"
                )
            } catch (_: Exception) {
            }
            RecordingRepository(context).add(
                Recording(
                    id = UUID.randomUUID().toString(),
                    phoneNumber = phoneNumber,
                    displayName = displayName,
                    type = type,
                    startedAt = startedAt,
                    durationMs = durationMs,
                    fileName = encName
                )
            )
            val count = try {
                RecordingRepository(context).loadAll().size
            } catch (_: Exception) {
                -1
            }
            Diagnostics.log(
                context, "stop",
                "saved $type recording, ${durationMs}ms, raw=${rawSize}B, " +
                    "repo=$count, source $sourceLabel"
            )
            return true
        }
        Diagnostics.log(
            context, "stop",
            "ENCRYPT FAILED $type recording, ${durationMs}ms, " +
                "raw=${rawSize}B, source $sourceLabel"
        )
        return false
    }
}
