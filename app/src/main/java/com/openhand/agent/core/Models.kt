package com.openhand.agent.core

/** Screen bounding box in physical pixels. */
data class Bounds(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val centerX: Int get() = left + width / 2
    val centerY: Int get() = top + height / 2
    val isValid: Boolean get() = width > 0 && height > 0

    fun contains(x: Int, y: Int, marginPx: Int = 0): Boolean {
        if (!isValid) return false
        return x >= (left - marginPx) &&
            x <= (right + marginPx) &&
            y >= (top - marginPx) &&
            y <= (bottom + marginPx)
    }
}

/** Interactive or informative node extracted from Android AccessibilityNodeInfo. */
data class UiElement(
    val id: Int,
    val text: String = "",
    val contentDesc: String = "",
    val resourceId: String = "",
    val className: String = "",
    val bounds: Bounds,
    val clickable: Boolean = false,
    val editable: Boolean = false,
    val scrollable: Boolean = false,
    val isPassword: Boolean = false,
    val checked: Boolean = false,
    val hintText: String = "",
    val nativeUniqueId: String = ""
) {
    val label: String
        get() = when {
            text.isNotBlank() -> text.trim()
            contentDesc.isNotBlank() -> contentDesc.trim()
            hintText.isNotBlank() -> hintText.trim()
            resourceId.isNotBlank() -> resourceId.substringAfterLast('/')
            else -> className.substringAfterLast('.')
        }

    fun shortType(): String = when {
        isPassword -> "密码框"
        editable -> "输入框"
        scrollable -> "滚动列表"
        clickable -> "可点元素"
        else -> "文本"
    }
}

/** Geometric region of a sensitive UI node discovered during full-tree scan (even beyond the 60-node prompt cap). */
data class SensitiveRegion(
    val label: String,
    val category: SafetyCategory,
    val bounds: Bounds
)

/** Complete snapshot of the active phone screen at one step. */
data class ScreenSnapshot(
    val packageName: String,
    val activityName: String = "",
    val width: Int,
    val height: Int,
    val elements: List<UiElement>,
    val screenshotBase64: String? = null,
    val isBlackScreen: Boolean = false,
    val isPartialBlackScreen: Boolean = false,
    val screenshotCaptureFailed: Boolean = false,
    /** Sensitive signals collected across the FULL accessibility tree (not truncated at 60 nodes). */
    val fullTreeSensitiveSignals: List<String> = emptyList(),
    /** Bounding boxes of sensitive nodes discovered across the FULL 400-node accessibility tree. */
    val fullTreeSensitiveBounds: List<SensitiveRegion> = emptyList(),
    /** True when full-tree 400-node scan detected a custom 0-9 numeric security keypad. */
    val fullTreeHasCustomKeypad: Boolean = false,
    /** True when accessibility traversal hit the 400-node or depth-35 cap (scan incomplete). */
    val treeScanTruncated: Boolean = false,
    /** True when the active window hosts a WebView / SurfaceView / FlutterView where text tree may be blind. */
    val hasOpaqueWebOrSurface: Boolean = false,
    val timestampMs: Long = System.currentTimeMillis(),
    val windowId: Int? = null
) {
    fun findElement(id: Int?): UiElement? = if (id == null) null else elements.firstOrNull { it.id == id }

    /** Geometric hit-test for raw coordinate clicks so coordinate-only LLM actions cannot bypass Stage-2 checks. */
    fun elementsAt(x: Int, y: Int, marginPx: Int = 24): List<UiElement> =
        elements.filter { it.bounds.contains(x, y, marginPx) }

    /** Geometric hit-test against full-tree sensitive regions (covers elements past the 60-node prompt cap). */
    fun sensitiveRegionsAt(x: Int, y: Int, marginPx: Int = 24): List<SensitiveRegion> =
        fullTreeSensitiveBounds.filter { it.bounds.contains(x, y, marginPx) }
}

enum class ScrollDirection { UP, DOWN, LEFT, RIGHT }

enum class SafetyCategory {
    NONE,
    PASSWORD_FIELD,
    CAPTCHA_CHALLENGE,
    PAYMENT_OR_AUTH,
    SECURE_BLACK_SCREEN,
    SECURE_SCREEN_UNKNOWN,
    OPAQUE_CANVAS_RISK,
    DESTRUCTIVE_ACTION,
    PROTECTED_PACKAGE,
    FOREGROUND_CHANGED,
    LAYOUT_SHIFTED,
    UNKNOWN_TARGET,
    TREE_TRUNCATED
}

