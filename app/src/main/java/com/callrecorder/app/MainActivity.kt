package com.callrecorder.app

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.LocaleManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.view.accessibility.AccessibilityManager
import android.content.res.Configuration
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.LocaleList
import android.os.PowerManager
import android.provider.Settings
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.callrecorder.app.recording.Recording
import com.callrecorder.app.recording.RecordingRepository
import com.callrecorder.app.recording.RecordingService
import com.callrecorder.app.security.CryptoManager
import com.callrecorder.app.security.LockManager
import com.callrecorder.app.shizuku.ShizukuCapture
import com.callrecorder.app.adb.AdbDiscovery
import com.callrecorder.app.adb.AdbShellCapture
import com.callrecorder.app.adb.DaemonManager
import com.callrecorder.app.Diagnostics
import com.callrecorder.app.update.UpdateChecker
import com.callrecorder.app.update.UpdateInfo
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// ---------- App palette (dark, world-class recorder look) ----------
private val Bg = Color(0xFF0B0E14)
private val Surface = Color(0xFF151A24)
private val SurfaceVariant = Color(0xFF1E2532)
private val RecordRed = Color(0xFFFF3B30)
private val AccentBlue = Color(0xFF4C8DFF)
private val SuccessGreen = Color(0xFF34C759)
private val WarningAmber = Color(0xFFFF9F0A)
private val TextPrimary = Color(0xFFF2F4F8)
private val TextSecondary = Color(0xFFA1A8B8)
private val AvatarColors = listOf(
    Color(0xFF4C8DFF), Color(0xFF34C759), Color(0xFFFF9F0A),
    Color(0xFFAF52DE), Color(0xFF00C7BE), Color(0xFFFF375F)
)

private fun avatarColorFor(key: String): Color =
    AvatarColors[(key.hashCode().let { if (it < 0) -it else it }) % AvatarColors.size]

class MainActivity : FragmentActivity() {

    companion object {
        const val TELEGRAM_URL = "https://t.me/DramaBySyria"
    }

    private lateinit var lock: LockManager
    private lateinit var repo: RecordingRepository
    private lateinit var crypto: CryptoManager

    // Whether the VoIP accessibility service is enabled right now.
    // Refreshed on every resume, so the checklist tick appears as soon as
    // the user turns it on in system settings.
    private val voipEnabledState = mutableStateOf(false)

    // Shizuku status for the setup checklist (0 = not available,
    // 1 = ready, 2 = running but the shell service could not bind).
    // Refreshed on every resume; the check runs on a worker thread
    // because binding the shell service can take a few seconds.
    private val shizukuStatusState = mutableStateOf(ShizukuCapture.STATUS_UNAVAILABLE)

    // Built-in ADB status for the setup checklist (0 = not paired,
    // 1 = paired, 2 = connected). The self-contained two-sided path —
    // no second app needed. Refreshed on every resume like Shizuku.
    private val adbStatusState = mutableStateOf(AdbShellCapture.STATUS_NOT_PAIRED)

    // Persistent recorder daemon status (1.4.0): running / not
    // running / unknown, plus the last heartbeat timestamp. Read
    // from the daemon's world-readable heartbeat file — no ADB
    // needed — so the Settings page can show it even with Wi-Fi off.
    private val daemonStatusState =
        mutableStateOf(DaemonManager.DaemonStatus(DaemonManager.DaemonState.UNKNOWN, 0L))

    // Set by AppRoot: reloads the recordings list on the UI thread.
    // refreshAdbStatus() calls it after fetching daemon recordings,
    // so a recording collected while Wi-Fi was off appears as soon
    // as the fetch finishes, not only on the next resume.
    private var recordingsRefreshListener: (() -> Unit)? = null

    override fun onResume() {
        super.onResume()
        voipEnabledState.value = isVoipServiceEnabled()
        refreshShizukuStatus()
        refreshAdbStatus()
        refreshDaemonStatus()
    }

    /** Refresh the daemon status row (worker thread). Prefers the
     *  shell probe when ADB is connected (1.4.4) — the old file-only
     *  read can be blind under SELinux, so the row showed
     *  "not running" minutes after a successful start and offered
     *  no Stop. Falls back to the file read when ADB is down. */
    private fun refreshDaemonStatus() {
        Thread {
            val status = try {
                DaemonManager.refreshStatus(this)
            } catch (_: Throwable) {
                DaemonManager.DaemonStatus(DaemonManager.DaemonState.UNKNOWN, 0L)
            }
            runOnUiThread { daemonStatusState.value = status }
        }.start()
    }

    private fun refreshShizukuStatus() {
        Thread {
            val status = try {
                ShizukuCapture.status(this)
            } catch (_: Throwable) {
                ShizukuCapture.STATUS_UNAVAILABLE
            }
            runOnUiThread { shizukuStatusState.value = status }
        }.start()
    }

