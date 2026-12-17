package com.wolsender.app

import android.os.Bundle
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.wolsender.app.core.ConnectionMode
import com.wolsender.app.core.DirectScheme
import com.wolsender.app.core.SenderConfig
import com.wolsender.app.core.SenderConfigManager
import com.wolsender.app.core.SenderProfileStore
import com.wolsender.app.databinding.ActivitySettingsBinding
import com.wolsender.app.widget.WakeWidgetProvider

class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private lateinit var configManager: SenderConfigManager

    private var workingPresets: MutableList<SenderConfig> = mutableListOf()
    private var editingPresetId: String = ""
    private var suppressSpinner = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        configManager = SenderConfigManager(this)

        binding.toolbar.setNavigationOnClickListener {
            finish()
        }

        loadStoreIntoForm()
        setupListeners()
    }

    private fun loadStoreIntoForm() {
        val store = configManager.loadStore()
        workingPresets = store.presets.toMutableList().ifEmpty { mutableListOf(SenderConfig()) }
        editingPresetId = store.activePresetId.takeIf { id -> workingPresets.any { it.id == id } }
            ?: workingPresets.first().id

        refreshPresetSpinner()
        bindCurrentPresetToForm()
    }

    private fun refreshPresetSpinner() {
        val labels = workingPresets.map { "${it.name} (${it.mode.displayName})" }
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, labels).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        suppressSpinner = true
        binding.spinnerEditPreset.adapter = adapter
        val idx = workingPresets.indexOfFirst { it.id == editingPresetId }.coerceAtLeast(0)
        binding.spinnerEditPreset.setSelection(idx)
        suppressSpinner = false
        binding.btnDeletePreset.isEnabled = workingPresets.size > 1
    }

    private fun bindCurrentPresetToForm() {
        val current = workingPresets.firstOrNull { it.id == editingPresetId } ?: return

        binding.etPresetName.setText(current.name)
        if (current.mode == ConnectionMode.DIRECT) {
            binding.rbModeDirect.isChecked = true
        } else {
            binding.rbModeEmqx.isChecked = true
        }
        updateModeCardVisibility(current.mode)

        // EMQX 独立字段
        binding.etBrokerHost.setText(current.brokerHost)
        binding.etAppId.setText(current.appId)
        binding.etAppSecret.setText(current.appSecret)
        binding.etTopic.setText(current.topic)

        // 公网直连独立字段
        if (current.directScheme == DirectScheme.HTTPS) {
            binding.rbSchemeHttps.isChecked = true
        } else {
            binding.rbSchemeHttp.isChecked = true
        }
        binding.etDirectHost.setText(current.directHost)
        binding.etDirectPort.setText(current.directPort.toString())
        binding.etDirectDeviceName.setText(current.directDeviceName)

        // 加密与安全共用字段
        binding.etHmacSecret.setText(current.hmacSecret)
        binding.switchConfirmBeforeSend.isChecked = current.confirmBeforeSend
    }

    private fun syncCurrentPresetFromForm() {
        val idx = workingPresets.indexOfFirst { it.id == editingPresetId }
        if (idx < 0) return
        val old = workingPresets[idx]
        val mode = if (binding.rbModeDirect.isChecked) ConnectionMode.DIRECT else ConnectionMode.EMQX
        val scheme = if (binding.rbSchemeHttps.isChecked) DirectScheme.HTTPS else DirectScheme.HTTP
        val directPort = binding.etDirectPort.text?.toString()?.trim()?.toIntOrNull()
            ?: SenderConfig.DEFAULT_DIRECT_PORT

        workingPresets[idx] = old.copy(
            name = binding.etPresetName.text?.toString().orEmpty().trim().ifBlank { old.name },
            mode = mode,
            brokerHost = binding.etBrokerHost.text?.toString().orEmpty().trim(),
            appId = binding.etAppId.text?.toString().orEmpty().trim(),
            appSecret = binding.etAppSecret.text?.toString().orEmpty().trim(),
            topic = binding.etTopic.text?.toString().orEmpty().trim(),
            directScheme = scheme,
            directHost = binding.etDirectHost.text?.toString().orEmpty().trim(),
            directPort = directPort,
            directDeviceName = binding.etDirectDeviceName.text?.toString().orEmpty().trim(),
            hmacSecret = binding.etHmacSecret.text?.toString().orEmpty().trim(),
            confirmBeforeSend = binding.switchConfirmBeforeSend.isChecked
        )
    }

    private fun updateModeCardVisibility(mode: ConnectionMode) {
        binding.cardEmqxConfig.visibility = if (mode == ConnectionMode.EMQX) View.VISIBLE else View.GONE
        binding.cardDirectConfig.visibility = if (mode == ConnectionMode.DIRECT) View.VISIBLE else View.GONE
    }

    private fun setupListeners() {
        binding.spinnerEditPreset.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (suppressSpinner) return
                val target = workingPresets.getOrNull(position) ?: return
                if (target.id == editingPresetId) return
                syncCurrentPresetFromForm()
                editingPresetId = target.id
                bindCurrentPresetToForm()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        binding.rgConnectionMode.setOnCheckedChangeListener { _, checkedId ->
            val mode = if (checkedId == R.id.rbModeDirect) ConnectionMode.DIRECT else ConnectionMode.EMQX
            updateModeCardVisibility(mode)
        }

        binding.btnAddPreset.setOnClickListener {
            syncCurrentPresetFromForm()
            val current = workingPresets.firstOrNull { it.id == editingPresetId }
            val created = SenderConfig(
                name = "电脑 ${workingPresets.size + 1}",
                mode = current?.mode ?: ConnectionMode.EMQX,
                // 默认继承服务器地址方便同家多机录入，其余密钥/Topic留空
                brokerHost = current?.brokerHost.orEmpty(),
                appId = current?.appId.orEmpty(),
                appSecret = current?.appSecret.orEmpty(),
                directScheme = current?.directScheme ?: DirectScheme.HTTP,
                directHost = current?.directHost.orEmpty(),
                directPort = current?.directPort ?: SenderConfig.DEFAULT_DIRECT_PORT
            )
            workingPresets.add(created)
            editingPresetId = created.id
            refreshPresetSpinner()
            bindCurrentPresetToForm()
            Toast.makeText(this, "已新建预设「${created.name}」", Toast.LENGTH_SHORT).show()
        }

        binding.btnDeletePreset.setOnClickListener {
            if (workingPresets.size <= 1) {
                Toast.makeText(this, "至少保留 1 个设备预设", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val current = workingPresets.firstOrNull { it.id == editingPresetId } ?: return@setOnClickListener
            MaterialAlertDialogBuilder(this)
                .setTitle("删除设备预设")
                .setMessage("确认删除预设「${current.name}」？")
                .setNegativeButton("取消", null)
                .setPositiveButton("删除") { _, _ ->
                    workingPresets.removeAll { it.id == current.id }
                    editingPresetId = workingPresets.first().id
                    refreshPresetSpinner()
                    bindCurrentPresetToForm()
                    configManager.saveStore(
                        SenderProfileStore(presets = workingPresets.toList(), activePresetId = editingPresetId)
                    )
                    WakeWidgetProvider.updateAllWidgets(this)
                    Toast.makeText(this, "已删除预设", Toast.LENGTH_SHORT).show()
                }
                .show()
        }

        binding.btnSaveSettings.setOnClickListener {
            syncCurrentPresetFromForm()
            val current = workingPresets.firstOrNull { it.id == editingPresetId }
            if (current != null && current.mode == ConnectionMode.DIRECT) {
                val rawPort = binding.etDirectPort.text?.toString()?.trim()?.toIntOrNull()
                if (rawPort == null || rawPort !in 1..65535) {
                    Toast.makeText(this, "直连端口必须在 1 ~ 65535 之间", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
            }

            configManager.saveStore(
                SenderProfileStore(
                    presets = workingPresets.toList(),
                    activePresetId = editingPresetId
                )
            )
            WakeWidgetProvider.updateAllWidgets(this)
            Toast.makeText(this, R.string.toast_config_saved, Toast.LENGTH_SHORT).show()
            finish()
        }
    }
}
