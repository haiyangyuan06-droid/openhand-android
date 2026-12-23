package com.openhand.agent.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.math.abs

/** Platform bridge for capturing current screen UI tree and optional SoM screenshot. */
interface ScreenCapturer {
    suspend fun capture(includeScreenshot: Boolean): ScreenSnapshot
}

/** Platform bridge for executing gestures and global Android actions. */
interface ActionExecutor {
    suspend fun execute(action: AgentAction, snapshot: ScreenSnapshot): ExecutionResult
}

/**
 * Core 5-step autonomous mobile agent loop (v1.0.4):
 * 1) Strict EndpointPolicy + boundKeyOrigin validation before starting any network session.
 * 2) Two-phase SMART capture: read accessibility tree first, run Stage-1 tree guard, and ONLY capture
 *    a screenshot when SMART actually needs vision (<4 interactive nodes, opaque WebView/Surface, or stuck).
 * 3) Query Vision/Text LLM while recording all 4 honest data-boundary flags on StepRecord.
 * 4) Unified pre-execution TOCTOU fresh capture & SafetyGuard checks across ALL executable actions
 *    (Click, LongPress, InputText, Scroll, Back, Home, OpenApp, Wait) plus strict editable InputText re-binding.
 * 5) Execute verified action, fail honestly if offline demo gesture fails, scrub secrets from errors.
 */
