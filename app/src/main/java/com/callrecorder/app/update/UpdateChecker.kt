package com.callrecorder.app.update

import android.app.Activity
import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.callrecorder.app.BuildConfig
import com.callrecorder.app.R
import org.json.JSONObject
import java.net.URL

/**
 * In-app updates: the app checks a small version.json file served at a
 * direct public URL (no GitHub page to visit), downloads the new APK
 * itself and opens the installer. Works only when the new APK is signed
 * with the same keystore as the installed one.
 */
data class UpdateInfo(
    val versionCode: Long,
    val versionName: String,
    val apkUrl: String,
    val notes: String
)

object UpdateChecker {

    /** Direct link to version.json, served by the Cloudflare Worker
     *  (it proxies the private repo's latest release, no GitHub login). */
    const val VERSION_URL =
        "https://call-recorder-updates.abdakeel11.workers.dev/version.json"

    private const val APK_NAME = "call-recorder-update.apk"
    private var downloadId: Long = -1L
    private var receiverRegistered = false

    /** Calls [onResult] on the UI thread with the update, or null when there
     *  is no newer version (or the check failed). */
    fun check(context: Context, onResult: (UpdateInfo?) -> Unit) {
        Thread {
            val info = try {
                val conn = URL(VERSION_URL).openConnection()
                conn.connectTimeout = 15000
                conn.readTimeout = 15000
                val text = conn.getInputStream().bufferedReader().readText()
                val json = JSONObject(text)
                val code = json.getLong("versionCode")
                if (code > BuildConfig.VERSION_CODE) {
                    UpdateInfo(
                        versionCode = code,
                        versionName = json.optString("versionName", ""),
                        apkUrl = json.getString("apkUrl"),
                        notes = json.optString("notes", "")
                    )
                } else null
            } catch (_: Exception) {
                null
            }
            if (context is Activity) context.runOnUiThread { onResult(info) }
            else onResult(info)
        }.start()
    }

    /** Download the update APK and open the installer when it finishes. */
    fun downloadAndInstall(context: Context, info: UpdateInfo) {
        if (Build.VERSION.SDK_INT >= 26 &&
            !context.packageManager.canRequestPackageInstalls()
        ) {
            context.startActivity(
                Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${context.packageName}")
                )
            )
            Toast.makeText(
                context,
                context.getString(R.string.update_permission_needed),
                Toast.LENGTH_LONG
            ).show()
            return
        }
        val request = DownloadManager.Request(Uri.parse(info.apkUrl))
            .setTitle(context.getString(R.string.app_name))
            .setDescription(context.getString(R.string.update_downloading))
            .setNotificationVisibility(
                DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
            )
            .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, APK_NAME)
            .setMimeType("application/vnd.android.package-archive")
        val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        downloadId = dm.enqueue(request)
        Toast.makeText(
            context,
            context.getString(R.string.update_downloading),
            Toast.LENGTH_SHORT
        ).show()
        registerReceiver(context.applicationContext)
    }

    private fun registerReceiver(appContext: Context) {
        if (receiverRegistered) return
        receiverRegistered = true
        // Android 14+ requires an exported/not-exported flag for dynamically
        // registered receivers. This one listens for the system
        // DownloadManager's ACTION_DOWNLOAD_COMPLETE broadcast, so it must be
        // exported. ContextCompat applies the flag on all API levels.
        ContextCompat.registerReceiver(
            appContext,
            object : BroadcastReceiver() {
                override fun onReceive(c: Context, intent: Intent) {
                    val id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1)
                    if (id == downloadId) installDownloaded(c, id)
                }
            },
            IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE),
            ContextCompat.RECEIVER_EXPORTED
        )
    }

    private fun installDownloaded(context: Context, id: Long) {
        val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val uri = dm.getUriForDownloadedFile(id) ?: return
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK
            )
        }
        context.startActivity(intent)
    }
}
