package com.callrecorder.app.recording

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.callrecorder.app.R
import com.callrecorder.app.security.CryptoManager
import java.io.File
import java.util.UUID

/**
 * Foreground service that does the actual recording.
 *
 * Audio source order (first one that works wins — Android blocks VOICE_CALL
 * on many modern Samsung / Xiaomi devices, so we fall back gracefully):
 *   1. VOICE_CALL      — direct line audio, best for SIM calls when allowed
 *   2. VOICE_COMMUNICATION — mic + speaker, best for VoIP calls
 *   3. MIC             — last resort, still captures both sides via speaker
 *
 * No beep and no announcement is played (per owner instruction).
 * The service shows only a minimal silent foreground notification to the
 * OWNER of the phone, as Android requires for foreground services.
 */
class RecordingService : Service() {

    companion object {
        const val ACTION_START = "com.callrecorder.app.START"
        const val ACTION_STOP = "com.callrecorder.app.STOP"
        const val EXTRA_NUMBER = "number"
        const val EXTRA_TYPE = "type"
        const val EXTRA_DISPLAY = "display"

        private const val CHANNEL_ID = "recording_service"
        private const val NOTIF_ID = 1001

        @Volatile var isRecording = false
            private set
        @Volatile var currentNumber: String? = null
            private set
        @Volatile var currentType: String? = null
            private set

        fun start(context: Context, number: String?, type: String, display: String?) {
            val intent = Intent(context, RecordingService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_NUMBER, number)
                putExtra(EXTRA_TYPE, type)
                putExtra(EXTRA_DISPLAY, display)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.startService(Intent(context, RecordingService::class.java).apply {
                action = ACTION_STOP
            })
        }
    }

    private var recorder: MediaRecorder? = null
    private var rawFile: File? = null
    private var startedAt = 0L
    private var number: String? = null
    private var type = "SIM"
    private var display = ""

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                if (isRecording) return START_STICKY
                number = intent.getStringExtra(EXTRA_NUMBER)
                type = intent.getStringExtra(EXTRA_TYPE) ?: "SIM"
                display = intent.getStringExtra(EXTRA_DISPLAY) ?: (number ?: type)
                startRecording()
            }
            ACTION_STOP -> stopRecording()
        }
        return START_STICKY
    }

    private fun startRecording() {
        createChannel()
        startForeground(NOTIF_ID, buildNotification())
        startedAt = System.currentTimeMillis()
        rawFile = File(CryptoManager(this).tempDir(), UUID.randomUUID().toString() + ".m4a")

        // Try sources in order until one starts without throwing.
        val sources = listOf(
            MediaRecorder.AudioSource.VOICE_CALL,
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            MediaRecorder.AudioSource.MIC
        )
        var started = false
        for (source in sources) {
            try {
                val rec = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    MediaRecorder(this)
                } else {
                    @Suppress("DEPRECATION") MediaRecorder()
                }
                rec.setAudioSource(source)
                rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                rec.setAudioEncodingBitRate(128_000)
                rec.setAudioSamplingRate(44100)
                rec.setOutputFile(rawFile!!.absolutePath)
                rec.prepare()
                rec.start()
                recorder = rec
                started = true
                break
            } catch (_: Exception) {
                try { recorder?.release() } catch (_: Exception) {}
                recorder = null
            }
        }
        if (!started) {
            stopSelf()
            return
        }
        isRecording = true
        currentNumber = number
        currentType = type
    }

    private fun stopRecording() {
        if (!isRecording) {
            stopSelf()
            return
        }
        val duration = System.currentTimeMillis() - startedAt
        try { recorder?.stop() } catch (_: Exception) {}
        try { recorder?.release() } catch (_: Exception) {}
        recorder = null
        isRecording = false
        currentNumber = null
        currentType = null

        // Encrypt immediately, delete the raw file. Only keep recordings
        // longer than 2 seconds (avoids empty files from missed calls).
        val raw = rawFile
        if (raw != null && raw.exists() && duration > 2000) {
            val crypto = CryptoManager(this)
            val encName = RecordingRepository(this).newFileName()
            val encFile = File(crypto.recordingsDir(), encName)
            if (crypto.encryptFile(raw, encFile)) {
                RecordingRepository(this).add(
                    Recording(
                        id = UUID.randomUUID().toString(),
                        phoneNumber = number ?: "",
                        displayName = display,
                        type = type,
                        startedAt = startedAt,
                        durationMs = duration,
                        fileName = encName
                    )
                )
            }
        } else {
            raw?.delete()
        }
        rawFile = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, "Recording", NotificationManager.IMPORTANCE_LOW
            ).apply { description = "Call Recorder service" }
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Call Recorder")
            .setContentText("Recording in progress")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setOngoing(true)
            .setSilent(true)
            .build()

    override fun onDestroy() {
        if (isRecording) stopRecording()
        super.onDestroy()
    }
}
