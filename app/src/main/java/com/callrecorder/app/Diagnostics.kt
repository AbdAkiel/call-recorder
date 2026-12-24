package com.callrecorder.app

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Tiny append-only diagnostics log in internal storage. It never leaves
 * the phone unless the user shares it from Settings. It exists so a missed
 * recording can be explained from facts (which step failed and why)
 * instead of guessing.
 */
object Diagnostics {
    private const val NAME = "diagnostics.txt"
    private const val MAX_BYTES = 200 * 1024L

    fun file(context: Context): File {
        val dir = File(context.cacheDir, "shared").apply { mkdirs() }
        return File(dir, NAME)
    }

    @Synchronized
    fun log(context: Context, tag: String, msg: String) {
        try {
            val f = file(context)
            if (f.exists() && f.length() > MAX_BYTES) f.writeText("")
            val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
            f.appendText("[$ts] $tag: $msg\n")
        } catch (_: Exception) {
        }
    }
}
