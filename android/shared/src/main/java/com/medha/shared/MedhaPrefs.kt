package com.medha.shared

import android.content.Context
import android.content.SharedPreferences

class MedhaPrefs(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("medha_prefs", Context.MODE_PRIVATE)

    var serverUrl: String
        get() = prefs.getString(KEY_SERVER_URL, DEFAULT_SERVER_URL) ?: DEFAULT_SERVER_URL
        set(value) = prefs.edit().putString(KEY_SERVER_URL, value.trim().trimEnd('/')).apply()

    var deviceToken: String?
        get() = prefs.getString(KEY_DEVICE_TOKEN, null)
        set(value) = prefs.edit().putString(KEY_DEVICE_TOKEN, value).apply()

    var deviceName: String
        get() = prefs.getString(KEY_DEVICE_NAME, "Medhā Device") ?: "Medhā Device"
        set(value) = prefs.edit().putString(KEY_DEVICE_NAME, value).apply()

    val isPaired: Boolean
        get() = !deviceToken.isNullOrBlank()

    fun clearPairing() {
        prefs.edit().remove(KEY_DEVICE_TOKEN).apply()
    }

    companion object {
        const val DEFAULT_SERVER_URL = "https://medha.up.railway.app"
        private const val KEY_SERVER_URL = "server_url"
        private const val KEY_DEVICE_TOKEN = "device_token"
        private const val KEY_DEVICE_NAME = "device_name"
    }
}