/** Result of local safety inspection before LLM upload or gesture execution. */
data class SafetyVerdict(
    val blocked: Boolean,
    val category: SafetyCategory = SafetyCategory.NONE,
    val reason: String = "",
    val matchedSignals: List<String> = emptyList()
) {
    companion object {
        val SAFE = SafetyVerdict(blocked = false)
    }
}

/** Standardized action emitted by the vision/text LLM and executed on-device. */
sealed class AgentAction {
    abstract val reason: String

    data class Click(
        val elementId: Int? = null,
        val x: Int? = null,
        val y: Int? = null,
        override val reason: String = ""
    ) : AgentAction()

    data class LongPress(
        val elementId: Int? = null,
        val x: Int? = null,
        val y: Int? = null,
        override val reason: String = ""
    ) : AgentAction()

    data class InputText(
        val elementId: Int? = null,
        val text: String,
        val submit: Boolean = false,
        override val reason: String = ""
    ) : AgentAction()

    data class Scroll(
        val direction: ScrollDirection,
        override val reason: String = ""
    ) : AgentAction()

    data class Back(override val reason: String = "") : AgentAction()

    data class Home(override val reason: String = "") : AgentAction()

    data class OpenApp(
        val appName: String = "",
        val packageName: String = "",
        override val reason: String = ""
    ) : AgentAction()

    data class Wait(
        val durationMs: Long = 1500L,
        override val reason: String = ""
    ) : AgentAction()

    data class AskUser(
        override val reason: String,
        val category: SafetyCategory = SafetyCategory.NONE
    ) : AgentAction()

    data class Done(
        val summary: String,
        override val reason: String = summary
    ) : AgentAction()
}

enum class VisionMode {
    SMART,
    ALWAYS,
    TEXT_ONLY
}

/** Runtime configuration saved on device (apiKey stored per-origin in Android Keystore AES-GCM vault). */
data class AgentConfig(
    val baseUrl: String = "https://dashscope.aliyuncs.com/compatible-mode/v1",
    val apiKey: String = "",
    val model: String = "qwen-vl-plus",
    val visionMode: VisionMode = VisionMode.SMART,
    val maxSteps: Int = 15,
    val stepDelayMs: Long = 1100L,
    val humanizeGestures: Boolean = true,
    val strictSafetyMode: Boolean = true,
    val protectWeChatCompletely: Boolean = false,
    val offlineDemoMode: Boolean = false,
    val boundKeyOrigin: String = ""
)

enum class AgentRunStatus {
    IDLE,
    RUNNING,
    PAUSED_FOR_USER,
    COMPLETED,
    STOPPED,
    ERROR
}

data class StepRecord(
    val stepIndex: Int,
    val screenHash: String,
    val actionSummary: String,
    val outcome: String,
    val usedVision: Boolean,
    val durationMs: Long,
    val blockedBySafety: Boolean = false,
    val capturedScreenshotLocally: Boolean = usedVision,
    val sentScreenshotToModel: Boolean = usedVision,
    val sentUiTextToModel: Boolean = false,
    val pausedForSafety: Boolean = blockedBySafety,
    val executionOutcome: ExecutionOutcome? = null
)

data class AgentUiState(
    val status: AgentRunStatus = AgentRunStatus.IDLE,
    val goal: String = "",
    val currentStep: Int = 0,
    val maxSteps: Int = 15,
    val statusMessage: String = "就绪，等待任务指令",
    val pauseReason: String? = null,
    val pauseCategory: SafetyCategory = SafetyCategory.NONE,
    val history: List<StepRecord> = emptyList()
)

enum class ExecutionOutcome { CONFIRMED, FAILED, INPUT_FAILED, INPUT_WRITTEN, INPUT_SUBMIT_FAILED, INPUT_SUBMIT_ACCEPTED }

data class ExecutionResult(
    val success: Boolean,
    val message: String,
    val outcome: ExecutionOutcome = if (success) ExecutionOutcome.CONFIRMED else ExecutionOutcome.FAILED
)
