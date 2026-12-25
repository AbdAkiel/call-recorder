package com.callrecorder.app.shell;

import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import com.callrecorder.app.shizuku.ShellAudioEngine;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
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
 *   the engine writing the encoded .m4a into a seekable temp file
 *   in /data/local/tmp (see below).
 * - On success it prints "READY" on stdout; on failure "ERR &lt;code&gt;"
 *   and exits(1).
 * - It then blocks reading stdin: the app writes "stop" when the call
 *   ends (stdin EOF means the same). It stops the engine, streams
 *   the finished .m4a over the audio socket, prints the "DONE ..."
 *   status line, closes the socket and exits(0). The temp file is
 *   deleted before exit, so no shell-side file is left behind.
 *
 * Why the temp file: MediaMuxer needs a SEEKABLE file descriptor —
 * the MPEG-4 writer seeks back to write the moov box. The first
 * version passed ParcelFileDescriptor.fromSocket(socket) straight
 * into the engine, so muxer creation failed with
 * "IllegalArgumentException: Muxer creation failed" (a socket fd
 * fails lseek with ESPIPE). The Shizuku path never hit this because
 * it passes a real file fd opened by the app. The MP4 is therefore
 * written to a real file here and streamed to the app only after
 * the engine finalizes it; the app receives the exact same bytes,
 * just after "stop" instead of live during the call.
 */
public class ShellMain {

    private static void cleanup(
            File tempFile, ParcelFileDescriptor pfd, Socket socket) {
        // System.exit() skips finally blocks, so every exit path
        // calls this explicitly before exiting.
        try {
            if (pfd != null) pfd.close();
        } catch (Exception ignored) {
        }
        try {
            if (socket != null) socket.close();
        } catch (Exception ignored) {
        }
        try {
            if (tempFile != null) tempFile.delete();
        } catch (Exception ignored) {
        }
        // Daemon coordination (1.4.0): the live lock tells the
        // persistent daemon a live capture is running, so it never
        // records the same call twice. Always removed on exit.
        try {
            new File("/data/local/tmp/callrec-live.lock").delete();
        } catch (Exception ignored) {
        }
    }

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
        File tempFile = null;
        ParcelFileDescriptor pfd = null;
        try {
            // Daemon coordination (1.4.0): claim the live lock BEFORE
            // the engine starts, so the daemon sees it and yields.
            // cleanup() removes it on every exit path.
            try {
                new File("/data/local/tmp/callrec-live.lock").createNewFile();
            } catch (Exception ignored) {
            }
            // Seekable temp file for the muxer (see class comment).
            // /data/local/tmp is the shell user's scratch dir.
            tempFile = new File("/data/local/tmp",
                    "callrec-" + Process.myPid() + "-" + System.nanoTime() + ".m4a");
            pfd = ParcelFileDescriptor.open(tempFile,
                    ParcelFileDescriptor.MODE_READ_WRITE
                            | ParcelFileDescriptor.MODE_CREATE
                            | ParcelFileDescriptor.MODE_TRUNCATE);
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
                cleanup(tempFile, pfd, socket);
                System.exit(1);
                return;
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
            // The muxer has released the file; close our descriptor
            // before reading the finished file back.
            try {
                pfd.close();
            } catch (Exception ignored) {
            }
            pfd = null;
            // Stream the finished .m4a to the app over the audio
            // socket; the app's reader gets EOF when we close it.
            OutputStream out = socket.getOutputStream();
            FileInputStream fis = new FileInputStream(tempFile);
            byte[] buf = new byte[8192];
            int n;
            while ((n = fis.read(buf)) >= 0) out.write(buf, 0, n);
            out.flush();
            fis.close();
            // Diagnostic (1.3.7): the temp file's length is the ground
            // truth — the app compares it with the bytes it received.
            // A 0-byte file here means the engine never wrote, not a
            // transfer failure.
            System.out.println("DONE bytes=" + bytes + " file=" + tempFile.length()
                    + " " + engine.statusLine());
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
            cleanup(tempFile, pfd, socket);
            System.exit(1);
            return;
        }
        cleanup(tempFile, pfd, socket);
        System.exit(0);
    }
}
