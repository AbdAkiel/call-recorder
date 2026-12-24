package com.callrecorder.app.security

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * App lock: PIN (SHA-256 + per-device salt, stored in EncryptedSharedPreferences)
 * + optional biometric (BiometricPrompt, handled in MainActivity).
 * No PIN is ever stored in clear text.
 */
class LockManager(context: Context) {

    private val prefs by lazy {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            context, "call_recorder_lock", masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    private val settings by lazy {
        context.getSharedPreferences("call_recorder_settings", Context.MODE_PRIVATE)
    }

    fun isPinSet(): Boolean = prefs.contains("pin_hash")

    fun setPin(pin: String): Boolean {
        if (pin.length < 4) return false
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        prefs.edit()
            .putString("pin_salt", salt.joinToString(",") { it.toString() })
            .putString("pin_hash", hash(pin, salt))
            .apply()
        return true
    }

    fun verifyPin(pin: String): Boolean {
        val saltStr = prefs.getString("pin_salt", null) ?: return false
        val salt = saltStr.split(",").map { it.toByte() }.toByteArray()
        return prefs.getString("pin_hash", null) == hash(pin, salt)
    }

    private fun hash(pin: String, salt: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(salt)
        return digest.digest(pin.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    // ---- settings (plain prefs are fine: no secrets here) ----
    /** App language override: "" = system default, otherwise "en", "ar" or "de". */
    var appLanguage: String
        get() = settings.getString("app_language", "") ?: ""
        set(v) = settings.edit().putString("app_language", v).apply()

    var recordAll: Boolean
        get() = settings.getBoolean("record_all", true)
        set(v) = settings.edit().putBoolean("record_all", v).apply()

    var excludedNumbers: String
        get() = settings.getString("excluded_numbers", "") ?: ""
        set(v) = settings.edit().putString("excluded_numbers", v).apply()

    var autoDeleteDays: Int
        get() = settings.getInt("auto_delete_days", 0) // 0 = keep forever
        set(v) = settings.edit().putInt("auto_delete_days", v).apply()

    fun isExcluded(number: String?): Boolean {
        if (number.isNullOrBlank()) return false
        return excludedNumbers.split(",", ";", "\n")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .any { number.contains(it) || it.contains(number) }
    }
}
