package com.callrecorder.app.recording

import android.content.Context
import com.callrecorder.app.Diagnostics
import com.callrecorder.app.security.CryptoManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

data class Recording(
    val id: String,
    val phoneNumber: String,
    val displayName: String,
    val type: String, // SIM / WhatsApp / Telegram / Messenger / ...
    val startedAt: Long,
    val durationMs: Long,
    val fileName: String // UUID only — never the real number/date in the file name
) {
    fun formattedDate(): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(startedAt))

    fun formattedDuration(): String {
        val s = durationMs / 1000
        return "%02d:%02d".format(s / 60, s % 60)
    }
}

/**
 * Metadata is kept in one file inside internal storage (not external, not
 * backed up) and is itself AES-256-GCM encrypted via CryptoManager.
 * Audio files are stored as <uuid>.enc in filesDir/recordings/.
 */
class RecordingRepository(private val context: Context) {

    private val crypto = CryptoManager(context)
    private val metaFile = File(context.filesDir, "recordings_meta.enc")

    companion object {
        /**
         * The orphan sweep runs at most once per process (1.4.2): the
         * old code ran it on every launch and — because it OOMed on
         * huge files — retried the same doomed allocation on every
         * reopen, 6 times in 5 minutes in the 2026-12-25 log.
         */
        private val sweepRun = java.util.concurrent.atomic.AtomicBoolean(false)

        /** Orphans over this size are tmp leftovers, never imported: a
         *  100 MB raw file is a >3 h call, and the streaming encrypt
         *  could handle it — but a file that big in tmp is far more
         *  likely a runaway capture than a call the user wants back.
         *  It is deleted (with a log line), never loaded into memory. */
        private const val MAX_ORPHAN_BYTES = 100L * 1024 * 1024
    }

    fun loadAll(): List<Recording> {
        if (!metaFile.exists()) return emptyList()
        return try {
            val json = String(crypto.decryptBytes(metaFile.readBytes()), Charsets.UTF_8)
            val arr = JSONArray(json)
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                Recording(
                    id = o.getString("id"),
                    phoneNumber = o.optString("phoneNumber", ""),
                    displayName = o.optString("displayName", ""),
                    type = o.optString("type", "SIM"),
                    startedAt = o.getLong("startedAt"),
                    durationMs = o.optLong("durationMs", 0),
                    fileName = o.getString("fileName")
                )
            }.sortedByDescending { it.startedAt }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun add(rec: Recording) {
        val all = loadAll().toMutableList().apply { add(rec) }
        saveAll(all)
    }

    fun delete(rec: Recording) {
        File(crypto.recordingsDir(), rec.fileName).delete()
        saveAll(loadAll().filter { it.id != rec.id })
    }

    fun audioFile(rec: Recording): File = File(crypto.recordingsDir(), rec.fileName)

    fun newFileName(): String = UUID.randomUUID().toString() + ".enc"

    /**
     * Recover raw recordings left in tempDir by a failed save (the encrypt
     * step failed at the end of a call, so the raw .m4a was never deleted).
     * Runs once per launch from MainActivity, on a background thread.
     * Skips the sweep entirely while a call is being recorded, and skips
     * any file modified in the last 60s, so a recording still in progress
     * is never touched. A raw file is deleted only after it was encrypted
     * successfully, exactly like the normal save path. Returns how many
     * recordings were recovered.
     *
     * 1.4.2: the sweep never loads a file whole into memory any more —
     * CryptoManager.encryptFile streams in 64 KB chunks — and a file
     * over 100 MB is deleted as a tmp leftover (logged) instead of
     * being attempted. The per-file catch is Throwable now: the old
     * `catch (Exception)` let OutOfMemoryError escape and kill the
     * sweep on every launch.
     */
    fun recoverOrphanedRecordings(): Int {
        if (!sweepRun.compareAndSet(false, true)) return 0
        if (RecordingService.isRecording) return 0
        val tmp = crypto.tempDir()
        val files = tmp.listFiles()?.filter {
            it.isFile && it.name.endsWith(".m4a") && it.length() > 0 &&
                it.lastModified() < System.currentTimeMillis() - 60_000
        } ?: return 0
        var recovered = 0
        var failed = 0
        for (raw in files) {
            // Capture the timestamp before encrypting: encryptFile deletes
            // the raw file on success, after which lastModified() is 0.
            val startedAt = raw.lastModified()
            // Oversized tmp leftover: delete it (logged) instead of
            // attempting an import — never a recording in the repo.
            if (raw.length() > MAX_ORPHAN_BYTES) {
                val sizeMb = raw.length() / (1024 * 1024)
                val deleted = try { raw.delete() } catch (_: Throwable) { false }
                Diagnostics.log(context, "recover", "orphan ${raw.name} too large (${sizeMb}MB), deleted tmp leftover=$deleted")
                failed++
                continue
            }
            try {
                val encName = newFileName()
                val encFile = File(crypto.recordingsDir(), encName)
                if (crypto.encryptFile(raw, encFile)) {
                    add(
                        Recording(
                            id = UUID.randomUUID().toString(),
                            phoneNumber = "",
                            displayName = "",
                            type = "SIM",
                            startedAt = startedAt,
                            durationMs = 0,
                            fileName = encName
                        )
                    )
                    recovered++
                } else {
                    failed++
                }
            } catch (t: Throwable) {
                Diagnostics.log(context, "recover", "orphan ${raw.name} failed (${t.javaClass.simpleName}: ${t.message})")
                failed++
            }
        }
        if (recovered > 0 || failed > 0) {
            Diagnostics.log(context, "recover", "orphan sweep: recovered=$recovered failed=$failed")
        }
        return recovered
    }

    private fun saveAll(list: List<Recording>) {
        val arr = JSONArray()
        list.forEach { r ->
            arr.put(JSONObject().apply {
                put("id", r.id); put("phoneNumber", r.phoneNumber)
                put("displayName", r.displayName); put("type", r.type)
                put("startedAt", r.startedAt); put("durationMs", r.durationMs)
                put("fileName", r.fileName)
            })
        }
        try {
            metaFile.writeBytes(crypto.encryptBytes(arr.toString().toByteArray(Charsets.UTF_8)))
        } catch (_: Exception) {
        }
    }

    /** Delete recordings older than [days] (0 = disabled). Returns how many were removed. */
    fun pruneOlderThan(days: Int): Int {
        if (days <= 0) return 0
        val cutoff = System.currentTimeMillis() - days * 24L * 60 * 60 * 1000
        val old = loadAll().filter { it.startedAt < cutoff }
        old.forEach { delete(it) }
        return old.size
    }
}
