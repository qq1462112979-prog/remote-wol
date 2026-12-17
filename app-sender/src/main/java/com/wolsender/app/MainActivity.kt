package com.wolsender.app

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.wolsender.app.core.ConnectionMode
import com.wolsender.app.core.EmqxPublishClient
import com.wolsender.app.core.PayloadSigner
import com.wolsender.app.core.SenderConfig
import com.wolsender.app.core.SenderConfigManager
import com.wolsender.app.databinding.ActivityMainBinding
import com.wolsender.app.widget.WakeWidgetProvider
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var configManager: SenderConfigManager

    private var presets: List<SenderConfig> = emptyList()
    private var suppressSpinner = false
    private var isSending = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        configManager = SenderConfigManager(this)
        setupToolbar()
        setupActions()
        refreshPresetUi()
    }

    override fun onResume() {
        super.onResume()
        refreshPresetUi()
    }

    private fun setupToolbar() {
        binding.toolbar.setOnMenuItemClickListener { item ->
            if (item.itemId == R.id.action_settings) {
                openSettings()
                true
            } else {
                false
            }
        }
    }

    private fun setupActions() {
        binding.spinnerPresets.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (suppressSpinner) return
                val selected = presets.getOrNull(position) ?: return
                configManager.selectActivePreset(selected.id)
                renderActiveSummary(selected)
                WakeWidgetProvider.updateAllWidgets(this@MainActivity)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        binding.tvConfigSummary.setOnClickListener {
            openSettings()
        }

        binding.btnWake.setOnClickListener {
            if (isSending) return@setOnClickListener

            val config = configManager.load()
            if (!config.isComplete()) {
                Toast.makeText(this, R.string.toast_config_incomplete, Toast.LENGTH_LONG).show()
                openSettings()
                return@setOnClickListener
            }

            if (config.confirmBeforeSend) {
                MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.dialog_confirm_title)
                    .setMessage("确认通过「${config.mode.displayName}」唤醒「${config.name}」？")
                    .setNegativeButton(R.string.dialog_confirm_negative, null)
                    .setPositiveButton(R.string.dialog_confirm_positive) { _, _ ->
                        triggerWake(config)
                    }
                    .show()
            } else {
                triggerWake(config)
            }
        }
    }

    private fun refreshPresetUi() {
        val store = configManager.loadStore()
        presets = store.presets
        val labels = presets.map { it.name }
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, labels).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }

        suppressSpinner = true
        binding.spinnerPresets.adapter = adapter
        val activeIdx = presets.indexOfFirst { it.id == store.activePresetId }.coerceAtLeast(0)
        binding.spinnerPresets.setSelection(activeIdx)
        suppressSpinner = false

        renderActiveSummary(store.activePreset)
    }

    private fun renderActiveSummary(config: SenderConfig) {
        binding.tvModeBadge.text = config.mode.displayName
        when (config.mode) {
            ConnectionMode.EMQX -> {
                binding.tvModeBadge.setTextColor(Color.parseColor("#1565C0"))
                binding.tvModeBadge.setBackgroundColor(Color.parseColor("#E3F2FD"))
            }

            ConnectionMode.DIRECT -> {
                binding.tvModeBadge.setTextColor(Color.parseColor("#00695C"))
                binding.tvModeBadge.setBackgroundColor(Color.parseColor("#E0F2F1"))
            }
        }

        if (!config.isComplete()) {
            binding.tvConfigSummary.text = getString(R.string.config_not_ready)
            return
        }

        binding.tvConfigSummary.text = when (config.mode) {
            ConnectionMode.EMQX -> {
                val host = try {
                    PayloadSigner.cleanBrokerHost(config.brokerHost)
                } catch (_: IllegalArgumentException) {
                    config.brokerHost
                }
                "服务器：$host\nTopic：${config.topic}"
            }

            ConnectionMode.DIRECT -> {
                val url = try {
                    PayloadSigner.buildDirectWakeUrl(
                        rawHost = config.directHost,
                        port = config.directPort,
                        scheme = config.directScheme,
                        deviceName = config.directDeviceName
                    )
                } catch (_: IllegalArgumentException) {
                    "${config.directScheme.value}://${config.directHost}:${config.directPort}/wake"
                }
                "直连目标：$url"
            }
        }
    }

    private fun triggerWake(config: SenderConfig) {
        setSendingState(true)
        binding.tvStatusTime.text = "操作时间：${currentTimeString()}（${config.name} · ${config.mode.displayName}）"
        binding.tvStatusMessage.text = getString(R.string.status_sending)
        binding.tvStatusMessage.setTextColor(Color.parseColor("#EF6C00"))
        binding.tvStatusDetail.visibility = View.GONE

        lifecycleScope.launch {
            val result = EmqxPublishClient.sendWakeCommand(config)
            setSendingState(false)
            renderResult(config, result)
        }
    }

    private fun setSendingState(sending: Boolean) {
        isSending = sending
        binding.btnWake.isEnabled = !sending
        binding.btnWake.alpha = if (sending) 0.45f else 1.0f
        binding.btnWake.text = getString(
            if (sending) R.string.btn_sending else R.string.btn_wake_computer
        )
        binding.progressSending.visibility = if (sending) View.VISIBLE else View.GONE
    }

    private fun renderResult(config: SenderConfig, result: EmqxPublishClient.PublishResult) {
        binding.tvStatusTime.text = "最近执行：${currentTimeString()}（${config.name} · ${result.mode.displayName}）"
        when (result) {
            is EmqxPublishClient.PublishResult.Success -> {
                binding.tvStatusMessage.text = "✅ ${result.friendlyMessage}"
                binding.tvStatusMessage.setTextColor(Color.parseColor("#2E7D32"))
                binding.tvStatusDetail.text =
                    "HTTP ${result.httpCode} | ts=${result.ts} | nonce=${result.nonce}"
                binding.tvStatusDetail.visibility = View.VISIBLE
            }

            is EmqxPublishClient.PublishResult.Failure -> {
                binding.tvStatusMessage.text = "❌ ${result.friendlyMessage}"
                binding.tvStatusMessage.setTextColor(Color.parseColor("#C62828"))
                val detailText = result.detail?.takeIf { it.isNotBlank() }
                if (detailText != null) {
                    binding.tvStatusDetail.text = detailText
                    binding.tvStatusDetail.visibility = View.VISIBLE
                } else {
                    binding.tvStatusDetail.visibility = View.GONE
                }
            }
        }
    }

    private fun openSettings() {
        startActivity(Intent(this, SettingsActivity::class.java))
    }

    private fun currentTimeString(): String {
        return SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
    }
}
