package com.yaleem.ai.data

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/**
 * Everything secret lives here, encrypted at rest with a key held in the Android Keystore.
 *
 * No key is ever compiled into the APK — the user pastes their own GEMINI_API_KEY,
 * GROQ_API_KEY and HUB_WEBHOOK_URL into the Keys tab, and they land in
 * EncryptedSharedPreferences (AES-256-GCM values, AES-256-SIV keys).
 */
class SettingsStore(context: Context) {

    private val prefs: SharedPreferences = run {
        val masterKey = MasterKey.Builder(context.applicationContext)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            context.applicationContext,
            FILE_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    var geminiApiKey: String
        get() = prefs.getString(KEY_GEMINI, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_GEMINI, value.trim()).apply()

    var groqApiKey: String
        get() = prefs.getString(KEY_GROQ, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_GROQ, value.trim()).apply()

    /** The hub's inbound endpoint, e.g. http://192.168.1.20:8787/inbound */
    var hubWebhookUrl: String
        get() = prefs.getString(KEY_HUB_URL, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_HUB_URL, value.trim()).apply()

    val hasAnyAiKey: Boolean
        get() = geminiApiKey.isNotBlank() || groqApiKey.isNotBlank()

    private companion object {
        const val FILE_NAME = "yaleem_secure_prefs"
        const val KEY_GEMINI = "gemini_api_key"
        const val KEY_GROQ = "groq_api_key"
        const val KEY_HUB_URL = "hub_webhook_url"
    }
}
