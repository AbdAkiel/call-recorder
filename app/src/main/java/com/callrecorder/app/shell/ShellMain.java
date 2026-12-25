package com.callrecorder.app.shell;

import android.os.Looper;
import android.os.ParcelFileDescriptor;
import com.callrecorder.app.shizuku.ShellAudioEngine;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.Socket;

/**
 * Entry point of the recording engine when it runs in the ADB shell
 * process (UID 2000).
 *
 * The app launches this class with
 *   CLASSPATH=&lt;apk&gt; app_process /system/bin
 *   com.callrecorder.app.shell.ShellMain &lt;audioPort&gt; &lt;mode&gt;
 * through its built-in ADB client — the classic scrcpy/Shizuku
 * pattern. The shell user holds CAPTURE_AUDIO_OUTPUT and
 * CAPTURE_VOICE_COMMUNICATION_OUTPUT, so the same
 * {@link ShellAudioEngine} that ran under Shizuku works here
 * unchanged: SIM = uplink + downlink stereo, VoIP = microphone +
 * playback capture.
 *
 * Protocol with the app (all over stdin/stdout, plus one loopback
 * socket for the audio):
 * - The shell connects to the app's audio socket first, then starts
 *   the engine writing the encoded .m4a into it (via
 *   ParcelFileDescriptor.fromSocket).
 * - On success it prints "READY" on stdout; on failure "ERR &lt;code&gt;"
 *   and exits(1).
 * - It then blocks reading stdin: the app writes "stop" when the call
 *   ends (stdin EOF means the same). It stops the engine, prints the
 *   "DONE ..." status line, closes the socket and exits(0).
 *
 * The .m4a is streamed live; the app writes it straight into its
 * temp file, so no shell-side file is left behind.
 */
public class ShellMain {

    public static void main(String[] args) {
        // app_process starts with no Looper on the main thread, but
        // ActivityThread's constructor creates a Handler, which needs
        // one — without this, ShellWorkarounds cannot build an
        // ActivityThread at all and the engine fails with ERR -1 (no
        // system context). scrcpy's server does the same prepare here.
        try {
            Looper.prepareMainLooper();
        } catch (Exception ignored) {
            // A Looper is already prepared on this thread.
        }
        if (args.length < 2) {
            System.err.println("usage: ShellMain <audioPort> <mode>");
            System.exit(2);
        }
        final int audioPort;
        final int mode;
        try {
            audioPort = Integer.parseInt(args[0]);
            mode = Integer.parseInt(args[1]);
        } catch (NumberFormatException e) {
            System.err.println("ERR bad-args");
            System.exit(2);
            return;
        }

        Socket socket = null;
        for (int i = 0; i < 30 && socket == null; i++) {
            try {
                socket = new Socket("127.0.0.1", audioPort);
            } catch (Exception e) {
                try {
                    Thread.sleep(100);
                } catch (InterruptedException ie) {
                    break;
                }
            }
        }
        if (socket == null) {
            System.out.println("ERR no-audio-socket");
            System.out.flush();
            System.exit(1);
        }

        ShellAudioEngine engine = new ShellAudioEngine();
        try {
            ParcelFileDescriptor pfd = ParcelFileDescriptor.fromSocket(socket);
            int rc = engine.start(pfd, mode);
            if (rc != 0) {
                // Include the bootstrap detail (e.g. why no system
                // Context) so the app's diagnostics log names the
                // cause instead of a bare "ERR -1".
                String detail = engine.getContextError();
                // Diagnostic (1.3.5): an encoder-stage failure also
                // prints its stage + exception, not a bare "ERR -6".
                if (detail == null) detail = engine.getStageError();
                System.out.println("ERR " + rc + (detail != null ? " " + detail : ""));
                System.out.flush();
                System.exit(1);
            }
            System.out.println("READY");
            System.out.flush();

            BufferedReader in =
                    new BufferedReader(new InputStreamReader(System.in));
            String line;
            while ((line = in.readLine()) != null) {
                if (line.trim().equals("stop")) break;
            }

            long bytes = engine.stop();
            System.out.println("DONE bytes=" + bytes + " " + engine.statusLine());
            System.out.flush();
        } catch (Throwable t) {
            try {
                System.out.println("ERR " + t);
                System.out.flush();
            } catch (Exception ignored) {
            }
            try {
                engine.stop();
            } catch (Exception ignored) {
            }
            System.exit(1);
        } finally {
            try {
                socket.close();
            } catch (Exception ignored) {
            }
        }
        System.exit(0);
    }
}
