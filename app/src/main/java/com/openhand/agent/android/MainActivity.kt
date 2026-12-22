package com.openhand.agent.android

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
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
import com.openhand.agent.core.VisionMode
import kotlinx.coroutines.launch

/**
 * Main setup and control console for OpenHand:
 * 1) 3-step permission checklist (Accessibility, Floating Overlay, Notifications)
 * 2) Multimodal LLM provider presets (Qwen-VL, Gemini, GPT-4o, Ollama, Offline Demo)
 * 3) Task runner + emergency stop / resume + step-by-step trace log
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        bindViews()
        setupVisionSpinner()
        loadConfigIntoForm()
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
        val labels = listOf("智能省流（推荐）", "始终附带截图", "纯控件文本（最省钱）")
        spVisionMode.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, labels)
    }

    private fun loadConfigIntoForm() {
        val cfg = AgentRuntime.loadConfig(this)
        etBaseUrl.setText(cfg.baseUrl)
        etApiKey.setText(cfg.apiKey)
        etModel.setText(cfg.model)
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

    private fun readConfigFromForm(): AgentConfig {
        val mode = when (spVisionMode.selectedItemPosition) {
            1 -> VisionMode.ALWAYS
            2 -> VisionMode.TEXT_ONLY
            else -> VisionMode.SMART
        }
        return AgentConfig(
            baseUrl = etBaseUrl.text.toString().trim(),
            apiKey = etApiKey.text.toString().trim(),
            model = etModel.text.toString().trim(),
            visionMode = mode,
            strictSafetyMode = cbStrictSafety.isChecked,
            protectWeChatCompletely = cbProtectWeChat.isChecked,
            offlineDemoMode = cbOfflineDemo.isChecked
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
                Toast.makeText(this, "请先开启「悬浮窗权限」", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            requestNotificationPermissionIfNeeded()
            val intent = Intent(this, FloatingHudService::class.java)
            if (FloatingHudService.isRunning()) {
                stopService(intent)
                Toast.makeText(this, "已关闭悬浮控制条", Toast.LENGTH_SHORT).show()
            } else {
                ContextCompat.startForegroundService(this, intent)
                Toast.makeText(this, "悬浮控制条已开启", Toast.LENGTH_SHORT).show()
            }
        }

        // Provider quick presets
        findViewById<Button>(R.id.btn_preset_qwen).setOnClickListener {
            etBaseUrl.setText("https://dashscope.aliyuncs.com/compatible-mode/v1")
            etModel.setText("qwen-vl-plus")
            cbOfflineDemo.isChecked = false
        }
        findViewById<Button>(R.id.btn_preset_gemini).setOnClickListener {
            etBaseUrl.setText("https://generativelanguage.googleapis.com/v1beta/openai")
            etModel.setText("gemini-2.5-flash")
            cbOfflineDemo.isChecked = false
        }
        findViewById<Button>(R.id.btn_preset_openai).setOnClickListener {
            etBaseUrl.setText("https://api.openai.com/v1")
            etModel.setText("gpt-4o-mini")
            cbOfflineDemo.isChecked = false
        }
        findViewById<Button>(R.id.btn_preset_ollama).setOnClickListener {
            etBaseUrl.setText("http://127.0.0.1:11434/v1")
            etModel.setText("qwen2.5vl:7b")
            cbOfflineDemo.isChecked = false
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
                Toast.makeText(this, "模型与安全配置已保存", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, res.warning ?: "配置保存出现异常", Toast.LENGTH_LONG).show()
            }
        }

        findViewById<Button>(R.id.btn_start_task).setOnClickListener {
            etApiKey.clearFocus()
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            val cfg = readConfigFromForm()
            val saveRes = AgentRuntime.saveConfig(this, cfg)
            if (!saveRes.ok && saveRes.warning != null) {
                Toast.makeText(this, saveRes.warning, Toast.LENGTH_LONG).show()
            }

            if (!OpenHandAccessibilityService.isConnected()) {
                Toast.makeText(this, "请先开启 OpenHand 无障碍服务", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }

            if (Settings.canDrawOverlays(this) && !FloatingHudService.isRunning()) {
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
            AgentRuntime.controller.state.collect { st ->
                tvRunStatus.text = "状态：${st.status.name}（${st.currentStep}/${st.maxSteps}）\n${st.statusMessage}"
                btnResume.isEnabled = st.status == AgentRunStatus.PAUSED_FOR_USER
                btnStop.isEnabled = st.status == AgentRunStatus.RUNNING || st.status == AgentRunStatus.PAUSED_FOR_USER

                if (st.history.isEmpty()) {
                    tvLogs.text = "暂无执行记录。填好模型配置并开启无障碍权限后，输入指令即可运行。"
                } else {
                    tvLogs.text = st.history.joinToString("\n") { rec ->
                        val tag = when {
                            rec.blockedBySafety -> "[安全拦截]"
                            rec.usedVision -> "[视觉+控件]"
                            else -> "[省流纯文本]"
                        }
                        "#${rec.stepIndex} $tag ${rec.actionSummary} -> ${rec.outcome} (${rec.durationMs}ms)"
                    }
                }
            }
        }
    }

    private fun refreshPermissionBadges() {
        val accOk = OpenHandAccessibilityService.isConnected()
        tvAccStatus.text = if (accOk) "已开启 ✓" else "未开启（必选）"
        tvAccStatus.setTextColor(
            ContextCompat.getColor(this, if (accOk) R.color.status_ok else R.color.status_warn)
        )

        val overlayOk = Settings.canDrawOverlays(this)
        tvOverlayStatus.text = if (overlayOk) "已开启 ✓" else "未开启（推荐）"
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
