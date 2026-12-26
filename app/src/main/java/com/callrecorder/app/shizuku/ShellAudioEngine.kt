package com.callrecorder.app.shizuku

import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecordingConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.Process
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The recording pipeline that runs inside the Shizuku shell process
 * (UID 2000).
 *
 * SIM call: two AudioRecords at once — VOICE_UPLINK (own voice) and
 * VOICE_DOWNLINK (the other party) — interleaved into one stereo AAC
 * file, left = own voice, right = other party.
 *
 * VoIP call: the microphone (own voice) plus a playback-capture sink
 * (the other party, via [PlaybackCapture]), same stereo layout.
 *
 * Why this has to live here: a normal app process is refused
 * CAPTURE_AUDIO_OUTPUT, so VOICE_UPLINK / VOICE_DOWNLINK throw, and
 * the public playback-capture API excludes voice communication. The
 * shell user holds both permissions, so the same code works here.
 *
 * The encoded .m4a is written straight into the file descriptor the
 * app passed in (MediaMuxer over a FileDescriptor), so no audio ever
 * crosses the process boundary as raw data and no shell-side file is
 * left behind.
 *
 * 16 kHz mono per channel: the framework caps system-level capture at
 * 16 kHz, which is still HD voice quality.
 */
class ShellAudioEngine {

    companion object {
        const val SAMPLE_RATE = 16_000
        const val BLOCK_SAMPLES = 320 // 20 ms at 16 kHz
        const val BLOCK_BYTES = BLOCK_SAMPLES * 2 // mono PCM16
        const val STEREO_BLOCK_BYTES = BLOCK_BYTES * 2

        // Hidden framework audio sources (raw ints, not in the SDK).
        const val VOICE_UPLINK = 2
        const val VOICE_DOWNLINK = 3

        // start() error codes (negative).
        const val ERR_NO_CONTEXT = -1
        const val ERR_UPLINK = -2
        const val ERR_DOWNLINK = -3
        const val ERR_PLAYBACK = -4
        const val ERR_MIC = -5
        const val ERR_ENCODER = -6
        const val ERR_START_TIMEOUT = -7
        const val ERR_ALREADY = -8
        const val ERR_READ = -9
        const val ERR_NONE = -10

        private const val SILENCE_AMPLITUDE = 3 // below -80 dBFS: silent
        private const val AAC_BITRATE_STEREO = 96_000
    }

    /** 0 = idle, 1 = capturing, negative = last error code. */
    @Volatile
    var state = 0
        private set

    @Volatile
    var lastError = 0
        private set

    /** Why the shell Context bootstrap failed, if it did (for "ERR -1 ..."). */
    @Volatile
    var contextError: String? = null
        private set

    /**
     * Which start() stage failed with ERR_ENCODER and why, if any
     * (for "ERR -6 <stage>: <exception>"). Diagnostic (1.3.5): the
     * two ERR_ENCODER sites used to swallow the exception, so the
     * shell only printed a bare "ERR -6" and the log could not say
     * which stage failed. Each site now records its stage name and
     * the exact exception class + message here.
     */
    @Volatile
    var stageError: String? = null
        private set

    @Volatile
    var blocksTotal = 0L
        private set

    @Volatile
    var blocksSilentOwn = 0L
        private set

    @Volatile
    var blocksSilentOther = 0L
        private set

    /** Loudest sample seen per channel over the whole capture
     *  (1.4.5 diagnostic): 0 the whole way means the sources
     *  returned zeros from the start, not that the call went quiet. */
    @Volatile
    var peakOwn = 0
        private set

    @Volatile
    var peakOther = 0
        private set

    @Volatile
    var framesDropped = 0L
        private set

    @Volatile
    var encodedBytes = 0L
        private set

    private val active = AtomicBoolean(false)
    private var captureThread: Thread? = null
    private var encoderThread: Thread? = null

    // Left channel = own voice, right channel = other party.
    private var leftRecord: AudioRecord? = null
    private var rightRecord: AudioRecord? = null
    private var playback: PlaybackCapture? = null
    private var leftOk = false
    private var rightOk = false

    private var encoder: MediaCodec? = null
    private var muxer: MediaMuxer? = null
    private var muxerStarted = false
    private var trackIndex = -1
    private var framesFed = 0L

    private val queue = ArrayBlockingQueue<ByteArray>(100) // ~2 s of audio
    private var startLatch = CountDownLatch(1)

    @Volatile
    private var startResult = ERR_NONE

