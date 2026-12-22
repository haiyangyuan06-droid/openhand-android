package com.openhand.agent.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Platform bridge for capturing current screen UI tree and optional SoM screenshot. */
interface ScreenCapturer {
    suspend fun capture(includeScreenshot: Boolean): ScreenSnapshot
}

/** Platform bridge for executing gestures and global Android actions. */
interface ActionExecutor {
    suspend fun execute(action: AgentAction, snapshot: ScreenSnapshot): ExecutionResult
}

/**
 * Core 5-step autonomous mobile agent loop:
 * 1) Capture screen (Accessibility tree + optional SoM compressed screenshot)
 * 2) Local Stage-1 SafetyGuard check (BEFORE LLM call)
 * 3) Query Vision/Text LLM with SMART vision policy & StuckDetector feedback
 * 4) Local Stage-2 SafetyGuard check (BEFORE gesture execution)
 * 5) Execute action, wait for settle, repeat until Done / AskUser / EmergencyStop / MaxSteps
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

        if (!config.offlineDemoMode && config.apiKey.isBlank() && !isLocalEndpoint(config.baseUrl)) {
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
                val screenSafety = SafetyGuard.inspectScreen(snapshot, strictMode = config.strictSafetyMode)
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

                val action = ActionParser.parse(rawDecision, snapshot)

                // Handle terminal or handoff actions directly
                when (action) {
                    is AgentAction.Done -> {
                        history.add(
                            StepRecord(
                                stepIndex = step,
                                screenHash = screenHash,
                                actionSummary = "完成",
                                outcome = action.summary,
                                usedVision = attachVision,
                                durationMs = (clockMs() - stepStart).coerceAtLeast(0)
                            )
                        )
                        _state.update {
                            it.copy(
                                status = AgentRunStatus.COMPLETED,
                                statusMessage = action.summary,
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
                                outcome = action.reason,
                                usedVision = attachVision,
                                durationMs = (clockMs() - stepStart).coerceAtLeast(0),
                                blockedBySafety = action.category != SafetyCategory.NONE
                            )
                        )
                        val shouldContinue = pauseForUser(action.reason, action.category, history)
                        if (!shouldContinue) return
                        continue
                    }

                    else -> Unit
                }

                // Step 4: Pre-execution TOCTOU re-verification on a FRESH live UI snapshot
                // Protects against popups/payment sheets/app switches that occurred while waiting for LLM
                val needsFreshCheck = action is AgentAction.Click ||
                    action is AgentAction.LongPress ||
                    action is AgentAction.InputText

                val executionSnapshot = if (needsFreshCheck) {
                    val fresh = capturer.capture(includeScreenshot = false)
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

                    val freshScreenSafety = SafetyGuard.inspectScreen(fresh, strictMode = config.strictSafetyMode)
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
                    fresh
                } else {
                    snapshot
                }

                // Stage-2 Local Action Safety Guard (validates both elementId AND geometric coordinates x,y)
                val actionSafety = SafetyGuard.inspectAction(action, executionSnapshot)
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

                // Step 5: Execute gesture / input against the verified fresh snapshot
                val summary = formatAction(action)
                _state.update {
                    it.copy(statusMessage = "第 $step/$maxSteps 步：执行 $summary")
                }

                val execResult = executor.execute(action, executionSnapshot)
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

                val waitTime = if (action is AgentAction.Wait) action.durationMs else config.stepDelayMs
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
        is AgentAction.InputText -> "输入「${action.text.take(18)}」"
        is AgentAction.Scroll -> "滑动(${action.direction.name})"
        is AgentAction.Back -> "返回"
        is AgentAction.Home -> "回桌面"
        is AgentAction.OpenApp -> "打开 ${action.appName.ifBlank { action.packageName }}"
        is AgentAction.Wait -> "等待 ${action.durationMs}ms"
        is AgentAction.AskUser -> "人工接管"
        is AgentAction.Done -> "完成"
    }

    private fun isLocalEndpoint(url: String): Boolean {
        val u = url.lowercase()
        return u.contains("127.0.0.1") || u.contains("localhost") || u.contains("192.168.") || u.contains("10.0.")
    }
}