    /**
     * Refresh the built-in ADB status on a worker thread. When paired
     * but not yet connected, it connects silently so the next call can
     * record at once — this only uses the stored pairing, it never
     * asks the user anything. A connect that fails here is retried on
     * the next call attempt, and its reason is logged in Diagnostics.
     *
     * Once connected (1.4.0), this also keeps the persistent daemon
     * alive — starting it when it is not running — and fetches any
     * recordings the daemon made while Wi-Fi was off. Both are
     * best-effort and never block the UI or throw.
     */
    private fun refreshAdbStatus() {
        Thread {
            val status = try {
                AdbShellCapture.status(this)
            } catch (_: Throwable) {
                AdbShellCapture.STATUS_NOT_PAIRED
            }
            var resolved = status
            if (status == AdbShellCapture.STATUS_PAIRED) {
                try {
                    if (AdbShellCapture.ensureConnected(this)) {
                        resolved = AdbShellCapture.STATUS_CONNECTED
                    }
                } catch (_: Throwable) {
                }
            }
            if (resolved == AdbShellCapture.STATUS_CONNECTED) {
                // 1.4.5: kill orphan daemons (stale processes whose
                // pid is not in the lock file) before starting a
                // fresh one, so no invisible daemon survives into
                // the next call holding the audio sources.
                try {
                    DaemonManager.killOrphanDaemons(this)
                } catch (_: Throwable) {
                }
                try {
                    DaemonManager.ensureStarted(this, lock.recordAll)
                } catch (_: Throwable) {
                }
                try {
                    DaemonManager.fetchRecordings(this)
                    runOnUiThread { recordingsRefreshListener?.invoke() }
                } catch (_: Throwable) {
                }
                try {
                    val daemonStatus = DaemonManager.refreshStatus(this)
                    runOnUiThread { daemonStatusState.value = daemonStatus }
                } catch (_: Throwable) {
                }
            }
            val finalStatus = resolved
            runOnUiThread { adbStatusState.value = finalStatus }
        }.start()
    }

    /** Open the Shizuku app so the user can start it (or install it). */
    private fun openShizukuApp() {
        try {
            val intent = packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
            if (intent != null) startActivity(intent)
            else Toast.makeText(this, getString(R.string.shizuku_not_installed), Toast.LENGTH_LONG).show()
        } catch (_: Exception) {
            Toast.makeText(this, getString(R.string.shizuku_not_installed), Toast.LENGTH_LONG).show()
        }
    }

