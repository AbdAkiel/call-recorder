package com.callrecorder.app.shizuku

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord

/**
 * Captures what the other party says on a VoIP call (WhatsApp,
 * Telegram, ...) from inside the shell process.
 *
 * The public AudioPlaybackCapture API cannot do this: it only captures
 * USAGE_UNKNOWN / GAME / MEDIA, and call audio is
 * USAGE_VOICE_COMMUNICATION, which is explicitly excluded. The shell
 * user, however, holds CAPTURE_VOICE_COMMUNICATION_OUTPUT, and the
 * lower-level AudioPolicy API — the same one the public API is built
 * on — lets a privileged caller register a mix that taps the voice
 * communication stream and loop it back into an AudioRecord. This is
 * the technique scrcpy uses for audio capture, and the one
 * ShizuCallRecorder uses for VoIP.
 *
 * All of the classes involved (AudioMixingRule, AudioMix, AudioPolicy)
 * are hidden framework APIs, so they are reached by reflection.
 * That is legal here: the Shizuku docs state there are no non-SDK
 * restrictions inside a UserService process.
 *
 * The mix also matches USAGE_MEDIA (harmless, covers edge cases) and
 * routes loop-back so playback keeps going to the speaker as well.
 */
@SuppressLint("PrivateApi")
class PlaybackCapture {

    private var recorder: AudioRecord? = null
    private var audioPolicy: Any? = null

    /** Build the policy, register it and start the sink. Throws on failure. */
    fun start() {
        recorder = createSink()
        recorder?.startRecording()
            ?: throw IllegalStateException("AudioRecord sink is null")
    }

    /** Blocking read of PCM16 mono samples. Returns samples read, or < 0 on error. */
    fun read(buf: ShortArray, offset: Int, length: Int): Int {
        val rec = recorder ?: return -1
        return rec.read(buf, offset, length, AudioRecord.READ_BLOCKING)
    }

    fun stop() {
        val rec = recorder
        recorder = null
        try {
            if (rec != null && rec.state == AudioRecord.STATE_INITIALIZED &&
                rec.recordingState == AudioRecord.RECORDSTATE_RECORDING
            ) {
                rec.stop()
            }
        } catch (_: Exception) {
        } finally {
            try {
                rec?.release()
            } catch (_: Exception) {
            }
            unregisterPolicy()
        }
    }

    private fun createSink(): AudioRecord {
        try {
            // ---- AudioMixingRule: which streams to tap ----
            val ruleClass = Class.forName("android.media.audiopolicy.AudioMixingRule")
            val ruleBuilderClass =
                Class.forName("android.media.audiopolicy.AudioMixingRule\$Builder")
            val ruleBuilder = ruleBuilderClass.getConstructor().newInstance()

            val mixRolePlayers = ruleClass.getField("MIX_ROLE_PLAYERS").getInt(null)
            ruleBuilderClass.getMethod(
                "setTargetMixRole", Int::class.javaPrimitiveType
            ).invoke(ruleBuilder, mixRolePlayers)

            val ruleMatchUsage = ruleClass.getField("RULE_MATCH_ATTRIBUTE_USAGE").getInt(null)
            val addMixRule = ruleBuilderClass.getMethod(
                "addMixRule", Int::class.javaPrimitiveType, Any::class.java
            )
            // The other party's voice on a call.
            addMixRule.invoke(
                ruleBuilder, ruleMatchUsage,
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).build()
            )
            // Media usage as well, for edge cases.
            addMixRule.invoke(
                ruleBuilder, ruleMatchUsage,
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA).build()
            )

            // USAGE_VOICE_COMMUNICATION capture needs this flag, and the
            // shell's CAPTURE_VOICE_COMMUNICATION_OUTPUT permission.
            ruleBuilderClass.getMethod(
                "voiceCommunicationCaptureAllowed", Boolean::class.javaPrimitiveType
            ).invoke(ruleBuilder, true)
            // Also capture apps that restrict capture to privileged callers.
            ruleBuilderClass.getMethod(
                "allowPrivilegedPlaybackCapture", Boolean::class.javaPrimitiveType
            ).invoke(ruleBuilder, true)

            val rule = ruleBuilderClass.getMethod("build").invoke(ruleBuilder)

            // ---- AudioMix: format + loop-back routing ----
            val mixClass = Class.forName("android.media.audiopolicy.AudioMix")
            val mixBuilderClass = Class.forName("android.media.audiopolicy.AudioMix\$Builder")
            val mixBuilder = mixBuilderClass
                .getConstructor(ruleClass).newInstance(rule)
            mixBuilderClass.getMethod("setFormat", AudioFormat::class.java).invoke(
                mixBuilder,
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(ShellAudioEngine.SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .build()
            )
            val loopBack = mixClass.getField("ROUTE_FLAG_LOOP_BACK_RENDER").getInt(null)
            mixBuilderClass.getMethod(
                "setRouteFlags", Int::class.javaPrimitiveType
            ).invoke(mixBuilder, loopBack)
            val mix = mixBuilderClass.getMethod("build").invoke(mixBuilder)

            // ---- AudioPolicy: register the mix with the system ----
            val policyClass = Class.forName("android.media.audiopolicy.AudioPolicy")
            val policyBuilderClass =
                Class.forName("android.media.audiopolicy.AudioPolicy\$Builder")
            val policyBuilder = policyBuilderClass
                .getConstructor(android.content.Context::class.java)
                .newInstance(FakeShellContext.get())
            policyBuilderClass.getMethod("addMix", mixClass)
                .invoke(policyBuilder, mix)
            val policy = policyBuilderClass.getMethod("build").invoke(policyBuilder)
            audioPolicy = policy

            val register = AudioManager::class.java.getDeclaredMethod(
                "registerAudioPolicyStatic", policyClass
            ).apply { isAccessible = true }
            val result = register.invoke(null, policy) as Int
            if (result != 0) {
                throw IllegalStateException(
                    "registerAudioPolicyStatic returned $result"
                )
            }

            // ---- The sink: an AudioRecord fed by the mix ----
            val sink = policyClass.getMethod("createAudioRecordSink", mixClass)
                .invoke(policy, mix) as AudioRecord?
                ?: throw IllegalStateException("createAudioRecordSink returned null")
            return sink
        } catch (e: Throwable) {
            unregisterPolicy()
            throw e
        }
    }

    private fun unregisterPolicy() {
        val policy = audioPolicy ?: return
        try {
            val policyClass = Class.forName("android.media.audiopolicy.AudioPolicy")
            val unregister = AudioManager::class.java.getDeclaredMethod(
                "unregisterAudioPolicyAsyncStatic", policyClass
            ).apply { isAccessible = true }
            unregister.invoke(null, policy)
        } catch (_: Exception) {
        } finally {
            audioPolicy = null
        }
    }
}
