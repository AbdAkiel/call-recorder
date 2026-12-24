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
     */
    fun recoverOrphanedRecordings(): Int {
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
            } catch (e: Exception) {
                Diagnostics.log(context, "recover", "orphan ${raw.name} failed (${e.javaClass.simpleName}: ${e.message})")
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
