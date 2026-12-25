package com.callrecorder.app.shell;

import android.os.Looper;

/**
 * Entry point of the persistent recorder daemon (1.4.0).
 *
 * The app launches this class once, while ADB is available
 * (Wi-Fi connected), with
 *   CLASSPATH=&lt;apk&gt; app_process /system/bin
 *   com.callrecorder.app.shell.DaemonMain
 * through its built-in ADB client — and the shell command that
 * launches it backgrounds it with stdio redirected, so this
 * process is reparented to init and keeps running after the ADB
 * session ends and Wi-Fi goes off:
 *   CLASSPATH="&lt;apk&gt;" app_process /system/bin
 *     com.callrecorder.app.shell.DaemonMain
 *     &lt;/dev/null &gt;&gt;/data/local/tmp/callrec-daemon.log 2&gt;&amp;1 &amp;
 *
 * That is the whole point: unlike the live capture (ShellMain),
 * which is tied to one ADB session and dies with it, this daemon
 * watches call state itself (TelephonyManager for SIM,
 * AudioManager MODE_IN_COMMUNICATION for VoIP), records calls
 * into /data/local/tmp with the same ShellAudioEngine, and the
 * app collects the finished files the next time ADB is
 * available. No second app is involved at any point.
 *
 * The daemon never depends on the live ADB connection: it has no
 * audio socket and reads no stdin. It is stopped by the app
 * writing /data/local/tmp/callrec-daemon.stop (via a shell
 * command while ADB is up); it also exits on its own when the
 * bootstrap fails, so a broken daemon never spins forever.
 * Its liveness is visible through the heartbeat file
 * /data/local/tmp/callrec-daemon.hb (timestamp, updated every
 * ~30 s) and the log /data/local/tmp/callrec-daemon.log.
 */
public class DaemonMain {

    public static void main(String[] args) {
        // Same bootstrap as ShellMain: app_process starts with no
        // Looper on the main thread, but ActivityThread's
        // constructor creates a Handler, which needs one.
        try {
            Looper.prepareMainLooper();
        } catch (Exception ignored) {
            // A Looper is already prepared on this thread.
        }
        DaemonRunner.run();
    }
}
