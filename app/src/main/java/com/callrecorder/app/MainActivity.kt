package com.callrecorder.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.fragment.app.FragmentActivity
import com.callrecorder.app.recording.Recording
import com.callrecorder.app.recording.RecordingRepository
import com.callrecorder.app.recording.RecordingService
import com.callrecorder.app.security.CryptoManager
import com.callrecorder.app.security.LockManager
import java.io.File

class MainActivity : FragmentActivity() {

    companion object {
        const val TELEGRAM_URL = "https://t.me/DramaBySyria"
    }

    private lateinit var lock: LockManager
    private lateinit var repo: RecordingRepository
    private lateinit var crypto: CryptoManager

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { /* result handled on next refresh; UI shows status */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Anti-screenshot / anti-recording of the app itself + hidden in recents.
        window.setFlags(
            WindowManager.LayoutParams.FLAG_SECURE,
            WindowManager.LayoutParams.FLAG_SECURE
        )
        lock = LockManager(this)
        repo = RecordingRepository(this)
        crypto = CryptoManager(this)
        repo.pruneOlderThan(lock.autoDeleteDays)

        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                AppRoot()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // Refresh is driven by state in AppRoot via a tick; nothing needed here.
    }

    // ---------- helpers used by the UI ----------

    private fun requestPermissions() {
        val perms = mutableListOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.READ_CALL_LOG,
            Manifest.permission.READ_CONTACTS
        )
        if (Build.VERSION.SDK_INT >= 33) perms += Manifest.permission.POST_NOTIFICATIONS
        permissionLauncher.launch(perms.toTypedArray())
    }

    private fun hasAllPermissions(): Boolean {
        val needed = listOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.READ_CALL_LOG,
            Manifest.permission.READ_CONTACTS
        )
        return needed.all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun openBatterySettings() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            try {
                startActivity(
                    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                        data = Uri.parse("package:$packageName")
                    }
                )
            } catch (_: Exception) {
                Toast.makeText(this, "Allow battery optimisation exception manually", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun openAccessibilitySettings() {
        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
    }

    private fun openTelegram() {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(TELEGRAM_URL)))
        } catch (_: Exception) {
            Toast.makeText(this, TELEGRAM_URL, Toast.LENGTH_LONG).show()
        }
    }

    private fun showBiometric(onSuccess: () -> Unit) {
        val prompt = BiometricPrompt(
            this,
            ContextCompat.getMainExecutor(this),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    onSuccess()
                }
                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    Toast.makeText(this@MainActivity, errString, Toast.LENGTH_SHORT).show()
                }
            }
        )
        prompt.authenticate(
            BiometricPrompt.PromptInfo.Builder()
                .setTitle("Call Recorder")
                .setSubtitle("Unlock with fingerprint")
                .setNegativeButtonText("Use PIN")
                .build()
        )
    }

    // ---------- UI ----------

    @Composable
    private fun AppRoot() {
        var unlocked by remember { mutableStateOf(!lock.isPinSet()) }
        var pinInput by remember { mutableStateOf("") }
        var pinError by remember { mutableStateOf(false) }
        var recordings by remember { mutableStateOf(repo.loadAll()) }
        var playingId by remember { mutableStateOf<String?>(null) }
        var showSettings by remember { mutableStateOf(false) }
        var showDelete by remember { mutableStateOf<Recording?>(null) }
        var mediaPlayer by remember { mutableStateOf<MediaPlayer?>(null) }

        fun refresh() { recordings = repo.loadAll() }

        fun stopPlayback() {
            try { mediaPlayer?.stop() } catch (_: Exception) {}
            try { mediaPlayer?.release() } catch (_: Exception) {}
            mediaPlayer = null
            playingId = null
        }

        fun play(rec: Recording) {
            if (playingId == rec.id) { stopPlayback(); return }
            stopPlayback()
            val tmp = File(crypto.sharedCacheDir(), "play_${rec.id}.m4a")
            if (!crypto.decryptFile(repo.audioFile(rec), tmp)) {
                Toast.makeText(this, "Could not decrypt recording", Toast.LENGTH_SHORT).show()
                return
            }
            try {
                mediaPlayer = MediaPlayer().apply {
                    setDataSource(tmp.absolutePath)
                    prepare()
                    start()
                    setOnCompletionListener { stopPlayback() }
                }
                playingId = rec.id
            } catch (_: Exception) {
                Toast.makeText(this, "Could not play recording", Toast.LENGTH_SHORT).show()
            }
        }

        fun share(rec: Recording) {
            val tmp = File(crypto.sharedCacheDir(), "share_${rec.id}.m4a")
            if (!crypto.decryptFile(repo.audioFile(rec), tmp)) return
            val uri = FileProvider.getUriForFile(
                this, "com.callrecorder.app.fileprovider", tmp
            )
            startActivity(
                Intent.createChooser(
                    Intent(Intent.ACTION_SEND).apply {
                        type = "audio/*"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }, "Share recording"
                )
            )
        }

        if (!unlocked) {
            // ---- Lock screen ----
            Column(
                Modifier.fillMaxSize().background(Color(0xFF0B1026)).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Text("🔴  Call Recorder", color = Color.White, fontSize = 22.sp)
                Spacer(Modifier.height(8.dp))
                Text(
                    "Enter your PIN to open the recordings",
                    color = Color(0xFF9AA3C7), textAlign = TextAlign.Center
                )
                Spacer(Modifier.height(24.dp))
                OutlinedTextField(
                    value = pinInput,
                    onValueChange = { pinInput = it.filter(Char::isDigit).take(8); pinError = false },
                    label = { Text("PIN") },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Color.White, unfocusedTextColor = Color.White
                    )
                )
                if (pinError) Text("Wrong PIN", color = Color(0xFFFF6B6B))
                Spacer(Modifier.height(16.dp))
                Button(onClick = {
                    if (lock.verifyPin(pinInput)) { unlocked = true; refresh() }
                    else pinError = true
                }, modifier = Modifier.fillMaxWidth()) { Text("Unlock") }
                Spacer(Modifier.height(8.dp))
                OutlinedButton(
                    onClick = { showBiometric { unlocked = true; refresh() } },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Unlock with fingerprint") }
            }
            return
        }

        // ---- Main screen ----
        Column(Modifier.fillMaxSize().background(Color(0xFF0B1026)).padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Call Recorder", color = Color.White, fontSize = 20.sp,
                    modifier = Modifier.weight(1f)
                )
                IconButton(onClick = { showSettings = !showSettings }) {
                    Icon(Icons.Default.Settings, "Settings", tint = Color.White)
                }
                IconButton(onClick = { openTelegram() }) {
                    Icon(Icons.Default.Send, "Telegram", tint = Color(0xFF2AABEE))
                }
            }

            // Status card
            Card(
                colors = CardDefaults.cardColors(containerColor = Color(0xFF1A2145)),
                shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            if (RecordingService.isRecording) "●  Recording now" else "●  Auto-recording is ON",
                            color = if (RecordingService.isRecording) Color(0xFFFF5252) else Color(0xFF4CAF50),
                            modifier = Modifier.weight(1f)
                        )
                        Text("${recordings.size} recordings", color = Color(0xFF9AA3C7))
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "SIM calls + WhatsApp / Telegram / Messenger and more. " +
                            "Files are AES-256 encrypted and only play inside this app.",
                        color = Color(0xFF9AA3C7), fontSize = 13.sp
                    )
                    Spacer(Modifier.height(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { requestPermissions() }) { Text("Permissions") }
                        OutlinedButton(onClick = { openAccessibilitySettings() }) { Text("VoIP access") }
                        OutlinedButton(onClick = { openBatterySettings() }) { Text("Battery") }
                    }
                    if (!hasAllPermissions()) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "Grant all permissions or auto-recording will not start.",
                            color = Color(0xFFFFB74D), fontSize = 13.sp
                        )
                    }
                }
            }

            if (showSettings) {
                Spacer(Modifier.height(12.dp))
                SettingsPanel(onClose = { showSettings = false; refresh() })
            }

            Spacer(Modifier.height(12.dp))
            Row {
                Text("Recordings", color = Color.White, fontSize = 17.sp, modifier = Modifier.weight(1f))
                TextButton(onClick = { refresh() }) { Text("Refresh") }
            }

            if (recordings.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        "No recordings yet.\nMake or receive a call and it will appear here automatically.",
                        color = Color(0xFF9AA3C7), textAlign = TextAlign.Center
                    )
                }
            } else {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(recordings, key = { it.id }) { rec ->
                        Card(
                            colors = CardDefaults.cardColors(containerColor = Color(0xFF171D3D)),
                            shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(Modifier.padding(12.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text(rec.displayName.ifBlank { rec.type }, color = Color.White)
                                        Text(
                                            "${rec.type}  •  ${rec.formattedDate()}  •  ${rec.formattedDuration()}",
                                            color = Color(0xFF9AA3C7), fontSize = 12.sp
                                        )
                                    }
                                    IconButton(onClick = { play(rec) }) {
                                        Icon(
                                            if (playingId == rec.id) Icons.Default.Pause else Icons.Default.PlayArrow,
                                            "Play", tint = Color.White
                                        )
                                    }
                                    IconButton(onClick = { share(rec) }) {
                                        Icon(Icons.Default.Share, "Share", tint = Color.White)
                                    }
                                    IconButton(onClick = { showDelete = rec }) {
                                        Icon(Icons.Default.Delete, "Delete", tint = Color(0xFFFF6B6B))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        showDelete?.let { rec ->
            AlertDialog(
                onDismissRequest = { showDelete = null },
                title = { Text("Delete recording?") },
                text = { Text("This cannot be undone. The encrypted file will be deleted.") },
                confirmButton = {
                    TextButton(onClick = {
                        stopPlayback(); repo.delete(rec); showDelete = null; refresh()
                    }) { Text("Delete", color = Color(0xFFFF6B6B)) }
                },
                dismissButton = {
                    TextButton(onClick = { showDelete = null }) { Text("Cancel") }
                }
            )
        }
    }

    @Composable
    private fun SettingsPanel(onClose: () -> Unit) {
        var pin by remember { mutableStateOf("") }
        var excluded by remember { mutableStateOf(lock.excludedNumbers) }
        var recordAll by remember { mutableStateOf(lock.recordAll) }
        val ctx = LocalContext.current
        Card(
            colors = CardDefaults.cardColors(containerColor = Color(0xFF1A2145)),
            shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Settings", color = Color.White, fontSize = 17.sp)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Record all calls automatically", color = Color.White, modifier = Modifier.weight(1f))
                    Switch(checked = recordAll, onCheckedChange = {
                        recordAll = it; lock.recordAll = it
                    })
                }
                OutlinedTextField(
                    value = excluded, onValueChange = { excluded = it },
                    label = { Text("Do not record these numbers (comma separated)") },
                    modifier = Modifier.fillMaxWidth(),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Color.White, unfocusedTextColor = Color.White
                    )
                )
                OutlinedTextField(
                    value = pin, onValueChange = { pin = it.filter(Char::isDigit).take(8) },
                    label = { Text("Set / change PIN (min 4 digits)") },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    modifier = Modifier.fillMaxWidth(),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Color.White, unfocusedTextColor = Color.White
                    )
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = {
                        lock.excludedNumbers = excluded
                        if (pin.length >= 4) {
                            lock.setPin(pin)
                            Toast.makeText(ctx, "PIN saved", Toast.LENGTH_SHORT).show()
                        }
                        onClose()
                    }) { Text("Save") }
                    OutlinedButton(onClick = { openTelegram() }) {
                        Icon(Icons.Default.Send, null, tint = Color(0xFF2AABEE))
                        Spacer(Modifier.width(6.dp))
                        Text("Telegram: @DramaBySyria")
                    }
                }
                Text(
                    "To record WhatsApp / Telegram calls: open \"VoIP access\" above and " +
                        "enable Call Recorder in Accessibility. " +
                        "To keep it running in the background: allow the battery exception.",
                    color = Color(0xFF9AA3C7), fontSize = 12.sp
                )
            }
        }
    }
}
