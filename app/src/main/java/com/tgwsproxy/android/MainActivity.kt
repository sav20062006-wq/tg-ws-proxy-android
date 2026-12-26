package com.tgwsproxy.android

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.chaquo.python.Python
import com.tgwsproxy.android.databinding.ActivityMainBinding
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: ProxyPreferences
    private val uiHandler = Handler(Looper.getMainLooper())
    private var pendingStartAfterPermission = false

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        if (pendingStartAfterPermission) {
            pendingStartAfterPermission = false
            launchForegroundService()
        }
    }

    private val statsUpdater = object : Runnable {
        override fun run() {
            updateUiState()
            uiHandler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        prefs = ProxyPreferences(this)

        binding.swDpiFrag.isChecked = prefs.dpiFragEnabled
        binding.swDoh.isChecked = prefs.dohEnabled
        binding.swAutostart.isChecked = prefs.autostartEnabled

        binding.swDpiFrag.setOnCheckedChangeListener { _, isChecked ->
            prefs.dpiFragEnabled = isChecked
        }
        binding.swDoh.setOnCheckedChangeListener { _, isChecked ->
            prefs.dohEnabled = isChecked
        }
        binding.swAutostart.setOnCheckedChangeListener { _, isChecked ->
            prefs.autostartEnabled = isChecked
        }

        binding.btnToggle.setOnClickListener {
            if (ProxyForegroundService.isRunning) {
                val stopIntent = Intent(this, ProxyForegroundService::class.java).apply {
                    action = ProxyForegroundService.ACTION_STOP
                }
                startService(stopIntent)
            } else {
                requestNotificationPermissionAndStart()
            }
            uiHandler.postDelayed({ updateUiState() }, 300)
        }

        binding.btnConnectTelegram.setOnClickListener {
            val uri = Uri.parse("tg://socks?server=127.0.0.1&port=${prefs.port}")
            val intent = Intent(Intent.ACTION_VIEW, uri)
            try {
                startActivity(intent)
            } catch (_: Exception) {
                Toast.makeText(this, "Telegram не найден на устройстве", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnBatteryOpt.setOnClickListener {
            openBatteryOptimizationDialog()
        }

        ProxyForegroundService.onLogUpdated = { text ->
            runOnUiThread {
                binding.tvLog.text = text
                binding.logScroll.post { binding.logScroll.fullScroll(android.view.View.FOCUS_DOWN) }
            }
        }
        binding.tvLog.text = ProxyForegroundService.getLogs()
    }

    private fun requestNotificationPermissionAndStart() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                pendingStartAfterPermission = true
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        launchForegroundService()
    }

    private fun launchForegroundService() {
        val startIntent = Intent(this, ProxyForegroundService::class.java).apply {
            action = ProxyForegroundService.ACTION_START
        }
        ContextCompat.startForegroundService(this, startIntent)
    }

    private fun openBatteryOptimizationDialog() {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            Toast.makeText(this, "Оптимизация батареи уже отключена", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    override fun onResume() {
        super.onResume()
        uiHandler.post(statsUpdater)
    }

    override fun onPause() {
        uiHandler.removeCallbacks(statsUpdater)
        super.onPause()
    }

    private fun updateUiState() {
        val running = ProxyForegroundService.isRunning
        if (running) {
            binding.tvStatus.text = getString(R.string.status_running)
            binding.tvStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_green))
            binding.btnToggle.text = getString(R.string.btn_stop)
        } else {
            binding.tvStatus.text = getString(R.string.status_stopped)
            binding.tvStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_red))
            binding.btnToggle.text = getString(R.string.btn_start)
        }

        try {
            val pyModule = Python.getInstance().getModule("android_entry")
            val json = JSONObject(pyModule.callAttr("get_traffic_stats").toString())
            val kbIn = json.optLong("in", 0) / 1024
            val kbOut = json.optLong("out", 0) / 1024
            binding.tvTraffic.text = "↓ $kbIn KB  ↑ $kbOut KB"
        } catch (_: Exception) {
        }
    }
}
