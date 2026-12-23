package com.openhand.agent.android

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.openhand.agent.R
import com.openhand.agent.core.AgentConfig
import com.openhand.agent.core.AgentRunStatus
import com.openhand.agent.core.EndpointPolicy
import com.openhand.agent.core.VisionMode
import kotlinx.coroutines.launch

/**
 * Main setup and control console for OpenHand (v1.0.4):
 * - Enforces per-origin API key isolation when switching provider presets or editing Base URL.
 * - Uses Android string resources throughout (zero SetTextI18n / HardcodedText warnings).
 * - Displays all 4 honest data-boundary flags per step in the trace log.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var tvAccStatus: TextView
    private lateinit var tvOverlayStatus: TextView
    private lateinit var etBaseUrl: EditText
    private lateinit var etApiKey: EditText
    private lateinit var etModel: EditText
    private lateinit var spVisionMode: Spinner
    private lateinit var cbStrictSafety: CheckBox
    private lateinit var cbProtectWeChat: CheckBox
    private lateinit var cbOfflineDemo: CheckBox
    private lateinit var etGoal: EditText
    private lateinit var tvRunStatus: TextView
    private lateinit var tvLogs: TextView
    private lateinit var btnResume: Button
    private lateinit var btnStop: Button

    /** Tracks the canonical `scheme://host:port` origin currently represented in `etApiKey`. */
    private var activeOriginKey: String = ""
    /** Temporary in-memory unsaved edits per origin so switching providers NEVER leaks keys across domains. */
    private val draftKeysByOrigin = mutableMapOf<String, String>()
    private var suppressOriginWatcher = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        bindViews()
        setupVisionSpinner()
        loadConfigIntoForm()
        setupOriginIsolationWatcher()
        setupClickListeners()
        observeRuntime()
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionBadges()
    }

    private fun bindViews() {
        tvAccStatus = findViewById(R.id.tv_acc_status)
        tvOverlayStatus = findViewById(R.id.tv_overlay_status)
        etBaseUrl = findViewById(R.id.et_base_url)
        etApiKey = findViewById(R.id.et_api_key)
        etModel = findViewById(R.id.et_model)
        spVisionMode = findViewById(R.id.sp_vision_mode)
        cbStrictSafety = findViewById(R.id.cb_strict_safety)
        cbProtectWeChat = findViewById(R.id.cb_protect_wechat)
        cbOfflineDemo = findViewById(R.id.cb_offline_demo)
        etGoal = findViewById(R.id.et_goal)
        tvRunStatus = findViewById(R.id.tv_run_status)
        tvLogs = findViewById(R.id.tv_logs)
        btnResume = findViewById(R.id.btn_resume)
        btnStop = findViewById(R.id.btn_stop)
    }

    private fun setupVisionSpinner() {
        val labels = listOf(
            getString(R.string.vision_smart),
            getString(R.string.vision_always),
            getString(R.string.vision_text_only)
        )
        spVisionMode.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, labels)
    }

    private fun loadConfigIntoForm() {
        val cfg = AgentRuntime.loadConfig(this)
        suppressOriginWatcher = true
        etBaseUrl.setText(cfg.baseUrl)
        activeOriginKey = cfg.boundKeyOrigin
        etApiKey.setText(cfg.apiKey)
        if (activeOriginKey.isNotEmpty() && cfg.apiKey.isNotBlank()) {
            draftKeysByOrigin[activeOriginKey] = cfg.apiKey
        }
        etModel.setText(cfg.model)
        suppressOriginWatcher = false

        spVisionMode.setSelection(
            when (cfg.visionMode) {
                VisionMode.SMART -> 0
                VisionMode.ALWAYS -> 1
                VisionMode.TEXT_ONLY -> 2
            }
        )
        cbStrictSafety.isChecked = cfg.strictSafetyMode
        cbProtectWeChat.isChecked = cfg.protectWeChatCompletely
        cbOfflineDemo.isChecked = cfg.offlineDemoMode
    }

    private fun setupOriginIsolationWatcher() {
        etBaseUrl.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (suppressOriginWatcher) return
                syncKeyFieldToUrl(s?.toString().orEmpty(), notifyUser = false)
            }
        })
    }

    /** Isolates `etApiKey` strictly by canonical `scheme://host:port` origin whenever URL/preset changes. */
    private fun syncKeyFieldToUrl(newBaseUrl: String, notifyUser: Boolean) {
        val newOrigin = EndpointPolicy.originKeyOf(newBaseUrl)
        if (newOrigin == activeOriginKey) return

        // Preserve any draft text under the OLD origin ONLY; never copy it to the NEW origin.
        if (activeOriginKey.isNotEmpty()) {
            val oldTyped = etApiKey.text.toString().trim()
            if (oldTyped.isNotEmpty()) {
                draftKeysByOrigin[activeOriginKey] = oldTyped
            } else {
                draftKeysByOrigin.remove(activeOriginKey)
            }
        }

        activeOriginKey = newOrigin
        if (newOrigin.isEmpty()) {
            etApiKey.setText("")
            if (notifyUser) {
                Toast.makeText(this, getString(R.string.toast_origin_invalid), Toast.LENGTH_SHORT).show()
            }
            return
        }

        val nextKey = draftKeysByOrigin[newOrigin] ?: KeystoreAesGcmVault.getKeyForOrigin(this, newOrigin)
        etApiKey.setText(nextKey)
        if (notifyUser) {
            Toast.makeText(this, getString(R.string.toast_origin_switched, newOrigin), Toast.LENGTH_SHORT).show()
        }
    }

    private fun applyProviderPreset(urlRes: Int, modelRes: Int) {
        val targetUrl = getString(urlRes)
        val targetModel = getString(modelRes)
        // Swap key field BEFORE/WITH URL change so the new provider NEVER inherits the previous provider's key.
        syncKeyFieldToUrl(targetUrl, notifyUser = true)
        suppressOriginWatcher = true
        etBaseUrl.setText(targetUrl)
        etModel.setText(targetModel)
        suppressOriginWatcher = false
        cbOfflineDemo.isChecked = false
    }

    private fun readConfigFromForm(): AgentConfig {
        val baseUrl = etBaseUrl.text.toString().trim()
        val originKey = EndpointPolicy.originKeyOf(baseUrl)
        val mode = when (spVisionMode.selectedItemPosition) {
            1 -> VisionMode.ALWAYS
            2 -> VisionMode.TEXT_ONLY
            else -> VisionMode.SMART
        }
        val key = etApiKey.text.toString().trim()
        if (originKey.isNotEmpty()) {
            if (key.isNotEmpty()) draftKeysByOrigin[originKey] = key else draftKeysByOrigin.remove(originKey)
        }
        return AgentConfig(
            baseUrl = baseUrl,
            apiKey = key,
            model = etModel.text.toString().trim(),
            visionMode = mode,
            strictSafetyMode = cbStrictSafety.isChecked,
            protectWeChatCompletely = cbProtectWeChat.isChecked,
            offlineDemoMode = cbOfflineDemo.isChecked,
            boundKeyOrigin = originKey
        )
    }

    private fun setupClickListeners() {
        findViewById<Button>(R.id.btn_open_acc).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        findViewById<Button>(R.id.btn_open_overlay).setOnClickListener {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        }

        findViewById<Button>(R.id.btn_toggle_hud).setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(this, getString(R.string.toast_need_overlay), Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            requestNotificationPermissionIfNeeded()
            val intent = Intent(this, FloatingHudService::class.java)
            if (AgentRuntime.isHudRunning()) {
                stopService(intent)
                Toast.makeText(this, getString(R.string.toast_hud_closed), Toast.LENGTH_SHORT).show()
            } else {
                ContextCompat.startForegroundService(this, intent)
                Toast.makeText(this, getString(R.string.toast_hud_opened), Toast.LENGTH_SHORT).show()
            }
        }

        findViewById<Button>(R.id.btn_preset_qwen).setOnClickListener {
            applyProviderPreset(R.string.preset_qwen_url, R.string.preset_qwen_model)
        }
        findViewById<Button>(R.id.btn_preset_gemini).setOnClickListener {
            applyProviderPreset(R.string.preset_gemini_url, R.string.preset_gemini_model)
        }
        findViewById<Button>(R.id.btn_preset_openai).setOnClickListener {
            applyProviderPreset(R.string.preset_openai_url, R.string.preset_openai_model)
        }
        findViewById<Button>(R.id.btn_preset_ollama).setOnClickListener {
            applyProviderPreset(R.string.preset_ollama_url, R.string.preset_ollama_model)
        }

        etApiKey.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) {
                window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
        }

        findViewById<Button>(R.id.btn_save_cfg).setOnClickListener {
            etApiKey.clearFocus()
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            val res = AgentRuntime.saveConfig(this, readConfigFromForm())
            if (res.ok) {
                Toast.makeText(this, getString(R.string.toast_cfg_saved), Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, res.warning ?: getString(R.string.toast_cfg_save_err), Toast.LENGTH_LONG).show()
            }
        }

        findViewById<Button>(R.id.btn_start_task).setOnClickListener {
            etApiKey.clearFocus()
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            val cfg = readConfigFromForm()
            val saveRes = AgentRuntime.saveConfig(this, cfg)
            if (!saveRes.ok) {
                Toast.makeText(this, saveRes.warning ?: getString(R.string.toast_cfg_save_err), Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }

            if (!OpenHandAccessibilityService.isConnected()) {
                Toast.makeText(this, getString(R.string.toast_need_acc), Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }

            if (Settings.canDrawOverlays(this) && !AgentRuntime.isHudRunning()) {
                requestNotificationPermissionIfNeeded()
                ContextCompat.startForegroundService(this, Intent(this, FloatingHudService::class.java))
            }

            val goal = etGoal.text.toString().trim()
            AgentRuntime.controller.startTask(goal, cfg)
        }

        btnResume.setOnClickListener {
            AgentRuntime.controller.resumeAfterUser()
        }

        btnStop.setOnClickListener {
            AgentRuntime.controller.emergencyStop()
        }
    }

    private fun observeRuntime() {
        lifecycleScope.launch {
            AgentRuntime.accessibilityConnected.collect {
                refreshPermissionBadges()
            }
        }

        lifecycleScope.launch {
            val yes = getString(R.string.yes_flag)
            val no = getString(R.string.no_flag)
            AgentRuntime.controller.state.collect { st ->
                tvRunStatus.text = getString(
                    R.string.status_fmt,
                    st.status.name,
                    st.currentStep,
                    st.maxSteps,
                    st.statusMessage
                )
                btnResume.isEnabled = st.status == AgentRunStatus.PAUSED_FOR_USER
                btnStop.isEnabled = st.status == AgentRunStatus.RUNNING || st.status == AgentRunStatus.PAUSED_FOR_USER

                if (st.history.isEmpty()) {
                    tvLogs.text = getString(R.string.logs_empty)
                } else {
                    tvLogs.text = st.history.joinToString("\n") { rec ->
                        val tag = getString(
                            R.string.log_boundary_fmt,
                            if (rec.capturedScreenshotLocally) yes else no,
                            if (rec.sentScreenshotToModel) yes else no,
                            if (rec.sentUiTextToModel) yes else no,
                            if (rec.pausedForSafety) yes else no
                        )
                        getString(R.string.log_line_fmt, rec.stepIndex, tag, rec.actionSummary, rec.outcome, rec.durationMs)
                    }
                }
            }
        }
    }

    private fun refreshPermissionBadges() {
        val accOk = OpenHandAccessibilityService.isConnected()
        tvAccStatus.text = getString(if (accOk) R.string.status_enabled_check else R.string.status_disabled_required)
        tvAccStatus.setTextColor(
            ContextCompat.getColor(this, if (accOk) R.color.status_ok else R.color.status_warn)
        )

        val overlayOk = Settings.canDrawOverlays(this)
        tvOverlayStatus.text = getString(if (overlayOk) R.string.status_enabled_check else R.string.status_disabled_recommended)
        tvOverlayStatus.setTextColor(
            ContextCompat.getColor(this, if (overlayOk) R.color.status_ok else R.color.status_warn)
        )
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
            }
        }
    }
}
