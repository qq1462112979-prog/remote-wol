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
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.ScrollView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.wolrelay.app.core.ConfigManager
import com.wolrelay.app.core.DevicePreset
import com.wolrelay.app.core.LogBus
import com.wolrelay.app.core.RelayConfig
import com.wolrelay.app.core.WolSender
import com.wolrelay.app.databinding.ActivityMainBinding
import com.wolrelay.app.service.WolRelayService
import kotlinx.coroutines.launch
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.NetworkInterface

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var configManager: ConfigManager

    private var workingDevices: MutableList<DevicePreset> = mutableListOf()
    private var selectedDeviceId: String = ""
    private var suppressSpinnerSelection = false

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
        workingDevices = config.devices.toMutableList().ifEmpty { mutableListOf(DevicePreset()) }
        selectedDeviceId = config.selectedDeviceId.takeIf { id -> workingDevices.any { it.id == id } }
            ?: workingDevices.first().id

        refreshDeviceSpinner()
        bindSelectedDeviceToForm()

        binding.switchMqttEnabled.isChecked = config.mqttEnabled
        binding.etBrokerHost.setText(config.brokerHost)
        binding.etBrokerPort.setText(config.brokerPort.toString())
        binding.etUsername.setText(config.username)
        binding.etPassword.setText(config.password)
        binding.layoutMqttFields.visibility = if (config.mqttEnabled) View.VISIBLE else View.GONE

        binding.switchDirectEnabled.isChecked = config.directEnabled
        binding.etDirectPort.setText(config.directPort.toString())
        binding.layoutDirectFields.visibility = if (config.directEnabled) View.VISIBLE else View.GONE
        refreshDirectEndpointInfo(config.directPort)

        binding.switchAutoStart.isChecked = config.autoStart
    }

    private fun refreshDeviceSpinner() {
        val labels = workingDevices.map { device ->
            val badge = if (device.enabled) "" else " [已停用]"
            "${device.name}$badge"
        }
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, labels).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        suppressSpinnerSelection = true
        binding.spinnerDevices.adapter = adapter
        val idx = workingDevices.indexOfFirst { it.id == selectedDeviceId }.coerceAtLeast(0)
        binding.spinnerDevices.setSelection(idx)
        suppressSpinnerSelection = false
        binding.btnDeleteDevice.isEnabled = workingDevices.size > 1
    }

    private fun bindSelectedDeviceToForm() {
        val current = workingDevices.firstOrNull { it.id == selectedDeviceId } ?: return
        binding.switchDeviceEnabled.isChecked = current.enabled
        binding.etDeviceName.setText(current.name)
        binding.etTargetMac.setText(current.targetMac)
        binding.etTopic.setText(current.topic)
        binding.etHmacSecret.setText(current.hmacSecret)
    }

    private fun syncCurrentDeviceFromForm() {
        val idx = workingDevices.indexOfFirst { it.id == selectedDeviceId }
        if (idx < 0) return
        val old = workingDevices[idx]
        workingDevices[idx] = old.copy(
            enabled = binding.switchDeviceEnabled.isChecked,
            name = binding.etDeviceName.text?.toString().orEmpty().trim().ifBlank { old.name },
            targetMac = binding.etTargetMac.text?.toString().orEmpty().trim(),
            topic = binding.etTopic.text?.toString().orEmpty().trim(),
            hmacSecret = binding.etHmacSecret.text?.toString().orEmpty().trim()
        )
    }

    private fun readFullConfigFromForm(): RelayConfig {
        syncCurrentDeviceFromForm()
        val mqttPort = binding.etBrokerPort.text?.toString()?.trim()?.toIntOrNull()
            ?: RelayConfig.DEFAULT_BROKER_PORT
        val directPort = binding.etDirectPort.text?.toString()?.trim()?.toIntOrNull()
            ?: RelayConfig.DEFAULT_DIRECT_PORT
        return RelayConfig(
            mqttEnabled = binding.switchMqttEnabled.isChecked,
            brokerHost = binding.etBrokerHost.text?.toString().orEmpty().trim(),
            brokerPort = mqttPort,
            username = binding.etUsername.text?.toString().orEmpty().trim(),
            password = binding.etPassword.text?.toString().orEmpty(),
            directEnabled = binding.switchDirectEnabled.isChecked,
            directPort = directPort,
            devices = workingDevices.toList(),
            selectedDeviceId = selectedDeviceId,
            autoStart = binding.switchAutoStart.isChecked
        )
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupListeners() {
        binding.spinnerDevices.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (suppressSpinnerSelection) return
                val target = workingDevices.getOrNull(position) ?: return
                if (target.id == selectedDeviceId) return
                syncCurrentDeviceFromForm()
                selectedDeviceId = target.id
                bindSelectedDeviceToForm()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        binding.btnAddDevice.setOnClickListener {
            syncCurrentDeviceFromForm()
            val newDevice = DevicePreset(
                name = "电脑 ${workingDevices.size + 1}",
                enabled = true
            )
            workingDevices.add(newDevice)
            selectedDeviceId = newDevice.id
            refreshDeviceSpinner()
            bindSelectedDeviceToForm()
            Toast.makeText(this, "已新建预设「${newDevice.name}」，请填写参数并保存", Toast.LENGTH_SHORT).show()
        }

        binding.btnDeleteDevice.setOnClickListener {
            if (workingDevices.size <= 1) {
                Toast.makeText(this, "至少保留 1 个设备预设", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val current = workingDevices.firstOrNull { it.id == selectedDeviceId } ?: return@setOnClickListener
            MaterialAlertDialogBuilder(this)
                .setTitle("删除设备预设")
                .setMessage("确认删除预设「${current.name}」？")
                .setNegativeButton("取消", null)
                .setPositiveButton("删除") { _, _ ->
                    workingDevices.removeAll { it.id == current.id }
                    selectedDeviceId = workingDevices.first().id
                    refreshDeviceSpinner()
                    bindSelectedDeviceToForm()
                    val persisted = configManager.load().copy(
                        devices = workingDevices.toList(),
                        selectedDeviceId = selectedDeviceId
                    )
                    configManager.save(persisted)
                    WolRelayService.reloadIfRunning(this)
                    Toast.makeText(this, "已删除设备预设", Toast.LENGTH_SHORT).show()
                }
                .show()
        }

        // 独立保存设备预设（不覆盖未保存的服务端表单，服务运行中则热更新）
        binding.btnSaveDevice.setOnClickListener {
            syncCurrentDeviceFromForm()
            refreshDeviceSpinner()
            val existing = configManager.load()
            val updated = existing.copy(
                devices = workingDevices.toList(),
                selectedDeviceId = selectedDeviceId
            )
            configManager.save(updated)
            WolRelayService.reloadIfRunning(this)
            LogBus.i("已保存设备预设配置（共 ${workingDevices.size} 个预设）")
            Toast.makeText(this, "设备预设已保存", Toast.LENGTH_SHORT).show()
        }

        binding.switchMqttEnabled.setOnCheckedChangeListener { _, isChecked ->
            binding.layoutMqttFields.visibility = if (isChecked) View.VISIBLE else View.GONE
        }

        binding.switchDirectEnabled.setOnCheckedChangeListener { _, isChecked ->
            binding.layoutDirectFields.visibility = if (isChecked) View.VISIBLE else View.GONE
            val port = binding.etDirectPort.text?.toString()?.trim()?.toIntOrNull()
                ?: RelayConfig.DEFAULT_DIRECT_PORT
            refreshDirectEndpointInfo(port)
        }

        // 独立保存 EMQX 服务端配置，不影响直连通道运行
        binding.btnSaveMqtt.setOnClickListener {
            val port = binding.etBrokerPort.text?.toString()?.trim()?.toIntOrNull()
            if (binding.switchMqttEnabled.isChecked && (port == null || port !in 1..65535)) {
                Toast.makeText(this, "MQTT 端口必须在 1 ~ 65535 之间", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val existing = configManager.load()
            val updated = existing.copy(
                mqttEnabled = binding.switchMqttEnabled.isChecked,
                brokerHost = binding.etBrokerHost.text?.toString().orEmpty().trim(),
                brokerPort = port ?: existing.brokerPort,
                username = binding.etUsername.text?.toString().orEmpty().trim(),
                password = binding.etPassword.text?.toString().orEmpty()
            )
            configManager.save(updated)
            WolRelayService.reloadIfRunning(this)
            LogBus.i("已独立保存 EMQX 服务端配置")
            Toast.makeText(this, "EMQX 配置已独立保存", Toast.LENGTH_SHORT).show()
        }

        // 独立保存公网直连服务端配置，不影响 EMQX 连接
        binding.btnSaveDirect.setOnClickListener {
            val port = binding.etDirectPort.text?.toString()?.trim()?.toIntOrNull()
            if (binding.switchDirectEnabled.isChecked && (port == null || port !in 1..65535)) {
                Toast.makeText(this, "直连监听端口必须在 1 ~ 65535 之间", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val resolvedPort = port ?: RelayConfig.DEFAULT_DIRECT_PORT
            val existing = configManager.load()
            val updated = existing.copy(
                directEnabled = binding.switchDirectEnabled.isChecked,
                directPort = resolvedPort
            )
            configManager.save(updated)
            refreshDirectEndpointInfo(resolvedPort)
            WolRelayService.reloadIfRunning(this)
            LogBus.i("已独立保存公网直连配置（启用=${updated.directEnabled}, 端口=$resolvedPort）")
            Toast.makeText(this, "公网直连配置已独立保存", Toast.LENGTH_SHORT).show()
        }

        binding.switchAutoStart.setOnCheckedChangeListener { _, isChecked ->
            val existing = configManager.load()
            if (existing.autoStart != isChecked) {
                configManager.save(existing.copy(autoStart = isChecked))
            }
        }

        binding.btnToggleService.setOnClickListener {
            if (LogBus.serviceRunning.value) {
                WolRelayService.stop(this)
                Toast.makeText(this, "正在停止中继服务", Toast.LENGTH_SHORT).show()
            } else {
                val config = readFullConfigFromForm()
                refreshDeviceSpinner()
                val error = config.validateForService()
                if (error != null) {
                    Toast.makeText(this, error, Toast.LENGTH_LONG).show()
                    LogBus.w("配置校验未通过：$error")
                    return@setOnClickListener
                }
                configManager.save(config)
                refreshDirectEndpointInfo(config.directPort)
                LogBus.i("配置已保存，正在启动中继服务")
                WolRelayService.start(this)
            }
        }

        binding.btnTestWol.setOnClickListener {
            val mac = binding.etTargetMac.text?.toString().orEmpty().trim()
            val name = binding.etDeviceName.text?.toString().orEmpty().trim().ifBlank { "当前设备" }
            if (!WolSender.isValidMac(mac)) {
                val msg = "目标 MAC 地址无效，请先填写正确 MAC"
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                LogBus.w("本地测试唤醒取消：$msg")
                return@setOnClickListener
            }

            binding.btnTestWol.isEnabled = false
            lifecycleScope.launch {
                try {
                    LogBus.i("[本地测试][$name] 开始发送 WoL 魔术包: MAC=$mac")
                    val result = WolSender.sendWakeOnLan(mac)
                    if (result.isSuccess) {
                        LogBus.i("[本地测试][$name] 测试包已发送 (${result.packetsSent} 包 -> ${result.targets.joinToString()})")
                        Toast.makeText(this@MainActivity, "本地唤醒包已发送", Toast.LENGTH_SHORT).show()
                    } else {
                        LogBus.e("[本地测试][$name] 发送失败: ${result.errors.joinToString("; ")}")
                        Toast.makeText(this@MainActivity, "发包失败，请查看日志", Toast.LENGTH_SHORT).show()
                    }
                    if (result.errors.isNotEmpty() && result.isSuccess) {
                        LogBus.w("[本地测试][$name] 部分广播目标异常: ${result.errors.joinToString("; ")}")
                    }
                } catch (e: Exception) {
                    LogBus.e("[本地测试][$name] 发包异常", e)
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
                            LogBus.ConnectionState.STOPPED,
                            LogBus.ConnectionState.DISABLED -> "#757575"
                        }
                        binding.tvMqttStatus.setTextColor(Color.parseColor(colorHex))
                    }
                }

                launch {
                    LogBus.directServerState.collect { state ->
                        val port = LogBus.directListenPort.value
                        binding.tvDirectStatus.text =
                            if (state == LogBus.DirectServerState.LISTENING && port != null) {
                                "${state.displayName}:$port"
                            } else {
                                state.displayName
                            }
                        val colorHex = when (state) {
                            LogBus.DirectServerState.LISTENING -> "#2E7D32"
                            LogBus.DirectServerState.ERROR -> "#C62828"
                            LogBus.DirectServerState.STOPPED,
                            LogBus.DirectServerState.DISABLED -> "#757575"
                        }
                        binding.tvDirectStatus.setTextColor(Color.parseColor(colorHex))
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

    private fun refreshDirectEndpointInfo(port: Int) {
        val ipv4List = mutableListOf<String>()
        val ipv6List = mutableListOf<String>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces != null && interfaces.hasMoreElements()) {
                val netIf = interfaces.nextElement()
                if (!netIf.isUp || netIf.isLoopback || netIf.isVirtual) continue
                val addrs = netIf.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr.isLoopbackAddress || addr.isLinkLocalAddress) continue
                    when (addr) {
                        is Inet4Address -> addr.hostAddress?.let { ipv4List.add(it) }
                        is Inet6Address -> {
                            val raw = addr.hostAddress?.substringBefore("%") ?: continue
                            if (!raw.startsWith("fe80", ignoreCase = true)) {
                                ipv6List.add(raw)
                            }
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }

        val info = buildString {
            append("监听接口：POST /wake（支持 ?device=设备名）")
            if (ipv4List.isNotEmpty()) {
                append("\n本机 IPv4：http://${ipv4List.first()}:$port/wake")
            }
            if (ipv6List.isNotEmpty()) {
                append("\n本机 IPv6：http://[${ipv6List.first()}]:$port/wake")
            }
        }
        binding.tvDirectEndpointInfo.text = info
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
