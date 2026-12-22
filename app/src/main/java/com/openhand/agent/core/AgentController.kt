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
 * Core 5-step autonomous mobile agent loop (v1.0.2):
 * 1) Capture screen (Accessibility tree + optional SoM compressed screenshot)
 * 2) Local Stage-1 SafetyGuard check (BEFORE LLM call)
 * 3) Query Vision/Text LLM with SMART vision policy & StuckDetector feedback
 * 4) Pre-execution TOCTOU fresh capture (including blackout check when vision enabled) +
 *    target element identity re-binding (prevents clicking stale coordinates after layout shift!) +
 *    Stage-2 SafetyGuard validation
 * 5) Execute rebound action, fail honestly if offline demo gesture fails, repeat until terminal state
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

        if (!config.offlineDemoMode && config.apiKey.isBlank() && !isSelfHostedEndpoint(config.baseUrl)) {
            _state.update {
                it.copy(
                    status = AgentRunStatus.ERROR,
                    statusMessage = "未配置 API Key，请先填入密钥或开启「离线演示模式」"
                )
            }
            return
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
     * - If the target element shifted position (e.g. y=210 -> y=710), returns a NEW action with fresh coordinates.
     * - If the target disappeared or cannot be uniquely identified, fails closed (LAYOUT_SHIFTED) instead of
     *   clicking whatever new button now occupies the old coordinate!
     */
    internal fun rebindAction(
        action: AgentAction,
        origSnapshot: ScreenSnapshot,
        freshSnapshot: ScreenSnapshot
    ): RebindOutcome {
        val origId = when (action) {
            is AgentAction.Click -> action.elementId
            is AgentAction.LongPress -> action.elementId
            is AgentAction.InputText -> action.elementId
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

        val hasExplicitText = orig.text.isNotBlank() || orig.contentDesc.isNotBlank()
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

        // 2. Visible text/contentDesc identity + className compatibility
        if (hasExplicitText) {
            val byLabelAndClass = candidates.filter {
                it.text.trim() == orig.text.trim() &&
                    it.contentDesc.trim() == orig.contentDesc.trim() &&
                    (orig.className.isBlank() || it.className == orig.className) &&
                    it.isPassword == orig.isPassword
            }
            if (byLabelAndClass.size == 1) return byLabelAndClass.first()
            if (byLabelAndClass.size > 1) return pickClosestOrNull(orig, byLabelAndClass, maxDistPx = 48)
        }

        // 3. ResourceId-only identity when original element had no text/contentDesc (e.g. icon button)
        if (!hasExplicitText && orig.resourceId.isNotBlank()) {
            val byResId = candidates.filter {
                it.resourceId == orig.resourceId &&
                    it.className == orig.className &&
                    it.isPassword == orig.isPassword &&
                    it.text.isBlank() && it.contentDesc.isBlank()
            }
            if (byResId.size == 1) return byResId.first()
            if (byResId.size > 1) return pickClosestOrNull(orig, byResId, maxDistPx = 32)
        }

        // 4. Anonymous node without text/desc/resourceId: only accept same class at virtually identical coordinates
        if (!hasExplicitText && orig.resourceId.isBlank()) {
            val byPos = candidates.filter {
                it.className == orig.className &&
                    it.isPassword == orig.isPassword &&
                    it.text.isBlank() && it.contentDesc.isBlank() &&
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
            // Ambiguous tie -> fail closed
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

                // Step 1: Capture UI tree (+ screenshot if vision mode allows)
                val wantScreenshot = config.visionMode != VisionMode.TEXT_ONLY
                val snapshot = capturer.capture(includeScreenshot = wantScreenshot)
                val screenHash = stuckDetector.computeHash(snapshot)

                // Step 2: Stage-1 Local Safety Guard (BEFORE uploading anything to LLM)
                val screenSafety = SafetyGuard.inspectScreen(
                    snapshot = snapshot,
                    strictMode = config.strictSafetyMode,
                    protectWeChatCompletely = config.protectWeChatCompletely
                )
                if (screenSafety.blocked) {
                    val rec = StepRecord(
                        stepIndex = step,
                        screenHash = screenHash,
                        actionSummary = "安全拦截(${screenSafety.category.name})",
                        outcome = screenSafety.reason,
                        usedVision = false,
                        durationMs = (clockMs() - stepStart).coerceAtLeast(0),
                        blockedBySafety = true
                    )
                    history.add(rec)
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

                // Step 3: Decide whether to attach SoM screenshot (SMART token-saving policy)
                val attachVision = PromptBuilder.shouldAttachVision(
                    snapshot = snapshot,
                    mode = config.visionMode,
                    isStuck = lastStuckStatus.isStuck
                )

                _state.update {
                    it.copy(
                        statusMessage = "第 $step/$maxSteps 步：大模型思考中（${if (attachVision) "视觉+控件" else "纯控件省流"}）..."
                    )
                }

                val userPrompt = PromptBuilder.buildUserPrompt(
                    goal = goal,
                    snapshot = snapshot,
                    history = history,
                    stepIndex = step,
                    maxSteps = maxSteps,
                    stuckHint = lastStuckStatus.hint,
                    includeVision = attachVision
                )

                val rawDecision = llm.decideNextAction(
                    systemPrompt = PromptBuilder.SYSTEM_PROMPT,
                    userPrompt = userPrompt,
                    screenshotBase64 = if (attachVision) snapshot.screenshotBase64 else null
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
                                usedVision = attachVision,
                                durationMs = (clockMs() - stepStart).coerceAtLeast(0)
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
                        history.add(
                            StepRecord(
                                stepIndex = step,
                                screenHash = screenHash,
                                actionSummary = "请求人工接管",
                                outcome = parsedAction.reason,
                                usedVision = attachVision,
                                durationMs = (clockMs() - stepStart).coerceAtLeast(0),
                                blockedBySafety = parsedAction.category != SafetyCategory.NONE
                            )
                        )
                        val shouldContinue = pauseForUser(parsedAction.reason, parsedAction.category, history)
                        if (!shouldContinue) return
                        continue
                    }

                    else -> Unit
                }

                // Step 4: Pre-execution TOCTOU re-verification on a FRESH live snapshot + target identity re-binding
                val needsFreshCheck = parsedAction is AgentAction.Click ||
                    parsedAction is AgentAction.LongPress ||
                    parsedAction is AgentAction.InputText ||
                    parsedAction is AgentAction.Scroll ||
                    parsedAction is AgentAction.Back ||
                    parsedAction is AgentAction.Home

                var executionSnapshot = snapshot
                var verifiedAction = parsedAction

                if (needsFreshCheck) {
                    // Include screenshot blackout check when vision mode allows, catching newly popped FLAG_SECURE sheets
                    val fresh = capturer.capture(includeScreenshot = wantScreenshot)
                    val pkgChanged = snapshot.packageName.isNotBlank() &&
                        fresh.packageName.isNotBlank() &&
                        fresh.packageName != snapshot.packageName

                    if (pkgChanged) {
                        val reason = "等待模型期间前台应用已切换（${snapshot.packageName} -> ${fresh.packageName}），已取消本次点击防止误点。"
                        history.add(
                            StepRecord(
                                stepIndex = step,
                                screenHash = screenHash,
                                actionSummary = "前置校验拦截(前台突变)",
                                outcome = reason,
                                usedVision = attachVision,
                                durationMs = (clockMs() - stepStart).coerceAtLeast(0),
                                blockedBySafety = true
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
                                usedVision = attachVision,
                                durationMs = (clockMs() - stepStart).coerceAtLeast(0),
                                blockedBySafety = true
                            )
                        )
                        val shouldContinue = pauseForUser(freshScreenSafety.reason, freshScreenSafety.category, history)
                        if (!shouldContinue) return
                        continue
                    }

                    // Re-bind target element identity & fresh coordinates so layout shifts never click stale positions
                    when (val rebind = rebindAction(parsedAction, snapshot, fresh)) {
                        is RebindOutcome.Failed -> {
                            history.add(
                                StepRecord(
                                    stepIndex = step,
                                    screenHash = screenHash,
                                    actionSummary = "布局复核拦截(${rebind.category.name})",
                                    outcome = rebind.reason,
                                    usedVision = attachVision,
                                    durationMs = (clockMs() - stepStart).coerceAtLeast(0),
                                    blockedBySafety = true
                                )
                            )
                            val shouldContinue = pauseForUser(rebind.reason, rebind.category, history)
                            if (!shouldContinue) return
                            continue
                        }

                        is RebindOutcome.Ready -> {
                            verifiedAction = rebind.action
                        }
                    }

                    executionSnapshot = fresh
                }

                // Stage-2 Local Action Safety Guard (validates OpenApp, rebound elementId, password target, full-tree bounds & blank coords)
                val actionSafety = SafetyGuard.inspectAction(
                    action = verifiedAction,
                    snapshot = executionSnapshot,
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
                            usedVision = attachVision,
                            durationMs = (clockMs() - stepStart).coerceAtLeast(0),
                            blockedBySafety = true
                        )
                    )
                    val shouldContinue = pauseForUser(actionSafety.reason, actionSafety.category, history)
                    if (!shouldContinue) return
                    continue
                }

                // Step 5: Execute verified & rebound gesture against the fresh snapshot
                val summary = formatAction(verifiedAction)
                _state.update {
                    it.copy(statusMessage = "第 $step/$maxSteps 步：执行 $summary")
                }

                val execResult = executor.execute(verifiedAction, executionSnapshot)
                history.add(
                    StepRecord(
                        stepIndex = step,
                        screenHash = screenHash,
                        actionSummary = summary,
                        outcome = execResult.message,
                        usedVision = attachVision,
                        durationMs = (clockMs() - stepStart).coerceAtLeast(0)
                    )
                )
                _state.update { it.copy(history = history.toList()) }

                // Honest offline self-test: if gesture dispatch fails during offline demo, NEVER report COMPLETED!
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
            _state.update {
                it.copy(
                    status = AgentRunStatus.ERROR,
                    statusMessage = "执行出错：${e.message ?: e::class.simpleName}",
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
        is AgentAction.InputText -> "输入「${SafetyGuard.redactSensitiveText(action.text).take(18)}」"
        is AgentAction.Scroll -> "滑动(${action.direction.name})"
        is AgentAction.Back -> "返回"
        is AgentAction.Home -> "回桌面"
        is AgentAction.OpenApp -> "打开 ${action.appName.ifBlank { action.packageName }}"
        is AgentAction.Wait -> "等待 ${action.durationMs}ms"
        is AgentAction.AskUser -> "人工接管"
        is AgentAction.Done -> "完成"
    }

    /** Loopback (http/https) or self-hosted LAN HTTPS endpoints without userinfo may omit API Key (e.g. Ollama). */
    internal fun isSelfHostedEndpoint(url: String): Boolean {
        val uri = runCatching { java.net.URI(url.trim()) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase() ?: return false
        if (scheme != "http" && scheme != "https") return false
        if (uri.rawUserInfo != null || uri.rawAuthority.orEmpty().contains('@')) return false
        val host = uri.host?.lowercase() ?: return false
        return host == "localhost" ||
            host == "127.0.0.1" ||
            host.startsWith("192.168.") ||
            host.startsWith("10.") ||
            Regex("^172\\.(1[6-9]|2\\d|3[01])\\.").containsMatchIn(host)
    }
}
