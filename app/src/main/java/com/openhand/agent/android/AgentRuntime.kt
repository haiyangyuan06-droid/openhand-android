package com.openhand.agent.android

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.openhand.agent.core.ActionExecutor
import com.openhand.agent.core.AgentAction
import com.openhand.agent.core.AgentConfig
import com.openhand.agent.core.AgentController
import com.openhand.agent.core.ExecutionResult
import com.openhand.agent.core.OfflineDemoLlmClient
import com.openhand.agent.core.OpenAiCompatibleClient
import com.openhand.agent.core.ScreenCapturer
import com.openhand.agent.core.ScreenSnapshot
import com.openhand.agent.core.VisionMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Process-wide runtime registry wiring AccessibilityService, hardware-backed EncryptedSharedPreferences
 * (Android Keystore AES256-GCM for API Key storage), and AgentController.
 */
object AgentRuntime {

    private const val PREF_NAME = "openhand_config"
    private const val SECRET_PREF_NAME = "openhand_secrets_encrypted"

    private val _accessibilityConnected = MutableStateFlow(false)
    val accessibilityConnected: StateFlow<Boolean> = _accessibilityConnected.asStateFlow()

    private val dynamicCapturer = object : ScreenCapturer {
        override suspend fun capture(includeScreenshot: Boolean): ScreenSnapshot {
            val service = OpenHandAccessibilityService.instance
                ?: throw IllegalStateException("无障碍服务未开启，请先到系统设置中打开 OpenHand 无障碍权限")
            return service.capture(includeScreenshot)
        }
    }

    private val dynamicExecutor = object : ActionExecutor {
        override suspend fun execute(action: AgentAction, snapshot: ScreenSnapshot): ExecutionResult {
            val service = OpenHandAccessibilityService.instance
                ?: return ExecutionResult(false, "无障碍服务已断开")
            return service.execute(action, snapshot)
        }
    }

    val controller: AgentController = AgentController(
        capturer = dynamicCapturer,
        executor = dynamicExecutor,
        llmFactory = { cfg ->
            if (cfg.offlineDemoMode) {
                OfflineDemoLlmClient()
            } else {
                OpenAiCompatibleClient(
                    baseUrl = cfg.baseUrl,
                    apiKey = cfg.apiKey,
                    model = cfg.model
                )
            }
        }
    )

    fun onServiceStatusChanged(connected: Boolean) {
        _accessibilityConnected.value = connected
    }

    data class SaveConfigResult(
        val ok: Boolean,
        val warning: String? = null
    )

    @Suppress("DEPRECATION")
    private fun securePrefs(context: Context): Result<SharedPreferences> = runCatching {
        val masterKey = MasterKey.Builder(context.applicationContext)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            context.applicationContext,
            SECRET_PREF_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    fun loadConfig(context: Context): AgentConfig {
        val sp = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val encrypted = securePrefs(context).getOrNull()

        // Safe migration: ONLY scrub legacy plaintext api_key AFTER encrypted commit succeeds and verifies!
        var apiKey = encrypted?.getString("api_key", "").orEmpty()
        val legacyKey = sp.getString("api_key", "").orEmpty()
        if (legacyKey.isNotBlank()) {
            if (apiKey.isBlank()) {
                apiKey = legacyKey
                val migrated = encrypted != null &&
                    encrypted.edit().putString("api_key", legacyKey).commit() &&
                    encrypted.getString("api_key", "") == legacyKey
                if (migrated) {
                    sp.edit().remove("api_key").apply()
                }
            } else {
                // Already safely present in encrypted store -> safe to remove legacy plaintext copy
                sp.edit().remove("api_key").apply()
            }
        }

        val visionStr = sp.getString("vision_mode", VisionMode.SMART.name) ?: VisionMode.SMART.name
        return AgentConfig(
            baseUrl = sp.getString("base_url", "https://dashscope.aliyuncs.com/compatible-mode/v1").orEmpty(),
            apiKey = apiKey,
            model = sp.getString("model", "qwen-vl-plus").orEmpty(),
            visionMode = runCatching { VisionMode.valueOf(visionStr) }.getOrDefault(VisionMode.SMART),
            maxSteps = sp.getInt("max_steps", 15).coerceIn(3, 30),
            stepDelayMs = sp.getLong("step_delay_ms", 1100L),
            humanizeGestures = sp.getBoolean("humanize_gestures", true),
            strictSafetyMode = sp.getBoolean("strict_safety_mode", true),
            protectWeChatCompletely = sp.getBoolean("protect_wechat_completely", false),
            offlineDemoMode = sp.getBoolean("offline_demo_mode", false)
        )
    }

    fun saveConfig(context: Context, config: AgentConfig): SaveConfigResult {
        val sp = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val cleanKey = config.apiKey.trim()

        val secRes = securePrefs(context)
        val encrypted = secRes.getOrNull()
        var keySaved = false
        var warning: String? = null

        if (encrypted != null) {
            keySaved = encrypted.edit().putString("api_key", cleanKey).commit()
            if (!keySaved && cleanKey.isNotBlank()) {
                warning = "警告：Android Keystore 加密写入失败，API Key 未能保存，请检查系统安全设置后重试。"
            }
        } else if (cleanKey.isNotBlank()) {
            val err = secRes.exceptionOrNull()?.javaClass?.simpleName ?: "KeystoreError"
            warning = "警告：本机 Android Keystore 不可用（$err），为避免明文泄露未保存 API Key；仅保留本次内存会话。"
        } else {
            keySaved = true
        }

        val editor = sp.edit()
            .putString("base_url", config.baseUrl.trim())
            .putString("model", config.model.trim())
            .putString("vision_mode", config.visionMode.name)
            .putInt("max_steps", config.maxSteps)
            .putLong("step_delay_ms", config.stepDelayMs)
            .putBoolean("humanize_gestures", config.humanizeGestures)
            .putBoolean("strict_safety_mode", config.strictSafetyMode)
            .putBoolean("protect_wechat_completely", config.protectWeChatCompletely)
            .putBoolean("offline_demo_mode", config.offlineDemoMode)

        // Only scrub legacy plaintext api_key when encrypted storage succeeded (or user cleared the key)
        if (keySaved || cleanKey.isEmpty()) {
            editor.remove("api_key")
        }
        editor.apply()

        return SaveConfigResult(ok = warning == null, warning = warning)
    }
}