    /**
     * Start capturing. Blocks up to ~3 s until the first audio block is
     * read (or a capture fails), so the caller gets a real result.
     * Returns 0 on success, a negative error code otherwise.
     */
    @Synchronized
    fun start(pfd: ParcelFileDescriptor, mode: Int): Int {
        if (active.get()) return ERR_ALREADY
        state = 0
        lastError = 0
        contextError = null
        stageError = null
        blocksTotal = 0
        blocksSilentOwn = 0
        blocksSilentOther = 0
        peakOwn = 0
        peakOther = 0
        framesDropped = 0
        encodedBytes = 0
        framesFed = 0
        eosSeen = false
        queue.clear()
        startLatch = CountDownLatch(1)
        startResult = ERR_NONE

        // The shell process needs its ActivityThread pieces before any
        // audio API is touched (FakeShellContext depends on it).
        try {
            ShellWorkarounds.apply()
            val shellContext = FakeShellContext.get()
            if (shellContext.baseContext == null) {
                throw IllegalStateException("no system context")
            }
        } catch (e: Throwable) {
            // Keep the reason: without it the shell only prints a bare
            // "ERR -1" and the diagnostics log cannot say why.
            contextError = ShellWorkarounds.lastDetail
                ?: "${e.javaClass.simpleName}: ${e.message}"
            lastError = ERR_NO_CONTEXT
            state = ERR_NO_CONTEXT
            return ERR_NO_CONTEXT
        }

        // Diagnostic (1.4.6): who else is recording RIGHT NOW, before
        // our records open. 1.3.7 is silent on this phone too, so the
        // holder is in the device state — Samsung's built-in
        // recorder is the prime suspect. Printed to stdout so the
        // app's drain thread logs it (live path) and the daemon log
        // carries it (daemon path — same engine). The shell may only
        // see its own configs without MODIFY_AUDIO_SETTINGS; the
        // app-side call in RecordingService is authoritative.
        try {
            val am = FakeShellContext.get()
                .getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            println("REC-CONFIGS ${formatRecordingConfigs(am)}")
            System.out.flush()
        } catch (_: Throwable) {
        }

        val isSim = mode == ShizukuCapture.MODE_SIM
        try {
            if (isSim) {
                leftRecord = openRecord(VOICE_UPLINK)
                leftOk = leftRecord != null
                rightRecord = openRecord(VOICE_DOWNLINK)
                rightOk = rightRecord != null
                if (!leftOk && !rightOk) {
                    cleanupCaptures()
                    lastError = ERR_UPLINK
                    state = ERR_UPLINK
                    return ERR_UPLINK
                }
            } else {
                try {
                    playback = PlaybackCapture().also { it.start() }
                    rightOk = true
                } catch (e: Throwable) {
                    playback = null
                    rightOk = false
                    lastError = ERR_PLAYBACK
                }
                leftRecord = openRecord(MediaRecorder.AudioSource.MIC)
                leftOk = leftRecord != null
                if (!leftOk && !rightOk) {
                    cleanupCaptures()
                    lastError = ERR_MIC
                    state = ERR_MIC
                    return ERR_MIC
                }
            }
        } catch (e: Throwable) {
            cleanupCaptures()
            // Diagnostic (1.3.5): name the stage and the exception —
            // without it the shell only prints a bare "ERR -6".
            stageError = "sources: ${e.javaClass.simpleName}: ${e.message}"
            lastError = ERR_ENCODER
            state = ERR_ENCODER
            return ERR_ENCODER
        }

        // Diagnostic (1.3.5): the codec step and the muxer step used
        // to share one catch that swallowed the exception, so a bare
        // "ERR -6" could not say which of them failed. Split them so
        // each records its stage and the exact exception.
        try {
            val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            val format = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, 2
            )
            format.setInteger(MediaFormat.KEY_BIT_RATE, AAC_BITRATE_STEREO)
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 8192)
            format.setInteger(
                MediaFormat.KEY_AAC_PROFILE,
                MediaCodecInfo.CodecProfileLevel.AACObjectLC
            )
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            encoder = codec
        } catch (e: Throwable) {
            cleanupCaptures()
            stageError = "codec: ${e.javaClass.simpleName}: ${e.message}"
            lastError = ERR_ENCODER
            state = ERR_ENCODER
            return ERR_ENCODER
        }
        try {
            muxer = MediaMuxer(
                pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
            )
        } catch (e: Throwable) {
            cleanupCaptures()
            try {
                encoder?.release()
            } catch (_: Exception) {
            }
            encoder = null
            stageError = "muxer: ${e.javaClass.simpleName}: ${e.message}"
            lastError = ERR_ENCODER
            state = ERR_ENCODER
            return ERR_ENCODER
        }

        active.set(true)
        state = 1

        encoderThread = Thread({ encoderLoop() }, "shizuku-encoder").apply {
            isDaemon = true
            start()
        }

        // Start the sources BEFORE the capture thread runs: a read on a
        // not-yet-started AudioRecord fails at once, and the capture
        // thread would report the session dead before it ever began.
        try {
            leftRecord?.startRecording()
        } catch (_: Exception) {
            leftOk = false
        }
        try {
            rightRecord?.startRecording()
        } catch (_: Exception) {
            rightOk = false
        }
        if (!leftOk && !rightOk) {
            stop()
            lastError = ERR_READ
            state = ERR_READ
            return ERR_READ
        }

        captureThread = Thread({ captureLoop() }, "shizuku-capture").apply {
            isDaemon = true
            start()
        }

        val started = try {
            startLatch.await(3, TimeUnit.SECONDS)
        } catch (_: Exception) {
            false
        }
        if (!started || startResult != 0) {
            val err = if (startResult != ERR_NONE) startResult else ERR_START_TIMEOUT
            stop()
            lastError = err
            state = err
            return err
        }
        return 0
    }

    /**
     * Stop capturing, finalize the file and release everything.
     * Returns encoded bytes written, or a negative error code.
     */
    @Synchronized
    fun stop(): Long {
        if (!active.getAndSet(false)) return if (state == 1) 0 else state.toLong()
        // Stopping the records unblocks the capture thread's reads.
        try {
            leftRecord?.stop()
        } catch (_: Exception) {
        }
        try {
            rightRecord?.stop()
        } catch (_: Exception) {
        }
        try {
            playback?.stop()
        } catch (_: Exception) {
        }
        try {
            captureThread?.join(2000)
        } catch (_: Exception) {
        }
        try {
            encoderThread?.join(8000)
        } catch (_: Exception) {
        }
        // If the encoder thread is stuck, force-release from here.
        try {
            encoder?.stop()
        } catch (_: Exception) {
        }
        try {
            encoder?.release()
        } catch (_: Exception) {
        }
        encoder = null
        try {
            if (muxerStarted) muxer?.stop()
        } catch (_: Exception) {
        }
        try {
            muxer?.release()
        } catch (_: Exception) {
        }
        muxer = null
        muxerStarted = false
        cleanupCaptures()
        captureThread = null
        encoderThread = null
        state = 0
        return encodedBytes
    }

    /** One-line status for the diagnostics log. */
    fun statusLine(): String {
        return "blocks=$blocksTotal silentOwn=$blocksSilentOwn " +
            "silentOther=$blocksSilentOther dropped=$framesDropped " +
            "peakOwn=$peakOwn peakOther=$peakOther " +
            "leftOk=$leftOk rightOk=$rightOk err=$lastError"
    }

    /** AudioRecordingConfiguration.getClientPackageName() is @hide — it
     *  exists in AOSP but not in the public SDK stubs (compileSdk 34),
     *  so it is read by reflection. AOSP only fills it in for callers
     *  holding MODIFY_AUDIO_ROUTING (signature|privileged — the shell
     *  user may hold it, a sideloaded app cannot), so it comes back ""
     *  and is logged as "?" then; the session id is the fallback
     *  identifier (public API, always present). Never throws. */
    private fun clientPackageName(c: AudioRecordingConfiguration): String {
        return try {
            val m = AudioRecordingConfiguration::class.java.getMethod("getClientPackageName")
            (m.invoke(c) as? String)?.takeIf { it.isNotEmpty() } ?: "?"
        } catch (_: Throwable) {
            "?"
        }
    }

    /** Active recording configurations (API 29+), formatted for the
     *  shell's REC-CONFIGS stdout line. Never throws. */
    private fun formatRecordingConfigs(am: AudioManager?): String {
        if (am == null) return "n/a (no AudioManager)"
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return "n/a (api<29)"
        return try {
            val configs = am.activeRecordingConfigurations
            if (configs.isEmpty()) return "none"
            "n=${configs.size} " + configs.joinToString(" ") { c ->
                "[pkg=${clientPackageName(c)} src=${recSourceName(c.clientAudioSource)} silenced=${c.isClientSilenced} session=${c.clientAudioSessionId}]"
            }
        } catch (t: Throwable) {
            "error ${t.javaClass.simpleName}: ${t.message}"
        }
    }

    private fun recSourceName(source: Int): String = when (source) {
        MediaRecorder.AudioSource.VOICE_CALL -> "VOICE_CALL"
        VOICE_DOWNLINK -> "VOICE_DOWNLINK"
        VOICE_UPLINK -> "VOICE_UPLINK"
        MediaRecorder.AudioSource.VOICE_COMMUNICATION -> "VOICE_COMMUNICATION"
        MediaRecorder.AudioSource.MIC -> "MIC"
        else -> "UNKNOWN($source)"
    }

    // ---------- capture ----------

    private fun captureLoop() {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        } catch (_: Exception) {
        }
        val leftSamples = ShortArray(BLOCK_SAMPLES)
        val rightSamples = ShortArray(BLOCK_SAMPLES)
        val stereo = ByteArray(STEREO_BLOCK_BYTES)
        var firstBlock = true
        try {
            while (active.get()) {
                val nLeft = readLeft(leftSamples)
                val nRight = readRight(rightSamples)
                if (nLeft < 0 || nRight < 0) {
                    lastError = ERR_READ
                    state = ERR_READ
                    break
                }
                if (nLeft == 0 && nRight == 0) continue
                // Short reads are zero-filled: the channels stay aligned.
                if (nLeft < BLOCK_SAMPLES) leftSamples.fill(0, nLeft, BLOCK_SAMPLES)
                if (nRight < BLOCK_SAMPLES) rightSamples.fill(0, nRight, BLOCK_SAMPLES)
                val peakL = peak(leftSamples)
                val peakR = peak(rightSamples)
                if (peakL < SILENCE_AMPLITUDE) blocksSilentOwn++
                if (peakR < SILENCE_AMPLITUDE) blocksSilentOther++
                if (peakL > peakOwn) peakOwn = peakL
                if (peakR > peakOther) peakOther = peakR
                blocksTotal++
                interleave(leftSamples, rightSamples, stereo)
                if (!queue.offer(stereo.copyOf(), 100, TimeUnit.MILLISECONDS)) {
                    framesDropped++
                }
                if (firstBlock) {
                    firstBlock = false
                    startResult = 0
                    startLatch.countDown()
                }
            }
        } catch (_: InterruptedException) {
            // Stopping: exit quietly.
        } catch (_: Throwable) {
            lastError = ERR_READ
            state = ERR_READ
        } finally {
            if (firstBlock) {
                startResult = lastError.ifZero(ERR_READ)
                startLatch.countDown()
            }
        }
    }

    private fun Int.ifZero(fallback: Int): Int = if (this == 0) fallback else this

    private fun readLeft(buf: ShortArray): Int {
        val rec = leftRecord ?: return 0
        if (!leftOk) return 0
        return try {
            rec.read(buf, 0, BLOCK_SAMPLES, AudioRecord.READ_BLOCKING)
        } catch (_: Exception) {
            -1
        }
    }

    private fun readRight(buf: ShortArray): Int {
        if (playback != null) {
            return try {
                playback!!.read(buf, 0, BLOCK_SAMPLES)
            } catch (_: Exception) {
                -1
            }
        }
        val rec = rightRecord ?: return 0
        if (!rightOk) return 0
        return try {
            rec.read(buf, 0, BLOCK_SAMPLES, AudioRecord.READ_BLOCKING)
        } catch (_: Exception) {
            -1
        }
    }

    private fun peak(samples: ShortArray): Int {
        var p = 0
        for (s in samples) {
            val a = if (s < 0) -s.toInt() else s.toInt()
            if (a > p) p = a
        }
        return p
    }

    /** Stereo interleave: left = own voice, right = other party. */
    private fun interleave(left: ShortArray, right: ShortArray, out: ByteArray) {
        val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until BLOCK_SAMPLES) {
            bb.putShort(left[i])
            bb.putShort(right[i])
        }
    }

    // ---------- encode ----------

    private fun encoderLoop() {
        val codec = encoder ?: return
        val info = MediaCodec.BufferInfo()
        try {
            while (active.get() || queue.isNotEmpty()) {
                val block = queue.poll(100, TimeUnit.MILLISECONDS) ?: continue
                feedEncoder(codec, info, block)
            }
            finishEncoder(codec, info)
        } catch (_: Throwable) {
            // Encoder failure mid-call: the file is finalized as-is.
        } finally {
            try {
                if (muxerStarted) muxer?.stop()
            } catch (_: Exception) {
            }
            try {
                muxer?.release()
            } catch (_: Exception) {
            }
            muxer = null
            muxerStarted = false
            try {
                codec.stop()
            } catch (_: Exception) {
            }
            try {
                codec.release()
            } catch (_: Exception) {
            }
            if (encoder === codec) encoder = null
        }
    }

    private fun feedEncoder(codec: MediaCodec, info: MediaCodec.BufferInfo, pcm: ByteArray) {
        var offset = 0
        while (offset < pcm.size) {
            drainOutput(codec, info, waitForEos = false)
            val index = waitForInputBuffer(codec, info)
            if (index < 0) return
            val input = codec.getInputBuffer(index) ?: return
            input.clear()
            val chunk = minOf(pcm.size - offset, input.remaining())
            input.put(pcm, offset, chunk)
            val ptsUs = framesFed * 1_000_000L / SAMPLE_RATE
            framesFed += (chunk / 4).toLong() // stereo frame = 4 bytes
            codec.queueInputBuffer(index, 0, chunk, ptsUs, 0)
            offset += chunk
        }
        drainOutput(codec, info, waitForEos = false)
    }

    private fun finishEncoder(codec: MediaCodec, info: MediaCodec.BufferInfo) {
        val index = waitForInputBuffer(codec, info)
        if (index >= 0) {
            codec.queueInputBuffer(
                index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM
            )
        }
        val deadline = System.currentTimeMillis() + 5000
        while (System.currentTimeMillis() < deadline) {
            drainOutput(codec, info, waitForEos = true)
            if (eosSeen) return
        }
    }

    @Volatile
    private var eosSeen = false

    private fun waitForInputBuffer(codec: MediaCodec, info: MediaCodec.BufferInfo): Int {
        var waited = 0
        while (waited < 2000) {
            val index = codec.dequeueInputBuffer(1000)
            if (index >= 0) return index
            drainOutput(codec, info, waitForEos = false)
            waited++
        }
        return -1
    }

    private fun drainOutput(codec: MediaCodec, info: MediaCodec.BufferInfo, waitForEos: Boolean) {
        // Bound the EOS wait: a codec that never signals end-of-stream
        // must not trap this thread forever (the caller also has a
        // deadline, but it cannot help while stuck inside this loop).
        val deadlineMs = if (waitForEos) System.currentTimeMillis() + 5000 else 0L
        while (true) {
            val outIndex = codec.dequeueOutputBuffer(info, 1000)
            when (outIndex) {
                MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (waitForEos) {
                        if (System.currentTimeMillis() >= deadlineMs) return
                        continue
                    }
                    return
                }
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    if (!muxerStarted) {
                        trackIndex = muxer?.addTrack(codec.outputFormat) ?: -1
                        try {
                            muxer?.start()
                            muxerStarted = true
                        } catch (_: Exception) {
                        }
                    }
                }
                else -> {
                    if (outIndex < 0) continue
                    try {
                        val out = codec.getOutputBuffer(outIndex)
                        if (out != null && info.size > 0 &&
                            info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 &&
                            muxerStarted && trackIndex >= 0
                        ) {
                            encodedBytes += info.size.toLong()
                            muxer?.writeSampleData(trackIndex, out, info)
                        }
                    } finally {
                        codec.releaseOutputBuffer(outIndex, false)
                    }
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                        eosSeen = true
                        return
                    }
                }
            }
        }
    }

    // ---------- helpers ----------

    private fun openRecord(source: Int): AudioRecord? {
        return try {
            val builder = AudioRecord.Builder()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                builder.setContext(FakeShellContext.get())
            }
            // A privacy-sensitive mic source is treated specially by the
            // framework; the shell capture wants the raw stream. API 30+.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                (source == MediaRecorder.AudioSource.MIC ||
                    source == MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            ) {
                builder.setPrivacySensitive(false)
            }
            builder.setAudioSource(source)
            builder.setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .build()
            )
            val min = AudioRecord.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (min > 0) builder.setBufferSizeInBytes(8 * min)
            val rec = builder.build()
            if (rec.state != AudioRecord.STATE_INITIALIZED) null else rec
        } catch (_: Exception) {
            null
        }
    }

    private fun cleanupCaptures() {
        try {
            leftRecord?.release()
        } catch (_: Exception) {
        }
        leftRecord = null
        try {
            rightRecord?.release()
        } catch (_: Exception) {
        }
        rightRecord = null
        try {
            playback?.stop()
        } catch (_: Exception) {
        }
        playback = null
    }
}
