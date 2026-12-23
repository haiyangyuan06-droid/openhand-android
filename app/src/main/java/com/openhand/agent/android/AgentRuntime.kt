package com.openhand.agent.android

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.openhand.agent.core.ActionExecutor
import com.openhand.agent.core.AgentAction
import com.openhand.agent.core.AgentConfig
import com.openhand.agent.core.AgentController
import com.openhand.agent.core.EndpointPolicy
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
 * Process-wide runtime registry wiring AccessibilityService, leak-free HUD state flows,
 * per-origin KeystoreAesGcmVault storage (with safe one-time v1.0.3 migration), and AgentController.
 */
object AgentRuntime {

    private const val PREF_NAME = "openhand_config"
    private const val LEGACY_SECRET_PREF_NAME = "openhand_secrets_encrypted"

    private val _accessibilityConnected = MutableStateFlow(false)
    val accessibilityConnected: StateFlow<Boolean> = _accessibilityConnected.asStateFlow()

    private val _hudRunning = MutableStateFlow(false)
    val hudRunning: StateFlow<Boolean> = _hudRunning.asStateFlow()

    private val _hudVisible = MutableStateFlow(true)
    val hudVisible: StateFlow<Boolean> = _hudVisible.asStateFlow()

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
                    model = cfg.model,
                    boundKeyOrigin = cfg.boundKeyOrigin
                )
            }
        }
    )

    fun onServiceStatusChanged(connected: Boolean) {
        _accessibilityConnected.value = connected
    }

    fun onHudRunningChanged(running: Boolean) {
        _hudRunning.value = running
        if (running) _hudVisible.value = true
    }

    fun setHudOverlayVisible(visible: Boolean) {
        _hudVisible.value = visible
    }

    fun isHudRunning(): Boolean = _hudRunning.value

    data class SaveConfigResult(
        val ok: Boolean,
        val warning: String? = null
    )

    @Suppress("DEPRECATION")
    private fun legacyEncryptedPrefs(context: Context): SharedPreferences? = runCatching {
        val masterKey = MasterKey.Builder(context.applicationContext)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            context.applicationContext,
            LEGACY_SECRET_PREF_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }.getOrNull()

    /** Returns the API key strictly bound to the given URL's canonical `scheme://host:port` origin. */
    fun loadKeyForUrl(context: Context, rawUrl: String): Pair<String, String> {
        val origin = EndpointPolicy.originKeyOf(rawUrl)
        if (origin.isEmpty()) return "" to ""
        return origin to KeystoreAesGcmVault.getKeyForOrigin(context, origin)
    }

    fun loadConfig(context: Context): AgentConfig {
        val sp = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val savedBaseUrl = sp.getString("base_url", "https://dashscope.aliyuncs.com/compatible-mode/v1").orEmpty()
        val originKey = EndpointPolicy.originKeyOf(savedBaseUrl)

        var apiKey = if (originKey.isNotEmpty()) KeystoreAesGcmVault.getKeyForOrigin(context, originKey) else ""

        // One-time migration from v1.0.3 global EncryptedSharedPreferences -> v1.0.4 per-origin KeystoreAesGcmVault
        if (apiKey.isBlank() && originKey.isNotEmpty()) {
            val legacyEnc = legacyEncryptedPrefs(context)
            val legacyEncKey = legacyEnc?.getString("api_key", "").orEmpty()
            if (legacyEncKey.isNotBlank()) {
                val res = KeystoreAesGcmVault.putKeyForOrigin(context, originKey, legacyEncKey)
                apiKey = legacyEncKey
                if (res.persistedToKeystore) {
                    legacyEnc?.edit()?.remove("api_key")?.apply()
                }
            }
        }

        // One-time migration from v1.0.0 legacy plaintext api_key ONLY after encrypted write succeeds & verifies
        val legacyPlainKey = sp.getString("api_key", "").orEmpty()
        if (legacyPlainKey.isNotBlank()) {
            if (apiKey.isBlank() && originKey.isNotEmpty()) {
                apiKey = legacyPlainKey
                val res = KeystoreAesGcmVault.putKeyForOrigin(context, originKey, legacyPlainKey)
                if (res.persistedToKeystore) {
                    sp.edit().remove("api_key").apply()
                }
            } else if (apiKey.isNotBlank()) {
                sp.edit().remove("api_key").apply()
            }
        }

        val visionStr = sp.getString("vision_mode", VisionMode.SMART.name) ?: VisionMode.SMART.name
        return AgentConfig(
            baseUrl = savedBaseUrl,
            apiKey = apiKey,
            model = sp.getString("model", "qwen-vl-plus").orEmpty(),
            visionMode = runCatching { VisionMode.valueOf(visionStr) }.getOrDefault(VisionMode.SMART),
            maxSteps = sp.getInt("max_steps", 15).coerceIn(3, 30),
            stepDelayMs = sp.getLong("step_delay_ms", 1100L),
            humanizeGestures = sp.getBoolean("humanize_gestures", true),
            strictSafetyMode = sp.getBoolean("strict_safety_mode", true),
            protectWeChatCompletely = sp.getBoolean("protect_wechat_completely", false),
            offlineDemoMode = sp.getBoolean("offline_demo_mode", false),
            boundKeyOrigin = originKey
        )
    }

    fun saveConfig(context: Context, config: AgentConfig): SaveConfigResult {
        val sp = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val cleanUrl = config.baseUrl.trim()
        val originKey = EndpointPolicy.originKeyOf(cleanUrl)
        val cleanKey = config.apiKey.trim()

        val vaultRes = KeystoreAesGcmVault.putKeyForOrigin(context, originKey, cleanKey)

        val editor = sp.edit()
            .putString("base_url", cleanUrl)
            .putString("model", config.model.trim())
            .putString("vision_mode", config.visionMode.name)
            .putInt("max_steps", config.maxSteps)
            .putLong("step_delay_ms", config.stepDelayMs)
            .putBoolean("humanize_gestures", config.humanizeGestures)
            .putBoolean("strict_safety_mode", config.strictSafetyMode)
            .putBoolean("protect_wechat_completely", config.protectWeChatCompletely)
            .putBoolean("offline_demo_mode", config.offlineDemoMode)

        if (vaultRes.persistedToKeystore || cleanKey.isEmpty()) {
            editor.remove("api_key")
        }
        editor.apply()

        return SaveConfigResult(ok = vaultRes.warning == null, warning = vaultRes.warning)
    }
}
