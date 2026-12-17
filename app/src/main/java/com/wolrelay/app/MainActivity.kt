package com.wolrelay.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.MotionEvent
import android.widget.ScrollView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.wolrelay.app.core.ConfigManager
import com.wolrelay.app.core.LogBus
import com.wolrelay.app.core.RelayConfig
import com.wolrelay.app.core.WolSender
import com.wolrelay.app.databinding.ActivityMainBinding
import com.wolrelay.app.service.WolRelayService
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var configManager: ConfigManager

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            LogBus.i("已授予通知权限")
        } else {
            LogBus.w("未授予通知权限，后台前台服务状态栏通知将不可见")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        configManager = ConfigManager(this)
        loadConfigIntoForm()
        setupListeners()
        observeState()
        requestNotificationPermissionIfNeeded()
    }

    private fun loadConfigIntoForm() {
        val config = configManager.load()
        binding.etBrokerHost.setText(config.brokerHost)
        binding.etBrokerPort.setText(config.brokerPort.toString())
        binding.etUsername.setText(config.username)
        binding.etPassword.setText(config.password)
        binding.etTopic.setText(config.topic)
        binding.etHmacSecret.setText(config.hmacSecret)
        binding.etTargetMac.setText(config.targetMac)
        binding.switchAutoStart.isChecked = config.autoStart
    }

    private fun readConfigFromForm(): RelayConfig {
        val port = binding.etBrokerPort.text?.toString()?.trim()?.toIntOrNull()
            ?: RelayConfig.DEFAULT_BROKER_PORT
        return RelayConfig(
            brokerHost = binding.etBrokerHost.text?.toString().orEmpty().trim(),
            brokerPort = port,
            username = binding.etUsername.text?.toString().orEmpty().trim(),
            password = binding.etPassword.text?.toString().orEmpty(),
            topic = binding.etTopic.text?.toString().orEmpty().trim(),
            hmacSecret = binding.etHmacSecret.text?.toString().orEmpty(),
            targetMac = binding.etTargetMac.text?.toString().orEmpty().trim(),
            autoStart = binding.switchAutoStart.isChecked
        )
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupListeners() {
        binding.btnToggleService.setOnClickListener {
            if (LogBus.serviceRunning.value) {
                WolRelayService.stop(this)
                Toast.makeText(this, "正在停止中继服务", Toast.LENGTH_SHORT).show()
            } else {
                val config = readConfigFromForm()
                val error = config.validateForService()
                if (error != null) {
                    Toast.makeText(this, error, Toast.LENGTH_LONG).show()
                    LogBus.w("配置校验未通过：$error")
                    return@setOnClickListener
                }
                configManager.save(config)
                LogBus.i("配置已保存，正在启动中继服务")
                WolRelayService.start(this)
            }
        }

        binding.btnTestWol.setOnClickListener {
            val mac = binding.etTargetMac.text?.toString().orEmpty().trim()
            if (!WolSender.isValidMac(mac)) {
                val msg = "目标 MAC 地址无效，请先填写正确 MAC"
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                LogBus.w("本地测试唤醒取消：$msg")
                return@setOnClickListener
            }

            binding.btnTestWol.isEnabled = false
            lifecycleScope.launch {
                try {
                    LogBus.i("开始本地测试唤醒: MAC=$mac")
                    val result = WolSender.sendWakeOnLan(mac)
                    if (result.isSuccess) {
                        val msg = "测试包已发送 (${result.packetsSent} 包 -> ${result.targets.joinToString()})"
                        LogBus.i(msg)
                        Toast.makeText(this@MainActivity, "本地唤醒包已发送", Toast.LENGTH_SHORT).show()
                    } else {
                        val err = result.errors.joinToString("; ")
                        LogBus.e("本地测试唤醒失败: $err")
                        Toast.makeText(this@MainActivity, "发包失败，请查看日志", Toast.LENGTH_SHORT).show()
                    }
                    if (result.errors.isNotEmpty() && result.isSuccess) {
                        LogBus.w("部分广播目标异常: ${result.errors.joinToString("; ")}")
                    }
                } catch (e: Exception) {
                    LogBus.e("本地测试唤醒异常", e)
                    Toast.makeText(this@MainActivity, "发包异常: ${e.message}", Toast.LENGTH_SHORT).show()
                } finally {
                    binding.btnTestWol.isEnabled = true
                }
            }
        }

        binding.btnBatteryOptimization.setOnClickListener {
            openBatteryOptimizationSettings()
        }

        binding.btnClearLogs.setOnClickListener {
            LogBus.clear()
        }

        // 允许日志框在内层独立滚动，避免与外层 ScrollView 滑动冲突
        binding.scrollLogs.setOnTouchListener { view, event ->
            if (event.action == MotionEvent.ACTION_DOWN || event.action == MotionEvent.ACTION_MOVE) {
                view.parent?.requestDisallowInterceptTouchEvent(true)
            } else if (event.action == MotionEvent.ACTION_UP || event.action == MotionEvent.ACTION_CANCEL) {
                view.parent?.requestDisallowInterceptTouchEvent(false)
            }
            false
        }
    }

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    LogBus.serviceRunning.collect { running ->
                        binding.tvServiceStatus.text = getString(
                            if (running) R.string.status_service_running else R.string.status_service_stopped
                        )
                        binding.tvServiceStatus.setTextColor(
                            if (running) Color.parseColor("#2E7D32") else Color.parseColor("#757575")
                        )
                        binding.btnToggleService.text = getString(
                            if (running) R.string.btn_stop_service else R.string.btn_save_and_start
                        )
                    }
                }

                launch {
                    LogBus.connectionState.collect { state ->
                        binding.tvMqttStatus.text = state.displayName
                        val colorHex = when (state) {
                            LogBus.ConnectionState.CONNECTED -> "#2E7D32"
                            LogBus.ConnectionState.CONNECTING,
                            LogBus.ConnectionState.RECONNECTING -> "#EF6C00"
                            LogBus.ConnectionState.NETWORK_UNAVAILABLE -> "#C62828"
                            LogBus.ConnectionState.STOPPED -> "#757575"
                        }
                        binding.tvMqttStatus.setTextColor(Color.parseColor(colorHex))
                    }
                }

                launch {
                    LogBus.logs.collect { entries ->
                        binding.tvLogs.text = if (entries.isEmpty()) {
                            getString(R.string.logs_empty)
                        } else {
                            entries.joinToString("\n")
                        }
                        binding.scrollLogs.post {
                            binding.scrollLogs.fullScroll(ScrollView.FOCUS_DOWN)
                        }
                    }
                }
            }
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    @SuppressLint("BatteryLife")
    private fun openBatteryOptimizationSettings() {
        val powerManager = getSystemService(PowerManager::class.java)
        val alreadyIgnoring = powerManager.isIgnoringBatteryOptimizations(packageName)
        if (alreadyIgnoring) {
            Toast.makeText(this, "当前已加入电池优化白名单", Toast.LENGTH_SHORT).show()
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Exception) {
            }
            return
        }

        try {
            val requestIntent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(requestIntent)
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (e: Exception) {
                LogBus.e("无法打开电池优化设置页", e)
                Toast.makeText(this, "无法打开电池优化设置，请在系统设置中手动放行", Toast.LENGTH_LONG).show()
            }
        }
    }
}