    /** True when our VoIP AccessibilityService is enabled in system settings. */
    private fun isVoipServiceEnabled(): Boolean {
        return try {
            val am = getSystemService(ACCESSIBILITY_SERVICE) as AccessibilityManager
            am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                .any { it.resolveInfo.serviceInfo.packageName == packageName }
        } catch (_: Exception) {
            false
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { /* result handled on next refresh; UI shows status */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // First: record any future crash in the diagnostics log
        // (1.4.1) — before anything else runs.
        CrashHandler.install(this)
        window.setFlags(
            WindowManager.LayoutParams.FLAG_SECURE,
            WindowManager.LayoutParams.FLAG_SECURE
        )
        lock = LockManager(this)
        repo = RecordingRepository(this)
        crypto = CryptoManager(this)
        repo.pruneOlderThan(lock.autoDeleteDays)
        // Recover raw recordings left behind by a failed save (e.g. the
        // encryption step failed at the end of a call). Once per launch,
        // in the background, so startup is never blocked.
        Thread {
            try {
                val recovered = repo.recoverOrphanedRecordings()
                if (recovered > 0) {
                    Diagnostics.log(this, "recover", "recovered $recovered orphaned recording(s) from failed saves")
                }
            } catch (t: Throwable) {
                Diagnostics.log(this, "recover", "orphan sweep failed (${t.javaClass.simpleName}: ${t.message})")
            }
        }.start()
        applySavedLanguage()

        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = RecordRed,
                    onPrimary = Color.White,
                    secondary = AccentBlue,
                    tertiary = Color(0xFFFFD60A),
                    background = Bg,
                    surface = Surface,
                    surfaceVariant = SurfaceVariant,
                    onBackground = TextPrimary,
                    onSurface = TextPrimary,
                    onSurfaceVariant = TextSecondary,
                    error = RecordRed
                ),
                typography = Typography()
            ) {
                AppRoot()
            }
        }
    }

    // ---------- language ----------

    /** Apply the saved language override at startup (before the UI is drawn). */
    private fun applySavedLanguage() {
        val code = lock.appLanguage
        if (code.isBlank()) return
        if (Build.VERSION.SDK_INT >= 33) {
            getSystemService(LocaleManager::class.java)
                ?.applicationLocales = LocaleList(Locale.forLanguageTag(code))
        } else {
            val config = Configuration(resources.configuration)
            config.setLocale(Locale(code))
            @Suppress("DEPRECATION")
            resources.updateConfiguration(config, resources.displayMetrics)
        }
    }

    private fun changeLanguage(code: String) {
        if (code == lock.appLanguage) return
        lock.appLanguage = code
        if (Build.VERSION.SDK_INT >= 33) {
            getSystemService(LocaleManager::class.java)?.applicationLocales =
                if (code.isBlank()) LocaleList.getEmptyLocaleList()
                else LocaleList(Locale.forLanguageTag(code))
            recreate()
        } else {
            val config = Configuration(resources.configuration)
            config.setLocale(if (code.isBlank()) Locale.getDefault() else Locale(code))
            @Suppress("DEPRECATION")
            resources.updateConfiguration(config, resources.displayMetrics)
            recreate()
        }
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

    private fun isBatteryExceptionGranted(): Boolean {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(packageName)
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
                Toast.makeText(this, getString(R.string.toast_battery), Toast.LENGTH_SHORT).show()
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

    private fun shareDiagnostics() {
        val f = Diagnostics.file(this)
        if (!f.exists() || f.length() == 0L) {
            Toast.makeText(this, getString(R.string.diag_empty), Toast.LENGTH_SHORT).show()
            return
        }
        val uri = FileProvider.getUriForFile(
            this, "com.callrecorder.app.fileprovider", f
        )
        startActivity(
            Intent.createChooser(
                Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }, getString(R.string.diag_share)
            )
        )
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
                .setTitle(getString(R.string.lock_biometric_title))
                .setSubtitle(getString(R.string.lock_biometric_subtitle))
                .setNegativeButtonText(getString(R.string.lock_biometric_negative))
                .build()
        )
    }

    // ---------- UI ----------

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun AppRoot() {
        var unlocked by remember { mutableStateOf(!lock.isPinSet()) }
        var pinInput by remember { mutableStateOf("") }
        var pinError by remember { mutableStateOf(false) }
        var recordings by remember { mutableStateOf(repo.loadAll()) }
        var playingId by remember { mutableStateOf<String?>(null) }
        var showSettings by remember { mutableStateOf(false) }
        var showShizukuGuide by remember { mutableStateOf(false) }
        var showAdbPairDialog by remember { mutableStateOf(false) }
        var showDelete by remember { mutableStateOf<Recording?>(null) }
        var mediaPlayer by remember { mutableStateOf<MediaPlayer?>(null) }
        var pendingUpdate by remember { mutableStateOf<UpdateInfo?>(null) }
        val ctx = LocalContext.current

        // Automatic update check once per session (silent when up to date).
        LaunchedEffect(unlocked) {
            if (unlocked) {
                UpdateChecker.check(ctx) { info -> if (info != null) pendingUpdate = info }
            }
        }

        fun checkForUpdates(manual: Boolean) {
            Toast.makeText(ctx, getString(R.string.update_checking), Toast.LENGTH_SHORT).show()
            UpdateChecker.check(ctx) { info ->
                if (info != null) pendingUpdate = info
                else if (manual) {
                    Toast.makeText(ctx, getString(R.string.update_no_update), Toast.LENGTH_SHORT).show()
                }
            }
        }

        fun refresh() {
            recordings = repo.loadAll()
            Diagnostics.log(ctx, "ui", "list loaded ${recordings.size} recordings")
        }

        // Reload the list whenever the app comes back to the foreground:
        // a call that ended while the app was in the background has just
        // been saved, and the user expects to see it right away.
        val lifecycleOwner = LocalLifecycleOwner.current
        DisposableEffect(lifecycleOwner) {
            recordingsRefreshListener = { refresh() }
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) refresh()
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose {
                lifecycleOwner.lifecycle.removeObserver(observer)
                recordingsRefreshListener = null
            }
        }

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
                Toast.makeText(this, getString(R.string.toast_decrypt_fail), Toast.LENGTH_SHORT).show()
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
                Toast.makeText(this, getString(R.string.toast_play_fail), Toast.LENGTH_SHORT).show()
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
                    }, getString(R.string.share_title)
                )
            )
        }

        if (!unlocked) {
            // ---- Lock screen ----
            Surface(Modifier.fillMaxSize(), color = Bg) {
                Column(
                    Modifier.fillMaxSize().padding(horizontal = 28.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Box(
                        Modifier.size(88.dp).clip(CircleShape)
                            .background(RecordRed),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.Default.Mic, null, tint = Color.White, modifier = Modifier.size(44.dp))
                    }
                    Spacer(Modifier.height(24.dp))
                    Text(
                        stringResource(R.string.lock_title),
                        style = MaterialTheme.typography.headlineMedium,
                        fontWeight = FontWeight.Bold, color = TextPrimary
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        stringResource(R.string.lock_subtitle),
                        color = TextSecondary, textAlign = TextAlign.Center,
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Spacer(Modifier.height(32.dp))
                    OutlinedTextField(
                        value = pinInput,
                        onValueChange = { pinInput = it.filter(Char::isDigit).take(8); pinError = false },
                        label = { Text(stringResource(R.string.lock_pin_label)) },
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                        singleLine = true,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth(),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = TextPrimary, unfocusedTextColor = TextPrimary,
                            focusedBorderColor = RecordRed
                        )
                    )
                    if (pinError) {
                        Spacer(Modifier.height(8.dp))
                        Text(stringResource(R.string.lock_wrong_pin), color = RecordRed)
                    }
                    Spacer(Modifier.height(20.dp))
                    Button(
                        onClick = {
                            if (lock.verifyPin(pinInput)) { unlocked = true; refresh() }
                            else pinError = true
                        },
                        modifier = Modifier.fillMaxWidth().height(52.dp),
                        shape = RoundedCornerShape(16.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = RecordRed)
                    ) { Text(stringResource(R.string.lock_unlock), fontSize = 16.sp) }
                    Spacer(Modifier.height(12.dp))
                    OutlinedButton(
                        onClick = { showBiometric { unlocked = true; refresh() } },
                        modifier = Modifier.fillMaxWidth().height(52.dp),
                        shape = RoundedCornerShape(16.dp)
                    ) {
                        Icon(Icons.Default.Fingerprint, null, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.lock_fingerprint))
                    }
                }
            }
            return
        }

        // ---- Settings is its own page (1.4.0), opened from the gear
        // button in the top bar; the main screen no longer carries a
        // settings section at the bottom. ----
        if (showSettings) {
            SettingsScreen(
                onBack = { showSettings = false; refresh() },
                onCheckUpdates = { checkForUpdates(true) },
                onShowShizukuGuide = { showShizukuGuide = true },
                onShowAdbPairDialog = { showAdbPairDialog = true }
            )
        } else {
        // ---- Main screen ----
        Scaffold(
            containerColor = Bg,
            // Telegram is a floating action button now (1.4.0), not a
            // static button — same destination and icon.
            floatingActionButton = {
                FloatingActionButton(
                    onClick = { openTelegram() },
                    containerColor = AccentBlue,
                    contentColor = Color.White
                ) {
                    Icon(Icons.Default.Send, stringResource(R.string.action_telegram))
                }
            },
            topBar = {
                CenterAlignedTopAppBar(
                    title = {
                        Text(
                            stringResource(R.string.app_name),
                            fontWeight = FontWeight.Bold
                        )
                    },
                    colors = TopAppBarDefaults.centerAlignedTopAppBarColors(
                        containerColor = Bg, titleContentColor = TextPrimary
                    ),
                    actions = {
                        IconButton(onClick = { showSettings = true }) {
                            Icon(Icons.Default.Settings, stringResource(R.string.action_settings), tint = TextPrimary)
                        }
                    }
                )
            }
        ) { padding ->
            // One scrollable list for the whole screen. The old fixed Column
            // pushed the Settings panel (language options) and the bottom
            // rows below the fold with no way to reach them.
            LazyColumn(
                Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp),
                // Room for the floating Telegram button so it never
                // covers the last recording.
                contentPadding = PaddingValues(bottom = 96.dp)
            ) {
                item {
                // Status hero card
                Box(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp))
                        .background(
                            Brush.linearGradient(
                                listOf(Color(0xFF4A0E0C), Color(0xFF1B2233))
                            )
                        )
                        .padding(20.dp)
                ) {
                    Column {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                Modifier.size(12.dp).clip(CircleShape)
                                    .background(if (RecordingService.isRecording) RecordRed else SuccessGreen)
                            )
                            Spacer(Modifier.width(10.dp))
                            Text(
                                if (RecordingService.isRecording) stringResource(R.string.status_recording_now)
                                else stringResource(R.string.status_auto_on),
                                color = TextPrimary, fontWeight = FontWeight.Bold,
                                style = MaterialTheme.typography.titleMedium,
                                modifier = Modifier.weight(1f)
                            )
                            AssistChip(
                                onClick = {},
                                label = { Text(stringResource(R.string.status_count, recordings.size)) },
                                colors = AssistChipDefaults.assistChipColors(
                                    containerColor = Color.White.copy(alpha = 0.12f),
                                    labelColor = TextPrimary
                                ),
                                border = null
                            )
                        }
                        Spacer(Modifier.height(12.dp))
                        Text(
                            stringResource(R.string.status_desc),
                            color = TextSecondary,
                            style = MaterialTheme.typography.bodyMedium
                        )
                        if (!hasAllPermissions()) {
                            Spacer(Modifier.height(10.dp))
                            Text(
                                stringResource(R.string.warn_permissions),
                                color = WarningAmber,
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                }
                }

                item {
                Spacer(Modifier.height(16.dp))

                // Setup checklist
                Text(
                    stringResource(R.string.setup_title),
                    color = TextPrimary, fontWeight = FontWeight.Bold,
                    style = MaterialTheme.typography.titleMedium
                )
                Spacer(Modifier.height(8.dp))
                Card(
                    colors = CardDefaults.cardColors(containerColor = Surface),
                    shape = RoundedCornerShape(20.dp), modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.padding(vertical = 4.dp)) {
                        SetupRow(
                            icon = Icons.Default.VerifiedUser,
                            title = stringResource(R.string.setup_permissions),
                            subtitle = stringResource(R.string.setup_permissions_desc),
                            done = hasAllPermissions(),
                            actionLabel = stringResource(R.string.btn_permissions),
                            onAction = { requestPermissions() }
                        )
                        Divider(color = SurfaceVariant, modifier = Modifier.padding(horizontal = 16.dp))
                        SetupRow(
                            icon = Icons.Default.Call,
                            title = stringResource(R.string.setup_voip),
                            subtitle = stringResource(R.string.setup_voip_desc),
                            done = voipEnabledState.value,
                            actionLabel = stringResource(R.string.btn_voip),
                            onAction = { openAccessibilitySettings() }
                        )
                        Divider(color = SurfaceVariant, modifier = Modifier.padding(horizontal = 16.dp))
                        SetupRow(
                            icon = Icons.Default.BatteryChargingFull,
                            title = stringResource(R.string.setup_battery),
                            subtitle = stringResource(R.string.setup_battery_desc),
                            done = isBatteryExceptionGranted(),
                            actionLabel = stringResource(R.string.btn_battery),
                            onAction = { openBatterySettings() }
                        )
                    }
                }
                }

                item {
                Spacer(Modifier.height(20.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        stringResource(R.string.recordings_title),
                        color = TextPrimary, fontWeight = FontWeight.Bold,
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = { refresh() }) {
                        Icon(Icons.Default.Refresh, null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.recordings_refresh))
                    }
                }
                Spacer(Modifier.height(8.dp))
                }

                if (recordings.isEmpty()) {
                    item {
                    Column(
                        Modifier.fillMaxWidth().padding(vertical = 48.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Box(
                            Modifier.size(72.dp).clip(CircleShape)
                                .background(SurfaceVariant),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(Icons.Default.MicNone, null, tint = TextSecondary, modifier = Modifier.size(36.dp))
                        }
                        Spacer(Modifier.height(16.dp))
                        Text(
                            stringResource(R.string.recordings_empty_title),
                            color = TextPrimary, fontWeight = FontWeight.Bold,
                            style = MaterialTheme.typography.titleMedium
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            stringResource(R.string.recordings_empty_desc),
                            color = TextSecondary, textAlign = TextAlign.Center,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(horizontal = 32.dp)
                        )
                    }
                    }
                } else {
                    items(recordings, key = { it.id }) { rec ->
                        Box(Modifier.padding(bottom = 10.dp)) {
                            RecordingCard(
                                rec = rec,
                                isPlaying = playingId == rec.id,
                                onPlay = { play(rec) },
                                onShare = { share(rec) },
                                onDelete = { showDelete = rec }
                            )
                        }
                    }
                }
            }
        }
        } // end of main screen (else branch)

        if (showShizukuGuide) {
            AlertDialog(
                onDismissRequest = { showShizukuGuide = false },
                title = { Text(stringResource(R.string.shizuku_guide_title)) },
                text = { Text(stringResource(R.string.shizuku_guide_text)) },
                confirmButton = {
                    TextButton(onClick = { showShizukuGuide = false; openShizukuApp() }) {
                        Text(stringResource(R.string.shizuku_open), color = RecordRed)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showShizukuGuide = false }) { Text(stringResource(R.string.cancel)) }
                }
            )
        }

        if (showAdbPairDialog) {
            AdbPairDialog(
                onDismiss = { showAdbPairDialog = false },
                onPaired = { showAdbPairDialog = false; refreshAdbStatus() }
            )
        }

        pendingUpdate?.let { info ->
            AlertDialog(
                onDismissRequest = { pendingUpdate = null },
                title = { Text(stringResource(R.string.update_title)) },
                text = {
                    Text(
                        stringResource(
                            R.string.update_available,
                            info.versionName,
                            BuildConfig.VERSION_NAME
                        ) + if (info.notes.isNotBlank()) "\n\n${info.notes}" else ""
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        pendingUpdate = null
                        UpdateChecker.downloadAndInstall(ctx, info)
                    }) { Text(stringResource(R.string.update_install), color = RecordRed) }
                },
                dismissButton = {
                    TextButton(onClick = { pendingUpdate = null }) { Text(stringResource(R.string.update_later)) }
                }
            )
        }

        showDelete?.let { rec ->
            AlertDialog(
                onDismissRequest = { showDelete = null },
                title = { Text(stringResource(R.string.delete_title)) },
                text = { Text(stringResource(R.string.delete_text)) },
                confirmButton = {
                    TextButton(onClick = {
                        stopPlayback(); repo.delete(rec); showDelete = null; refresh()
                    }) { Text(stringResource(R.string.delete_confirm), color = RecordRed) }
                },
                dismissButton = {
                    TextButton(onClick = { showDelete = null }) { Text(stringResource(R.string.cancel)) }
                }
            )
        }
    }

    /**
     * Settings as its own full page (1.4.0): opened from the gear
     * button in the top bar, with a back arrow. Holds everything the
     * old bottom-of-main-screen panel held, plus the daemon, ADB and
     * Shizuku rows that used to live in the main-screen checklist.
     * The dialogs (pairing, Shizuku guide) stay hosted at AppRoot
     * level and are opened through the callbacks.
     */
    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun SettingsScreen(
        onBack: () -> Unit,
        onCheckUpdates: () -> Unit,
        onShowShizukuGuide: () -> Unit,
        onShowAdbPairDialog: () -> Unit
    ) {
        val ctx = LocalContext.current
        val daemonStatus = daemonStatusState.value
        Scaffold(
            containerColor = Bg,
            topBar = {
                TopAppBar(
                    title = {
                        Text(
                            stringResource(R.string.settings_title),
                            fontWeight = FontWeight.Bold
                        )
                    },
                    navigationIcon = {
                        IconButton(onClick = onBack) {
                            Icon(
                                Icons.Default.ArrowBack,
                                stringResource(R.string.back),
                                tint = TextPrimary
                            )
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = Bg, titleContentColor = TextPrimary
                    )
                )
            }
        ) { padding ->
            LazyColumn(
                Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp),
                contentPadding = PaddingValues(bottom = 24.dp)
            ) {
                item {
                    // Connection rows: daemon, ADB, Shizuku.
                    Card(
                        colors = CardDefaults.cardColors(containerColor = Surface),
                        shape = RoundedCornerShape(20.dp), modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(Modifier.padding(vertical = 4.dp)) {
                            // Daemon status row (1.4.0): the persistent
                            // recorder that keeps working with Wi-Fi off.
                            SetupRow(
                                icon = if (daemonStatus.state == DaemonManager.DaemonState.RUNNING) Icons.Default.CloudDone else Icons.Default.CloudOff,
                                title = stringResource(R.string.daemon_title),
                                subtitle = stringResource(
                                    when (daemonStatus.state) {
                                        DaemonManager.DaemonState.RUNNING -> R.string.daemon_desc_running
                                        DaemonManager.DaemonState.NOT_RUNNING -> R.string.daemon_desc_not_running
                                        else -> R.string.daemon_desc_unknown
                                    }
                                ) + if (daemonStatus.lastHeartbeatMs > 0) {
                                    "\n" + stringResource(
                                        R.string.daemon_last_heartbeat,
                                        SimpleDateFormat("HH:mm:ss", Locale.getDefault())
                                            .format(Date(daemonStatus.lastHeartbeatMs))
                                    )
                                } else "",
                                done = daemonStatus.state == DaemonManager.DaemonState.RUNNING,
                                actionLabel = stringResource(
                                    // 1.4.4: Stop is offered whenever
                                    // the daemon MAY be running — not
                                    // only when the state reads RUNNING.
                                    // The old row showed Start (and no
                                    // way to stop) whenever the
                                    // heartbeat read was blind, even
                                    // while a daemon was alive and
                                    // holding the audio sources.
                                    if (daemonStatus.state != DaemonManager.DaemonState.NOT_RUNNING) R.string.daemon_stop
                                    else R.string.daemon_start
                                ),
                                onAction = {
                                    Thread {
                                        // The outcome is told to the
                                        // user (1.4.1, 1.4.4): in 1.4.0
                                        // the button failed silently
                                        // when Wi-Fi was off — only the
                                        // log said "start skipped", so
                                        // the user kept tapping it.
                                        var startResult: DaemonManager.StartResult? = null
                                        var stopResult: DaemonManager.StopResult? = null
                                        try {
                                            if (daemonStatus.state != DaemonManager.DaemonState.NOT_RUNNING) {
                                                stopResult = DaemonManager.stopDaemon(ctx)
                                                if (stopResult == DaemonManager.StopResult.STOPPED ||
                                                    stopResult == DaemonManager.StopResult.STOP_REQUESTED ||
                                                    stopResult == DaemonManager.StopResult.NO_ADB
                                                ) {
                                                    // The stop must
                                                    // stick: a stop
                                                    // disables the
                                                    // auto-start on the
                                                    // next ADB connect
                                                    // (1.4.4). The
                                                    // Start button
                                                    // re-enables it.
                                                    // 1.4.5: NO_ADB
                                                    // counts too —
                                                    // the user asked
                                                    // it to stop, so
                                                    // the next connect
                                                    // must not restart
                                                    // it behind his back.
                                                    DaemonManager.setEnabled(ctx, false)
                                                }
                                            } else {
                                                DaemonManager.setEnabled(ctx, true)
                                                // 1.4.5: force=true — a manual Start must
                                                // actually start the daemon, not hit the
                                                // 60 s auto-start throttle and return
                                                // ALREADY_RUNNING without launching.
                                                startResult = DaemonManager.ensureStarted(ctx, lock.recordAll, force = true)
                                            }
                                        } catch (_: Throwable) {
                                            startResult = DaemonManager.StartResult.FAILED
                                        }
                                        val started = startResult
                                        val stopped = stopResult
                                        if (started != null || stopped != null) {
                                            runOnUiThread {
                                                Toast.makeText(
                                                    ctx,
                                                    getString(
                                                        when {
                                                            stopped == DaemonManager.StopResult.STOPPED -> R.string.daemon_stopped
                                                            stopped == DaemonManager.StopResult.STOP_REQUESTED -> R.string.daemon_stop_requested
                                                            stopped == DaemonManager.StopResult.FAILED -> R.string.daemon_stop_failed
                                                            stopped == DaemonManager.StopResult.NO_ADB -> R.string.daemon_stop_requested
                                                            started == DaemonManager.StartResult.NO_ADB -> R.string.daemon_needs_wifi
                                                            started == DaemonManager.StartResult.FAILED -> R.string.daemon_start_failed
                                                            started == DaemonManager.StartResult.STARTED -> R.string.daemon_started
                                                            started == DaemonManager.StartResult.ALREADY_RUNNING -> R.string.daemon_started
                                                            started == DaemonManager.StartResult.DISABLED -> R.string.daemon_start_failed
                                                            else -> R.string.daemon_start_failed
                                                        }
                                                    ),
                                                    if (stopped == DaemonManager.StopResult.STOPPED ||
                                                        started == DaemonManager.StartResult.STARTED ||
                                                        started == DaemonManager.StartResult.ALREADY_RUNNING
                                                    ) Toast.LENGTH_SHORT else Toast.LENGTH_LONG
                                                ).show()
                                            }
                                        }
                                        refreshDaemonStatus()
                                        // The heartbeat appears a few
                                        // seconds after launch; refresh
                                        // again so the row flips to
                                        // running without reopening
                                        // Settings. 1.4.5: do the same
                                        // after a Stop, so the row
                                        // settles on the true state
                                        // (and the button flips back to
                                        // Start) instead of keeping a
                                        // stale one.
                                        if (started == DaemonManager.StartResult.STARTED) {
                                            try { Thread.sleep(4000) } catch (_: Throwable) {}
                                            refreshDaemonStatus()
                                        } else if (stopped == DaemonManager.StopResult.STOPPED ||
                                            stopped == DaemonManager.StopResult.STOP_REQUESTED
                                        ) {
                                            try { Thread.sleep(2000) } catch (_: Throwable) {}
                                            refreshDaemonStatus()
                                        }
                                    }.start()
                                }
                            )
                            Divider(color = SurfaceVariant, modifier = Modifier.padding(horizontal = 16.dp))
                            SetupRow(
                                icon = Icons.Default.Wifi,
                                title = stringResource(R.string.setup_adb),
                                subtitle = stringResource(
                                    when (adbStatusState.value) {
                                        AdbShellCapture.STATUS_CONNECTED -> R.string.setup_adb_desc_connected
                                        AdbShellCapture.STATUS_PAIRED -> R.string.setup_adb_desc_paired
                                        else -> R.string.setup_adb_desc
                                    }
                                ),
                                done = adbStatusState.value == AdbShellCapture.STATUS_CONNECTED,
                                actionLabel = stringResource(R.string.btn_adb),
                                onAction = {
                                    if (adbStatusState.value == AdbShellCapture.STATUS_CONNECTED) {
                                        refreshAdbStatus()
                                    } else {
                                        onShowAdbPairDialog()
                                    }
                                }
                            )
                            Divider(color = SurfaceVariant, modifier = Modifier.padding(horizontal = 16.dp))
                            SetupRow(
                                icon = Icons.Default.Hearing,
                                title = stringResource(R.string.setup_shizuku),
                                subtitle = stringResource(
                                    if (shizukuStatusState.value == ShizukuCapture.STATUS_READY) R.string.setup_shizuku_desc_ready
                                    else R.string.setup_shizuku_desc
                                ),
                                done = shizukuStatusState.value == ShizukuCapture.STATUS_READY,
                                actionLabel = stringResource(R.string.btn_shizuku),
                                onAction = {
                                    if (shizukuStatusState.value == ShizukuCapture.STATUS_READY) {
                                        refreshShizukuStatus()
                                    } else {
                                        onShowShizukuGuide()
                                    }
                                }
                            )
                        }
                    }
                }
                item {
                    Spacer(Modifier.height(16.dp))
                    SettingsPanel(
                        onClose = onBack,
                        onCheckUpdates = onCheckUpdates
                    )
                }
            }
        }
    }

    @Composable
    private fun SetupRow(
        icon: ImageVector,
        title: String,
        subtitle: String,
        done: Boolean,
        actionLabel: String,
        onAction: () -> Unit
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                Modifier.size(40.dp).clip(CircleShape)
                    .background(if (done) SuccessGreen.copy(alpha = 0.15f) else SurfaceVariant),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    if (done) Icons.Default.Check else icon,
                    null,
                    tint = if (done) SuccessGreen else TextSecondary,
                    modifier = Modifier.size(22.dp)
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(title, color = TextPrimary, fontWeight = FontWeight.SemiBold)
                Text(subtitle, color = TextSecondary, style = MaterialTheme.typography.bodySmall)
            }
            TextButton(onClick = onAction) { Text(actionLabel) }
        }
    }

    /**
     * Parses a "host:port" address as shown on the wireless-debugging
     * pairing sheet (e.g. "192.168.1.5:37123", or "[fd00::1]:37123").
     * Returns null when the text is not a valid host:port.
     */
    private fun parseHostPort(input: String): AdbDiscovery.Endpoint? {
        val text = input.trim()
        if (text.isEmpty()) return null
        return try {
            if (text.startsWith("[")) {
                val close = text.indexOf(']')
                if (close < 0) return null
                val host = text.substring(1, close)
                val rest = text.substring(close + 1)
                if (!rest.startsWith(":")) return null
                val port = rest.substring(1).toInt()
                if (host.isEmpty() || port !in 1..65535) null
                else AdbDiscovery.Endpoint(host, port)
            } else {
                val idx = text.lastIndexOf(':')
                if (idx <= 0) return null
                val host = text.substring(0, idx)
                val port = text.substring(idx + 1).toInt()
                if (host.isEmpty() || port !in 1..65535) null
                else AdbDiscovery.Endpoint(host, port)
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * One-time pairing of the built-in ADB client with the phone's own
     * wireless debugging. The user opens Wireless debugging in
     * Developer options, taps "Pair device with pairing code", and
     * types the 6-digit code here. Pairing runs on a worker thread
     * (mDNS discovery + TLS handshake can take seconds); on success
     * the app is paired AND connected, so recording can start at once.
     */
    @Composable
    private fun AdbPairDialog(onDismiss: () -> Unit, onPaired: () -> Unit) {
        var code by remember { mutableStateOf("") }
        var hostPort by remember { mutableStateOf("") }
        var busy by remember { mutableStateOf(false) }
        var error by remember { mutableStateOf<String?>(null) }
        val ctx = LocalContext.current
        AlertDialog(
            onDismissRequest = { if (!busy) onDismiss() },
            title = { Text(stringResource(R.string.adb_pair_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(R.string.adb_pair_steps))
                    OutlinedButton(
                        onClick = {
                            try {
                                ctx.startActivity(
                                    Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                                )
                            } catch (_: Exception) {
                                Toast.makeText(
                                    ctx,
                                    ctx.getString(R.string.adb_open_settings_failed),
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        },
                        shape = RoundedCornerShape(16.dp)
                    ) { Text(stringResource(R.string.adb_open_settings)) }
                    OutlinedTextField(
                        value = code,
                        onValueChange = { code = it.filter(Char::isDigit).take(6); error = null },
                        label = { Text(stringResource(R.string.adb_pair_code_label)) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth(),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = TextPrimary, unfocusedTextColor = TextPrimary
                        )
                    )
                    OutlinedTextField(
                        value = hostPort,
                        onValueChange = { hostPort = it.trim().take(64); error = null },
                        label = { Text(stringResource(R.string.adb_pair_host_label)) },
                        placeholder = { Text(stringResource(R.string.adb_pair_host_placeholder)) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        singleLine = true,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth(),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = TextPrimary, unfocusedTextColor = TextPrimary
                        )
                    )
                    if (error != null) {
                        Text(error!!, color = RecordRed, style = MaterialTheme.typography.bodySmall)
                    }
                    if (busy) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = RecordRed)
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = code.length == 6 && !busy,
                    onClick = {
                        val manual = if (hostPort.isBlank()) null else parseHostPort(hostPort)
                        if (hostPort.isNotBlank() && manual == null) {
                            error = ctx.getString(R.string.adb_pair_host_invalid)
                            return@TextButton
                        }
                        busy = true
                        error = null
                        Thread {
                            val result = try {
                                AdbShellCapture.pair(ctx, code, manual)
                            } catch (t: Throwable) {
                                AdbShellCapture.PairOutcome(
                                    false, "${t.javaClass.simpleName}: ${t.message}"
                                )
                            }
                            runOnUiThread {
                                busy = false
                                if (result.ok) onPaired()
                                else error = ctx.getString(R.string.adb_pair_failed, result.detail)
                            }
                        }.start()
                    }
                ) { Text(stringResource(R.string.adb_pair_connect), color = RecordRed) }
            },
            dismissButton = {
                TextButton(onClick = { if (!busy) onDismiss() }) { Text(stringResource(R.string.cancel)) }
            }
        )
    }

    @Composable
    private fun RecordingCard(
        rec: Recording,
        isPlaying: Boolean,
        onPlay: () -> Unit,
        onShare: () -> Unit,
        onDelete: () -> Unit
    ) {
        val name = rec.displayName.ifBlank { rec.type }
        Card(
            colors = CardDefaults.cardColors(containerColor = Surface),
            shape = RoundedCornerShape(20.dp), modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                Modifier.fillMaxWidth().padding(14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    Modifier.size(48.dp).clip(CircleShape)
                        .background(avatarColorFor(rec.type + name)),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        name.firstOrNull()?.uppercase() ?: "?",
                        color = Color.White, fontWeight = FontWeight.Bold, fontSize = 20.sp
                    )
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        name, color = TextPrimary, fontWeight = FontWeight.SemiBold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        "${rec.type}  •  ${rec.formattedDate()}",
                        color = TextSecondary, style = MaterialTheme.typography.bodySmall
                    )
                    Spacer(Modifier.height(6.dp))
                    AssistChip(
                        onClick = {},
                        leadingIcon = {
                            Icon(Icons.Default.Schedule, null, modifier = Modifier.size(14.dp))
                        },
                        label = { Text(rec.formattedDuration()) },
                        colors = AssistChipDefaults.assistChipColors(
                            containerColor = SurfaceVariant, labelColor = TextSecondary
                        ),
                        border = null,
                        modifier = Modifier.height(26.dp)
                    )
                }
                FilledTonalIconButton(
                    onClick = onPlay,
                    colors = IconButtonDefaults.filledTonalIconButtonColors(
                        containerColor = RecordRed, contentColor = Color.White
                    ),
                    modifier = Modifier.size(44.dp)
                ) {
                    Icon(
                        if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                        if (isPlaying) stringResource(R.string.action_pause) else stringResource(R.string.action_play)
                    )
                }
                IconButton(onClick = onShare) {
                    Icon(Icons.Default.Share, stringResource(R.string.action_share), tint = TextSecondary)
                }
                IconButton(onClick = onDelete) {
                    Icon(Icons.Default.Delete, stringResource(R.string.action_delete), tint = RecordRed)
                }
            }
        }
    }

    @Composable
    private fun SettingsPanel(onClose: () -> Unit, onCheckUpdates: () -> Unit) {
        var pin by remember { mutableStateOf("") }
        var excluded by remember { mutableStateOf(lock.excludedNumbers) }
        var recordAll by remember { mutableStateOf(lock.recordAll) }
        var language by remember { mutableStateOf(lock.appLanguage) }
        val ctx = LocalContext.current
        val languageOptions = listOf(
            "" to stringResource(R.string.lang_system),
            "en" to stringResource(R.string.lang_english),
            "ar" to stringResource(R.string.lang_arabic),
            "de" to stringResource(R.string.lang_german)
        )
        Card(
            colors = CardDefaults.cardColors(containerColor = Surface),
            shape = RoundedCornerShape(20.dp), modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    stringResource(R.string.settings_title),
                    color = TextPrimary, fontWeight = FontWeight.Bold,
                    style = MaterialTheme.typography.titleMedium
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        stringResource(R.string.settings_record_all),
                        color = TextPrimary, modifier = Modifier.weight(1f)
                    )
                    Switch(checked = recordAll, onCheckedChange = {
                        recordAll = it; lock.recordAll = it
                    })
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            stringResource(R.string.update_check),
                            color = TextPrimary, fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            "v${BuildConfig.VERSION_NAME}",
                            color = TextSecondary, style = MaterialTheme.typography.bodySmall
                        )
                    }
                    OutlinedButton(
                        onClick = onCheckUpdates,
                        shape = RoundedCornerShape(16.dp)
                    ) { Text(stringResource(R.string.update_check)) }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            stringResource(R.string.diag_share),
                            color = TextPrimary, fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            stringResource(R.string.diag_share_desc),
                            color = TextSecondary, style = MaterialTheme.typography.bodySmall
                        )
                    }
                    OutlinedButton(
                        onClick = { shareDiagnostics() },
                        shape = RoundedCornerShape(16.dp)
                    ) { Text(stringResource(R.string.diag_share)) }
                }
                Text(
                    stringResource(R.string.settings_language),
                    color = TextPrimary, fontWeight = FontWeight.SemiBold
                )
                Column {
                    languageOptions.forEach { (code, label) ->
                        Row(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                                .clickable {
                                    language = code
                                    changeLanguage(code)
                                }
                                .padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = language == code,
                                onClick = {
                                    language = code
                                    changeLanguage(code)
                                }
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(label, color = TextPrimary)
                        }
                    }
                }
                OutlinedTextField(
                    value = excluded, onValueChange = { excluded = it },
                    label = { Text(stringResource(R.string.settings_excluded_label)) },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = TextPrimary, unfocusedTextColor = TextPrimary
                    )
                )
                OutlinedTextField(
                    value = pin, onValueChange = { pin = it.filter(Char::isDigit).take(8) },
                    label = { Text(stringResource(R.string.settings_pin_label)) },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = TextPrimary, unfocusedTextColor = TextPrimary
                    )
                )
                // Telegram lives on the floating action button now
                // (1.4.0), not as a static button here.
                Button(
                    onClick = {
                        lock.excludedNumbers = excluded
                        if (pin.length >= 4) {
                            lock.setPin(pin)
                            Toast.makeText(ctx, getString(R.string.toast_pin_saved), Toast.LENGTH_SHORT).show()
                        }
                        onClose()
                    },
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = RecordRed)
                ) { Text(stringResource(R.string.save)) }
                Text(
                    stringResource(R.string.settings_voip_hint),
                    color = TextSecondary, style = MaterialTheme.typography.bodySmall
                )
                Text(
                    stringResource(R.string.settings_shizuku_hint),
                    color = TextSecondary, style = MaterialTheme.typography.bodySmall
                )
            }
        }
    }
}