class AgentController(
    private val capturer: ScreenCapturer,
    private val executor: ActionExecutor,
    private val llmFactory: (AgentConfig) -> VisionLlmClient,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val delayFn: suspend (Long) -> Unit = { ms -> delay(ms) },
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    private val _state = MutableStateFlow(AgentUiState())
    val state: StateFlow<AgentUiState> = _state.asStateFlow()

    private val stuckDetector = StuckDetector()
    private var runJob: Job? = null
    private var resumeGate: CompletableDeferred<Boolean>? = null

    fun startTask(goal: String, config: AgentConfig) {
        val cleanGoal = goal.trim()
        if (cleanGoal.isEmpty()) {
            _state.update {
                it.copy(status = AgentRunStatus.ERROR, statusMessage = "请先输入任务指令")
            }
            return
        }

        if (!config.offlineDemoMode) {
            val ep = EndpointPolicy.parseEndpoint(config.baseUrl).getOrElse { err ->
                _state.update {
                    it.copy(
                        status = AgentRunStatus.ERROR,
                        statusMessage = "接口地址不合法：${SecretRedactor.scrub(err.message.orEmpty(), config.apiKey)}"
                    )
                }
                return
            }
            if (!ep.isTransportAllowed) {
                _state.update {
                    it.copy(
                        status = AgentRunStatus.ERROR,
                        statusMessage = "安全策略禁止向非本机地址使用明文 HTTP（${ep.originKey}），请改用 HTTPS 或本机 127.0.0.1。"
                    )
                }
                return
            }
            if (config.apiKey.isBlank() && !ep.isKeyOptionalSelfHosted) {
                _state.update {
                    it.copy(
                        status = AgentRunStatus.ERROR,
                        statusMessage = "未配置 API Key，请先填入密钥或开启「离线演示模式」"
                    )
                }
                return
            }
            if (config.apiKey.isNotBlank() && config.boundKeyOrigin != ep.originKey) {
                _state.update {
                    it.copy(
                        status = AgentRunStatus.ERROR,
                        statusMessage = "安全拦截：当前 API Key 绑定源为 ${config.boundKeyOrigin}，与当前地址 ${ep.originKey} 不一致，请先重新保存该服务商密钥。"
                    )
                }
                return
            }
        }

        emergencyStop(silent = true)
        stuckDetector.reset()

        val llm = llmFactory(config)
        _state.value = AgentUiState(
            status = AgentRunStatus.RUNNING,
            goal = cleanGoal,
            currentStep = 0,
            maxSteps = config.maxSteps.coerceIn(1, 40),
            statusMessage = "任务已启动：$cleanGoal",
            history = emptyList()
        )

        runJob = scope.launch {
            runLoop(cleanGoal, config, llm)
        }
    }

    /** Resume execution after the user finishes CAPTCHA, password, or manual confirmation. */
    fun resumeAfterUser() {
        val gate = resumeGate ?: return
        if (!gate.isCompleted) {
            stuckDetector.reset()
            _state.update {
                it.copy(
                    status = AgentRunStatus.RUNNING,
                    pauseReason = null,
                    pauseCategory = SafetyCategory.NONE,
                    statusMessage = "用户已接管完成，继续执行任务..."
                )
            }
            gate.complete(true)
        }
    }

    /** Immediately cancel the active loop (wired to the floating HUD emergency stop button). */
    fun emergencyStop(silent: Boolean = false) {
        resumeGate?.complete(false)
        resumeGate = null
        runJob?.cancel()
        runJob = null
        if (!silent) {
            _state.update {
                it.copy(
                    status = AgentRunStatus.STOPPED,
                    pauseReason = null,
                    pauseCategory = SafetyCategory.NONE,
                    statusMessage = "已急停，所有自动操作已中止"
                )
            }
        }
    }

    /** Suspend helper for tests to await loop completion cleanly. */
    suspend fun awaitCompletion() {
        runJob?.join()
    }

    internal sealed class RebindOutcome {
        data class Ready(val action: AgentAction) : RebindOutcome()
        data class Failed(val category: SafetyCategory, val reason: String) : RebindOutcome()
    }

    /**
     * Re-binds an elementId-based action against the freshly captured snapshot right before execution.
     * - InputText MUST specify an explicit elementId and bind to an editable non-password target.
     * - Missing or ambiguous elements fail closed instead of clicking stale coordinates or wrong fields.
     */
    internal fun rebindAction(
        action: AgentAction,
        origSnapshot: ScreenSnapshot,
        freshSnapshot: ScreenSnapshot
    ): RebindOutcome {
        val origId = when (action) {
            is AgentAction.Click -> action.elementId
            is AgentAction.LongPress -> action.elementId
            is AgentAction.InputText -> {
                if (action.elementId == null) {
                    return RebindOutcome.Failed(
                        SafetyCategory.UNKNOWN_TARGET,
                        "输入动作缺少明确的目标输入框编号，已拒绝盲输。"
                    )
                }
                action.elementId
            }
            else -> return RebindOutcome.Ready(action)
        } ?: return RebindOutcome.Ready(action)

        val orig = origSnapshot.findElement(origId)
            ?: return RebindOutcome.Failed(
                SafetyCategory.UNKNOWN_TARGET,
                "模型指定的控件编号 [#$origId] 不存在于原始页面快照中，已暂停防止误点。"
            )

        val matched = matchElementInFreshSnapshot(orig, freshSnapshot)
            ?: return RebindOutcome.Failed(
                SafetyCategory.LAYOUT_SHIFTED,
                "等待模型期间目标控件「${orig.label}」已消失或页面布局发生不可确认的变动，已中止本次操作交由你确认。"
            )

        if (action is AgentAction.InputText) {
            if (matched.isPassword) {
                return RebindOutcome.Failed(
                    SafetyCategory.PASSWORD_FIELD,
                    "复检发现目标输入框「${matched.label}」已变为密码框，已中止输入交由你本人填写。"
                )
            }
            if (!matched.editable || !orig.editable) {
                return RebindOutcome.Failed(
                    SafetyCategory.LAYOUT_SHIFTED,
                    "复检发现目标控件「${matched.label}」不再是可编辑输入框，已中止输入。"
                )
            }
        }

        val rebound = when (action) {
            is AgentAction.Click -> action.copy(
                elementId = matched.id,
                x = matched.bounds.centerX,
                y = matched.bounds.centerY
            )
            is AgentAction.LongPress -> action.copy(
                elementId = matched.id,
                x = matched.bounds.centerX,
                y = matched.bounds.centerY
            )
            is AgentAction.InputText -> action.copy(
                elementId = matched.id
            )
            else -> action
        }
        return RebindOutcome.Ready(rebound)
    }

    private fun matchElementInFreshSnapshot(orig: UiElement, fresh: ScreenSnapshot): UiElement? {
        val candidates = fresh.elements
        if (candidates.isEmpty()) return null

        val hasExplicitText = orig.text.isNotBlank() || orig.contentDesc.isNotBlank() || orig.hintText.isNotBlank()
        val origNormLabel = orig.label.trim()

        // 1. Strongest identity: matching non-blank resourceId AND matching visible label + compatible password flag
        if (orig.resourceId.isNotBlank() && origNormLabel.isNotBlank()) {
            val exact = candidates.filter {
                it.resourceId == orig.resourceId &&
                    it.label.trim() == origNormLabel &&
                    it.isPassword == orig.isPassword
            }
            if (exact.size == 1) return exact.first()
            if (exact.size > 1) return pickClosestOrNull(orig, exact)
        }

        // 2. Visible text/contentDesc/hintText identity + className compatibility
        if (hasExplicitText) {
            val byLabelAndClass = candidates.filter {
                it.text.trim() == orig.text.trim() &&
                    it.contentDesc.trim() == orig.contentDesc.trim() &&
                    it.hintText.trim() == orig.hintText.trim() &&
                    (orig.className.isBlank() || it.className == orig.className) &&
                    it.isPassword == orig.isPassword
            }
            if (byLabelAndClass.size == 1) return byLabelAndClass.first()
            if (byLabelAndClass.size > 1) return pickClosestOrNull(orig, byLabelAndClass, maxDistPx = 48)
        }

        // 3. ResourceId-only identity when original element had no text/desc/hint (e.g. icon button)
        if (!hasExplicitText && orig.resourceId.isNotBlank()) {
            val byResId = candidates.filter {
                it.resourceId == orig.resourceId &&
                    it.className == orig.className &&
                    it.isPassword == orig.isPassword &&
                    it.text.isBlank() && it.contentDesc.isBlank() && it.hintText.isBlank()
            }
            if (byResId.size == 1) return byResId.first()
            if (byResId.size > 1) return pickClosestOrNull(orig, byResId, maxDistPx = 32)
        }

        // 4. Anonymous node without text/desc/hint/resourceId: only accept same class at virtually identical coordinates
        if (!hasExplicitText && orig.resourceId.isBlank()) {
            val byPos = candidates.filter {
                it.className == orig.className &&
                    it.isPassword == orig.isPassword &&
                    it.text.isBlank() && it.contentDesc.isBlank() && it.hintText.isBlank() &&
                    distancePx(orig.bounds, it.bounds) <= 24
            }
            if (byPos.size == 1) return byPos.first()
        }

        return null
    }

    private fun pickClosestOrNull(orig: UiElement, list: List<UiElement>, maxDistPx: Int = Int.MAX_VALUE): UiElement? {
        val sorted = list.sortedBy { distancePx(orig.bounds, it.bounds) }
        val best = sorted[0]
        val bestDist = distancePx(orig.bounds, best.bounds)
        if (bestDist > maxDistPx) return null
        if (sorted.size > 1) {
            val secondDist = distancePx(orig.bounds, sorted[1].bounds)
            if (secondDist - bestDist < 24) return null
        }
        return best
    }

    private fun distancePx(a: Bounds, b: Bounds): Int =
        abs(a.centerX - b.centerX) + abs(a.centerY - b.centerY)

    private suspend fun runLoop(goal: String, config: AgentConfig, llm: VisionLlmClient) {
        val maxSteps = config.maxSteps.coerceIn(1, 40)
        val history = mutableListOf<StepRecord>()

        try {
            for (step in 1..maxSteps) {
                val stepStart = clockMs()
                _state.update {
                    it.copy(
                        status = AgentRunStatus.RUNNING,
                        currentStep = step,
                        statusMessage = "第 $step/$maxSteps 步：正在读取屏幕..."
                    )
                }

                // Step 1 & 2: Two-phase capture so SMART never captures unnecessary screenshots on text-rich pages
                var capturedLocally = false
                val effectiveVisionMode = if (config.offlineDemoMode) VisionMode.TEXT_ONLY else config.visionMode
                val snapshot: ScreenSnapshot = when (effectiveVisionMode) {
                    VisionMode.ALWAYS -> {
                        capturedLocally = true
                        capturer.capture(includeScreenshot = true)
                    }
                    VisionMode.TEXT_ONLY -> {
                        capturedLocally = false
                        capturer.capture(includeScreenshot = false)
                    }
                    VisionMode.SMART -> {
                        val treeSnap = capturer.capture(includeScreenshot = false)
                        val treeHash = stuckDetector.computeHash(treeSnap)
                        val treeSafety = SafetyGuard.inspectScreen(
                            snapshot = treeSnap,
                            strictMode = config.strictSafetyMode,
                            protectWeChatCompletely = config.protectWeChatCompletely
                        )
                        if (treeSafety.blocked) {
                            history.add(
                                StepRecord(
                                    stepIndex = step,
                                    screenHash = treeHash,
                                    actionSummary = "安全拦截(${treeSafety.category.name})",
                                    outcome = treeSafety.reason,
                                    usedVision = false,
                                    durationMs = (clockMs() - stepStart).coerceAtLeast(0),
                                    blockedBySafety = true,
                                    capturedScreenshotLocally = false,
                                    sentScreenshotToModel = false,
                                    sentUiTextToModel = false,
                                    pausedForSafety = true
                                )
                            )
                            val shouldContinue = pauseForUser(treeSafety.reason, treeSafety.category, history)
                            if (!shouldContinue) return
                            continue
                        }
                        if (PromptBuilder.needsVisionForTree(treeSnap, stuckDetector.wouldBeStuck(treeHash))) {
                            capturedLocally = true
                            val imgSnap = capturer.capture(includeScreenshot = true)
                            val imgSafety = SafetyGuard.inspectScreen(
                                snapshot = imgSnap,
                                strictMode = config.strictSafetyMode,
                                protectWeChatCompletely = config.protectWeChatCompletely
                            )
                            if (imgSafety.blocked) {
                                imgSnap
                            } else if (stuckDetector.computeHash(imgSnap) == treeHash || !imgSnap.screenshotBase64.isNullOrBlank()) {
                                imgSnap
                            } else {
                                treeSnap
                            }
                        } else {
                            treeSnap
                        }
                    }
                }

                val screenHash = stuckDetector.computeHash(snapshot)

                // Stage-1 Local Safety Guard on final snapshot (catches screenshot blackout/capture failure or newly changed content)
                val screenSafety = if (snapshot.packageName.isBlank()) {
                    SafetyVerdict(true, SafetyCategory.UNKNOWN_TARGET, "前台窗口无法确认，未发送内容，已暂停")
                } else SafetyGuard.inspectScreen(
                    snapshot = snapshot,
                    strictMode = config.strictSafetyMode,
                    protectWeChatCompletely = config.protectWeChatCompletely
                )
                if (screenSafety.blocked) {
                    history.add(
                        StepRecord(
                            stepIndex = step,
                            screenHash = screenHash,
                            actionSummary = "安全拦截(${screenSafety.category.name})",
                            outcome = screenSafety.reason,
                            usedVision = false,
                            durationMs = (clockMs() - stepStart).coerceAtLeast(0),
                            blockedBySafety = true,
                            capturedScreenshotLocally = capturedLocally,
                            sentScreenshotToModel = false,
                            sentUiTextToModel = false,
                            pausedForSafety = true
                        )
                    )
                    val shouldContinue = pauseForUser(screenSafety.reason, screenSafety.category, history)
                    if (!shouldContinue) return
                    continue
                }

                // Stuck check after confirming screen is safe
                val lastStuckStatus = stuckDetector.record(screenHash)
                if (lastStuckStatus.shouldAbort) {
                    _state.update {
                        it.copy(
                            status = AgentRunStatus.STOPPED,
                            statusMessage = lastStuckStatus.hint ?: "界面无变化，已自动停止",
                            history = history.toList()
                        )
                    }
                    return
                }

                // Step 3: Decide whether to attach SoM screenshot
                val attachVision = PromptBuilder.shouldAttachVision(
                    snapshot = snapshot,
                    mode = effectiveVisionMode,
                    isStuck = lastStuckStatus.isStuck
                )
                val sentScreenshot = attachVision && !snapshot.screenshotBase64.isNullOrBlank()
                val sentUiText = !config.offlineDemoMode

                _state.update {
                    it.copy(
                        statusMessage = "第 $step/$maxSteps 步：大模型思考中（${if (sentScreenshot) "视觉+控件" else "纯控件省流"}）..."
                    )
                }

                val userPrompt = PromptBuilder.buildUserPrompt(
                    goal = goal,
                    snapshot = snapshot,
                    history = history,
                    stepIndex = step,
                    maxSteps = maxSteps,
                    stuckHint = lastStuckStatus.hint,
                    includeVision = sentScreenshot
                )

                val rawDecision = llm.decideNextAction(
                    systemPrompt = PromptBuilder.SYSTEM_PROMPT,
                    userPrompt = userPrompt,
                    screenshotBase64 = if (sentScreenshot) snapshot.screenshotBase64 else null
                )

                val parsedAction = ActionParser.parse(rawDecision, snapshot)

                // Handle terminal or handoff actions directly
                when (parsedAction) {
                    is AgentAction.Done -> {
                        history.add(
                            StepRecord(
                                stepIndex = step,
                                screenHash = screenHash,
                                actionSummary = "完成",
                                outcome = parsedAction.summary,
                                usedVision = sentScreenshot,
                                durationMs = (clockMs() - stepStart).coerceAtLeast(0),
                                capturedScreenshotLocally = capturedLocally,
                                sentScreenshotToModel = sentScreenshot,
                                sentUiTextToModel = sentUiText,
                                pausedForSafety = false
                            )
                        )
                        _state.update {
                            it.copy(
                                status = AgentRunStatus.COMPLETED,
                                statusMessage = parsedAction.summary,
                                history = history.toList()
                            )
                        }
                        return
                    }

                    is AgentAction.AskUser -> {
                        val isSafety = parsedAction.category != SafetyCategory.NONE
                        history.add(
                            StepRecord(
                                stepIndex = step,
                                screenHash = screenHash,
                                actionSummary = "请求人工接管",
                                outcome = parsedAction.reason,
                                usedVision = sentScreenshot,
                                durationMs = (clockMs() - stepStart).coerceAtLeast(0),
                                blockedBySafety = isSafety,
                                capturedScreenshotLocally = capturedLocally,
                                sentScreenshotToModel = sentScreenshot,
                                sentUiTextToModel = sentUiText,
                                pausedForSafety = true
                            )
                        )
                        val shouldContinue = pauseForUser(parsedAction.reason, parsedAction.category, history)
                        if (!shouldContinue) return
                        continue
                    }

                    else -> Unit
                }

                // For OpenApp, check protected target BEFORE running pre-execution recapture
                if (parsedAction is AgentAction.OpenApp) {
                    val launchSafety = SafetyGuard.inspectAction(
                        action = parsedAction,
                        snapshot = snapshot,
                        strictMode = config.strictSafetyMode,
                        protectWeChatCompletely = config.protectWeChatCompletely
                    )
                    if (launchSafety.blocked) {
                        history.add(
                            StepRecord(
                                stepIndex = step,
                                screenHash = screenHash,
                                actionSummary = "动作拦截(${launchSafety.category.name})",
                                outcome = launchSafety.reason,
                                usedVision = sentScreenshot,
                                durationMs = (clockMs() - stepStart).coerceAtLeast(0),
                                blockedBySafety = true,
                                capturedScreenshotLocally = capturedLocally,
                                sentScreenshotToModel = sentScreenshot,
                                sentUiTextToModel = sentUiText,
                                pausedForSafety = true
                            )
                        )
                        val shouldContinue = pauseForUser(launchSafety.reason, launchSafety.category, history)
                        if (!shouldContinue) return
                        continue
                    }
                }

                // Step 4: Unified pre-execution TOCTOU check across ALL executable actions
                val freshWantScreenshot = sentScreenshot || effectiveVisionMode == VisionMode.ALWAYS
                if (freshWantScreenshot) capturedLocally = true
                val fresh = capturer.capture(includeScreenshot = freshWantScreenshot)
                val pkgChanged = snapshot.packageName.isBlank() || fresh.packageName.isBlank() ||
                    fresh.packageName != snapshot.packageName ||
                    (snapshot.windowId != null && fresh.windowId != snapshot.windowId)

                if (pkgChanged) {
                    val reason = "等待模型期间前台应用已切换（${snapshot.packageName} -> ${fresh.packageName}），已取消本次操作防止误执行。"
                    history.add(
                        StepRecord(
                            stepIndex = step,
                            screenHash = screenHash,
                            actionSummary = "前置校验拦截(前台突变)",
                            outcome = reason,
                            usedVision = sentScreenshot,
                            durationMs = (clockMs() - stepStart).coerceAtLeast(0),
                            blockedBySafety = true,
                            capturedScreenshotLocally = capturedLocally,
                            sentScreenshotToModel = sentScreenshot,
                            sentUiTextToModel = sentUiText,
                            pausedForSafety = true
                        )
                    )
                    val shouldContinue = pauseForUser(reason, SafetyCategory.FOREGROUND_CHANGED, history)
                    if (!shouldContinue) return
                    continue
                }

                val freshScreenSafety = SafetyGuard.inspectScreen(
                    snapshot = fresh,
                    strictMode = config.strictSafetyMode,
                    protectWeChatCompletely = config.protectWeChatCompletely
                )
                if (freshScreenSafety.blocked) {
                    history.add(
                        StepRecord(
                            stepIndex = step,
                            screenHash = screenHash,
                            actionSummary = "执行前复检拦截(${freshScreenSafety.category.name})",
                            outcome = freshScreenSafety.reason,
                            usedVision = sentScreenshot,
                            durationMs = (clockMs() - stepStart).coerceAtLeast(0),
                            blockedBySafety = true,
                            capturedScreenshotLocally = capturedLocally,
                            sentScreenshotToModel = sentScreenshot,
                            sentUiTextToModel = sentUiText,
                            pausedForSafety = true
                        )
                    )
                    val shouldContinue = pauseForUser(freshScreenSafety.reason, freshScreenSafety.category, history)
                    if (!shouldContinue) return
                    continue
                }

                val verifiedAction = when (val rebind = rebindAction(parsedAction, snapshot, fresh)) {
                    is RebindOutcome.Failed -> {
                        history.add(
                            StepRecord(
                                stepIndex = step,
                                screenHash = screenHash,
                                actionSummary = "布局复核拦截(${rebind.category.name})",
                                outcome = rebind.reason,
                                usedVision = sentScreenshot,
                                durationMs = (clockMs() - stepStart).coerceAtLeast(0),
                                blockedBySafety = true,
                                capturedScreenshotLocally = capturedLocally,
                                sentScreenshotToModel = sentScreenshot,
                                sentUiTextToModel = sentUiText,
                                pausedForSafety = true
                            )
                        )
                        val shouldContinue = pauseForUser(rebind.reason, rebind.category, history)
                        if (!shouldContinue) return
                        continue
                    }

                    is RebindOutcome.Ready -> rebind.action
                }

                val actionSafety = SafetyGuard.inspectAction(
                    action = verifiedAction,
                    snapshot = fresh,
                    strictMode = config.strictSafetyMode,
                    protectWeChatCompletely = config.protectWeChatCompletely
                )
                if (actionSafety.blocked) {
                    history.add(
                        StepRecord(
                            stepIndex = step,
                            screenHash = screenHash,
                            actionSummary = "动作拦截(${actionSafety.category.name})",
                            outcome = actionSafety.reason,
                            usedVision = sentScreenshot,
                            durationMs = (clockMs() - stepStart).coerceAtLeast(0),
                            blockedBySafety = true,
                            capturedScreenshotLocally = capturedLocally,
                            sentScreenshotToModel = sentScreenshot,
                            sentUiTextToModel = sentUiText,
                            pausedForSafety = true
                        )
                    )
                    val shouldContinue = pauseForUser(actionSafety.reason, actionSafety.category, history)
                    if (!shouldContinue) return
                    continue
                }

                // Step 5: Execute verified & rebound action against fresh snapshot
                val summary = formatAction(verifiedAction)
                _state.update {
                    it.copy(statusMessage = "第 $step/$maxSteps 步：执行 $summary")
                }

                val execResult = executor.execute(verifiedAction, fresh)
                history.add(
                    StepRecord(
                        stepIndex = step,
                        screenHash = screenHash,
                        actionSummary = summary,
                        outcome = execResult.message,
                        usedVision = sentScreenshot,
                        durationMs = (clockMs() - stepStart).coerceAtLeast(0),
                        capturedScreenshotLocally = capturedLocally,
                        sentScreenshotToModel = sentScreenshot,
                        sentUiTextToModel = sentUiText,
                        pausedForSafety = !execResult.success && !config.offlineDemoMode,
                        blockedBySafety = !execResult.success && !config.offlineDemoMode,
                        executionOutcome = execResult.outcome
                    )
                )
                _state.update { it.copy(history = history.toList()) }

                if (config.offlineDemoMode && !execResult.success) {
                    _state.update {
                        it.copy(
                            status = AgentRunStatus.ERROR,
                            statusMessage = "离线演示失败：无障碍手势执行未通过（${execResult.message}），请检查无障碍服务或系统受限设置。",
                            history = history.toList()
                        )
                    }
                    return
                }

                if (!execResult.success) {
                    // Never ask the model to continue from an unverified side effect. Even on resume,
                    // this interrupted task does not claim completion; user must start a fresh task.
                    if (pauseForUser(execResult.message, SafetyCategory.UNKNOWN_TARGET, history)) {
                        _state.update { it.copy(status = AgentRunStatus.STOPPED,
                            statusMessage = "操作未确认，任务已停止；请核对结果后重新发起任务。",
                            history = history.toList()) }
                    }
                    return
                }

                val waitTime = if (verifiedAction is AgentAction.Wait) verifiedAction.durationMs else config.stepDelayMs
                if (waitTime > 0L) {
                    delayFn(waitTime)
                }
            }

            _state.update {
                it.copy(
                    status = AgentRunStatus.STOPPED,
                    statusMessage = "已达到最大步数上限（$maxSteps 步），任务自动停止以防死循环。",
                    history = history.toList()
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            val safeErr = SecretRedactor.scrub(e.message ?: e::class.simpleName.orEmpty(), config.apiKey)
            _state.update {
                it.copy(
                    status = AgentRunStatus.ERROR,
                    statusMessage = "执行出错：$safeErr",
                    history = history.toList()
                )
            }
        }
    }

    private suspend fun pauseForUser(
        reason: String,
        category: SafetyCategory,
        history: List<StepRecord>
    ): Boolean {
        val gate = CompletableDeferred<Boolean>()
        resumeGate = gate
        _state.update {
            it.copy(
                status = AgentRunStatus.PAUSED_FOR_USER,
                pauseReason = reason,
                pauseCategory = category,
                statusMessage = "已暂停等待人工接管：$reason",
                history = history.toList()
            )
        }
        val resumed = gate.await()
        resumeGate = null
        return resumed
    }

    private fun formatAction(action: AgentAction): String = when (action) {
        is AgentAction.Click -> "点击 ${action.elementId?.let { "[$it]" } ?: "(${action.x},${action.y})"}"
        is AgentAction.LongPress -> "长按 ${action.elementId?.let { "[$it]" } ?: "(${action.x},${action.y})"}"
        is AgentAction.InputText -> "输入「${ActionParser.takeCodePoints(SafetyGuard.redactSensitiveText(action.text), 18)}」"
        is AgentAction.Scroll -> "滑动(${action.direction.name})"
        is AgentAction.Back -> "返回"
        is AgentAction.Home -> "回桌面"
        is AgentAction.OpenApp -> "打开 ${action.appName.ifBlank { action.packageName }}"
        is AgentAction.Wait -> "等待 ${action.durationMs}ms"
        is AgentAction.AskUser -> "人工接管"
        is AgentAction.Done -> "完成"
    }

    /** Loopback (http/https) or strict RFC1918 LAN HTTPS endpoints without userinfo may omit API Key. */
    internal fun isSelfHostedEndpoint(url: String): Boolean =
        EndpointPolicy.isKeyOptionalSelfHosted(url)
}
