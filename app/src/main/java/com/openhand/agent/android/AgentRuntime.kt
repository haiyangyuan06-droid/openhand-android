package com.openhand.agent.android

import android.content.Context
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

/** Process-wide runtime registry wiring AccessibilityService, ConfigStore, and AgentController. */
object AgentRuntime {

    private const val PREF_NAME = "openhand_config"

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

    fun loadConfig(context: Context): AgentConfig {
        val sp = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val visionStr = sp.getString("vision_mode", VisionMode.SMART.name) ?: VisionMode.SMART.name
        return AgentConfig(
            baseUrl = sp.getString("base_url", "https://dashscope.aliyuncs.com/compatible-mode/v1").orEmpty(),
            apiKey = sp.getString("api_key", "").orEmpty(),
            model = sp.getString("model", "qwen-vl-plus").orEmpty(),
            visionMode = runCatching { VisionMode.valueOf(visionStr) }.getOrDefault(VisionMode.SMART),
            maxSteps = sp.getInt("max_steps", 15).coerceIn(3, 30),
            stepDelayMs = sp.getLong("step_delay_ms", 1100L),
            humanizeGestures = sp.getBoolean("humanize_gestures", true),
            strictSafetyMode = sp.getBoolean("strict_safety_mode", true),
            offlineDemoMode = sp.getBoolean("offline_demo_mode", false)
        )
    }

    fun saveConfig(context: Context, config: AgentConfig) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit()
            .putString("base_url", config.baseUrl.trim())
            .putString("api_key", config.apiKey.trim())
            .putString("model", config.model.trim())
            .putString("vision_mode", config.visionMode.name)
            .putInt("max_steps", config.maxSteps)
            .putLong("step_delay_ms", config.stepDelayMs)
            .putBoolean("humanize_gestures", config.humanizeGestures)
            .putBoolean("strict_safety_mode", config.strictSafetyMode)
            .putBoolean("offline_demo_mode", config.offlineDemoMode)
            .apply()
    }
}
