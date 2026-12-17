package com.wolsender.app

import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.wolsender.app.core.SenderConfig
import com.wolsender.app.core.SenderConfigManager
import com.wolsender.app.databinding.ActivitySettingsBinding

class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private lateinit var configManager: SenderConfigManager

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        configManager = SenderConfigManager(this)

        binding.toolbar.setNavigationOnClickListener {
            finish()
        }

        loadConfigIntoForm()

        binding.btnSaveSettings.setOnClickListener {
            val updated = SenderConfig(
                brokerHost = binding.etBrokerHost.text?.toString().orEmpty().trim(),
                appId = binding.etAppId.text?.toString().orEmpty().trim(),
                appSecret = binding.etAppSecret.text?.toString().orEmpty().trim(),
                topic = binding.etTopic.text?.toString().orEmpty().trim(),
                hmacSecret = binding.etHmacSecret.text?.toString().orEmpty().trim(),
                confirmBeforeSend = binding.switchConfirmBeforeSend.isChecked
            )
            configManager.save(updated)
            Toast.makeText(this, R.string.toast_config_saved, Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    private fun loadConfigIntoForm() {
        val config = configManager.load()
        binding.etBrokerHost.setText(config.brokerHost)
        binding.etAppId.setText(config.appId)
        binding.etAppSecret.setText(config.appSecret)
        binding.etTopic.setText(config.topic)
        binding.etHmacSecret.setText(config.hmacSecret)
        binding.switchConfirmBeforeSend.isChecked = config.confirmBeforeSend
    }
}
