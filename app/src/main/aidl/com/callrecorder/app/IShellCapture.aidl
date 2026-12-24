package com.callrecorder.app;

import android.os.ParcelFileDescriptor;

/**
 * Runs inside the Shizuku shell process (UID 2000), which holds
 * CAPTURE_AUDIO_OUTPUT and CAPTURE_VOICE_COMMUNICATION_OUTPUT — the
 * permissions a normal app can never get, and the only way to capture
 * the other party's voice on this phone.
 *
 * The app opens the output file and passes its descriptor; the shell
 * process owns capture + AAC encoding + muxing for the whole call, and
 * writes the finished .m4a straight into the app's file. The shell
 * process can never open the file by path (it is inside the app's
 * private storage), which is why the descriptor is passed instead.
 */
interface IShellCapture {

    /**
     * Start capturing into [outputFile].
     * mode: 1 = SIM call (stereo: own voice + other party),
     *       2 = VoIP call (stereo: microphone + playback capture).
     * Returns 0 on success, a negative error code otherwise.
     */
    int startCapture(in ParcelFileDescriptor outputFile, int mode) = 1;

    /**
     * Stop capturing and finalize the file.
     * Returns the number of encoded bytes written, or a negative
     * error code.
     */
    long stopCapture() = 2;

    /** 0 = idle, 1 = capturing, negative = last error code. */
    int getState() = 3;

    /** Short human-readable status line for the diagnostics log. */
    String getStatus() = 4;

    /** Called by Shizuku when the service must die. Must exit the process. */
    void destroy() = 16777114;
}
