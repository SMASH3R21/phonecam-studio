package com.phonecam.studio.ui

import android.content.Context
import android.os.Build
import java.util.UUID

data class ConnectionConfig(
    val transport: String, // "usb" or "wifi"
    val host: String,
    val port: Int,
    val token: String,
    val deviceName: String,
    val trustLocalCert: Boolean,
    val deviceId: String,
) {
    fun buildWebSocketUrl(): String {
        val scheme = if (transport == "usb") "ws" else "wss"
        val resolvedHost = if (transport == "usb") "127.0.0.1" else host.ifBlank { "192.168.1.10" }
        val resolvedPort = port.coerceIn(1, 65535)
        val tokenParam = if (token.isNotBlank()) "&token=${java.net.URLEncoder.encode(token, "UTF-8")}" else ""
        return "$scheme://$resolvedHost:$resolvedPort/ws/phone?transport=$transport$tokenParam"
    }
}

class SettingsPrefs(context: Context) {
    private val prefs = context.getSharedPreferences("phonecam_prefs", Context.MODE_PRIVATE)

    fun load(): ConnectionConfig {
        val existingId = prefs.getString("device_id", null) ?: run {
            val fresh = "android-${UUID.randomUUID().toString().take(8)}"
            prefs.edit().putString("device_id", fresh).apply()
            fresh
        }
        val defaultName = "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}"
        return ConnectionConfig(
            transport = prefs.getString("transport", "usb") ?: "usb",
            host = prefs.getString("host", "192.168.1.10") ?: "192.168.1.10",
            port = prefs.getInt("port", 8765),
            token = prefs.getString("token", "") ?: "",
            deviceName = prefs.getString("device_name", defaultName) ?: defaultName,
            trustLocalCert = prefs.getBoolean("trust_local_cert", true),
            deviceId = existingId,
        )
    }

    fun save(config: ConnectionConfig) {
        prefs.edit()
            .putString("transport", config.transport)
            .putString("host", config.host)
            .putInt("port", config.port)
            .putString("token", config.token)
            .putString("device_name", config.deviceName)
            .putBoolean("trust_local_cert", config.trustLocalCert)
            .apply()
    }
}
