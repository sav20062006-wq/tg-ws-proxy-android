package com.tgwsproxy.android

import android.content.Context

class ProxyPreferences(context: Context) {
    private val prefs = context.getSharedPreferences("tg_ws_proxy_prefs", Context.MODE_PRIVATE)

    var port: Int
        get() = prefs.getInt(KEY_PORT, 1080)
        set(value) = prefs.edit().putInt(KEY_PORT, value).apply()

    var dpiFragEnabled: Boolean
        get() = prefs.getBoolean(KEY_DPI_FRAG, true)
        set(value) = prefs.edit().putBoolean(KEY_DPI_FRAG, value).apply()

    var dohEnabled: Boolean
        get() = prefs.getBoolean(KEY_DOH, true)
        set(value) = prefs.edit().putBoolean(KEY_DOH, value).apply()

    var autostartEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTOSTART, false)
        set(value) = prefs.edit().putBoolean(KEY_AUTOSTART, value).apply()

    companion object {
        private const val KEY_PORT = "proxy_port"
        private const val KEY_DPI_FRAG = "dpi_frag_enabled"
        private const val KEY_DOH = "doh_enabled"
        private const val KEY_AUTOSTART = "autostart_enabled"
    }
}
