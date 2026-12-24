# Call Recorder - obfuscation / hardening
-keep class com.callrecorder.app.** { *; }
-dontwarn androidx.security.**
-keepattributes *Annotation*
# Keep the accessibility service + receiver names (referenced from the manifest)
-keep public class com.callrecorder.app.voip.VoipAccessibilityService
-keep public class com.callrecorder.app.recording.CallReceiver
-keep public class com.callrecorder.app.recording.RecordingService
