package com.tgwsproxy.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.chaquo.python.PyObject
import com.chaquo.python.Python

class ProxyForegroundService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private var connectivityManager: ConnectivityManager? = null
    private var pyModule: PyObject? = null
    private var callbackRegistered = false

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            ensureWakeLockHeld()
            try {
                pyModule?.callAttr("trigger_reconnect")
            } catch (_: Exception) {
            }
        }

        override fun onLost(network: Network) {
            appendLog("Сеть потеряна, ожидание переподключения...")
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        pyModule = Python.getInstance().getModule("android_entry")
        connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        registerNetworkCallbackSafe()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopProxyCore()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                startForeground(NOTIFICATION_ID, buildNotification())
                ensureWakeLockHeld()
                registerNetworkCallbackSafe()
                startProxyCore()
                return START_STICKY
            }
        }
    }

    private fun registerNetworkCallbackSafe() {
        if (callbackRegistered) return
        try {
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            connectivityManager?.registerNetworkCallback(request, networkCallback)
            callbackRegistered = true
        } catch (_: Exception) {
        }
    }

    private fun startProxyCore() {
        val prefs = ProxyPreferences(this)
        isRunning = true
        appendLog("Запуск локального сервера на 127.0.0.1:${prefs.port}...")
        try {
            pyModule?.callAttr(
                "start_proxy",
                prefs.port,
                prefs.dpiFragEnabled,
                prefs.dohEnabled,
                0
            )
        } catch (e: Exception) {
            appendLog("Ошибка запуска Python-ядра: ${e.message}")
            isRunning = false
        }
    }

    private fun stopProxyCore() {
        isRunning = false
        try {
            pyModule?.callAttr("stop_proxy")
        } catch (_: Exception) {
        }
        releaseWakeLock()
        appendLog("Прокси остановлен")
    }

    private fun ensureWakeLockHeld() {
        if (wakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TgWsProxy::CoreWakeLock").apply {
                setReferenceCounted(false)
            }
        }
        if (wakeLock?.isHeld == false) {
            wakeLock?.acquire(WAKE_LOCK_TIMEOUT_MS)
        }
    }

    private fun releaseWakeLock() {
        if (wakeLock?.isHeld == true) {
            wakeLock?.release()
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "TG WS Proxy Service",
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val pendingOpen = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("TG WS Proxy")
            .setContentText("Локальный прокси активен (127.0.0.1)")
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentIntent(pendingOpen)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        stopProxyCore()
        if (callbackRegistered) {
            try {
                connectivityManager?.unregisterNetworkCallback(networkCallback)
            } catch (_: Exception) {
            }
            callbackRegistered = false
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_START = "com.tgwsproxy.android.ACTION_START"
        const val ACTION_STOP = "com.tgwsproxy.android.ACTION_STOP"
        private const val CHANNEL_ID = "tg_ws_proxy_channel"
        private const val NOTIFICATION_ID = 1001
        private const val WAKE_LOCK_TIMEOUT_MS = 6 * 60 * 60 * 1000L

        @Volatile
        var isRunning: Boolean = false

        private val logLines = mutableListOf<String>()
        var onLogUpdated: ((String) -> Unit)? = null

        fun appendLog(line: String) {
            synchronized(logLines) {
                if (logLines.size > 200) logLines.removeAt(0)
                logLines.add(line)
                val fullText = logLines.joinToString("\n")
                onLogUpdated?.invoke(fullText)
            }
        }

        fun getLogs(): String {
            synchronized(logLines) {
                return logLines.joinToString("\n")
            }
        }
    }
}
