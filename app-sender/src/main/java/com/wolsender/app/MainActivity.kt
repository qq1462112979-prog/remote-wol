package com.wolsender.app

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.wolsender.app.core.EmqxPublishClient
import com.wolsender.app.core.PayloadSigner
import com.wolsender.app.core.SenderConfig
import com.wolsender.app.core.SenderConfigManager
import com.wolsender.app.databinding.ActivityMainBinding
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var configManager: SenderConfigManager
    private var isSending = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        configManager = SenderConfigManager(this)
        setupToolbar()
        setupActions()
        refreshConfigSummary()
    }

    override fun onResume() {
        super.onResume()
        refreshConfigSummary()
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
                    .setMessage(R.string.dialog_confirm_message)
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

    private fun refreshConfigSummary() {
        val config = configManager.load()
        if (!config.isComplete()) {
            binding.tvConfigSummary.text = getString(R.string.config_not_ready)
            return
        }
        val cleanHost = try {
            PayloadSigner.cleanBrokerHost(config.brokerHost)
        } catch (_: IllegalArgumentException) {
            config.brokerHost
        }
        binding.tvConfigSummary.text = "目标服务器：$cleanHost\nTopic：${config.topic}"
    }

    private fun triggerWake(config: SenderConfig) {
        setSendingState(true)
        binding.tvStatusTime.text = "操作时间：${currentTimeString()}"
        binding.tvStatusMessage.text = getString(R.string.status_sending)
        binding.tvStatusMessage.setTextColor(Color.parseColor("#EF6C00"))
        binding.tvStatusDetail.visibility = View.GONE

        lifecycleScope.launch {
            val result = EmqxPublishClient.sendWakeCommand(config)
            setSendingState(false)
            renderResult(result)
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

    private fun renderResult(result: EmqxPublishClient.PublishResult) {
        binding.tvStatusTime.text = "最近执行：${currentTimeString()}"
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
