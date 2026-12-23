package com.openhand.agent.core

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AgentControllerSimulationTest {

    private val baseConfig = AgentConfig(
        baseUrl = "https://mock.local/v1",
        apiKey = "sk-test",
        boundKeyOrigin = EndpointPolicy.originKeyOf("https://mock.local/v1"),
        model = "qwen-vl-plus",
        visionMode = VisionMode.SMART,
        maxSteps = 10,
        stepDelayMs = 0L
    )

    private fun el(
        id: Int,
        text: String,
        clickable: Boolean = true,
        editable: Boolean = false,
        isPassword: Boolean = false,
        bounds: Bounds = Bounds(50, id * 100, 900, id * 100 + 80)
    ) = UiElement(
        id = id,
        text = text,
        bounds = bounds,
        clickable = clickable,
        editable = editable,
        isPassword = isPassword
    )

    @Test
    fun endToEndMultiStepTaskCompletesCleanly() = runTest {
        val screens = listOf(
            ScreenSnapshot("com.android.launcher", "Home", 1080, 2400, listOf(el(1, "设置"), el(2, "相机"), el(3, "浏览器"), el(4, "日历"))),
            ScreenSnapshot("com.android.settings", "Main", 1080, 2400, listOf(el(1, "WLAN"), el(2, "蓝牙"), el(3, "显示与亮度"), el(4, "声音"))),
            ScreenSnapshot("com.android.settings", "Display", 1080, 2400, listOf(el(1, "深色模式"), el(2, "自动亮度"), el(3, "字号"), el(4, "护眼"))),
            ScreenSnapshot("com.android.settings", "DisplayDark", 1080, 2400, listOf(el(1, "深色模式已开启"), el(2, "自动亮度"), el(3, "字号"), el(4, "护眼")))
        )
        var screenIdx = 0
        val executed = mutableListOf<AgentAction>()

        val responses = ArrayDeque(
            listOf(
                """{"action":"open_app","app":"设置","reason":"打开系统设置"}""",
                """{"action":"click","id":3,"reason":"进入显示与亮度"}""",
                """{"action":"click","id":1,"reason":"开启深色模式"}""",
                """{"action":"done","summary":"深色模式已开启"}"""
            )
        )

        val controller = AgentController(
            capturer = object : ScreenCapturer {
                override suspend fun capture(includeScreenshot: Boolean) = screens[screenIdx.coerceAtMost(screens.lastIndex)]
            },
            executor = object : ActionExecutor {
                override suspend fun execute(action: AgentAction, snapshot: ScreenSnapshot): ExecutionResult {
                    executed.add(action)
                    screenIdx++
                    return ExecutionResult(true, "OK")
                }
            },
            llmFactory = {
                object : VisionLlmClient {
                    override suspend fun decideNextAction(systemPrompt: String, userPrompt: String, screenshotBase64: String?): String {
                        return responses.removeFirst()
                    }
                }
            },
            scope = this,
            delayFn = {}
        )

        controller.startTask("打开设置开启深色模式", baseConfig)
        advanceUntilIdle()

        val st = controller.state.value
        assertEquals(AgentRunStatus.COMPLETED, st.status)
        assertEquals("深色模式已开启", st.statusMessage)
        assertEquals(3, executed.size)
        assertEquals(4, st.history.size)
    }

    @Test
    fun midTaskCaptchaPausesWithoutCallingLlmAndResumesAfterUserSolves() = runTest {
        var phase = 0
        var llmCalls = 0
        val capturer = object : ScreenCapturer {
            override suspend fun capture(includeScreenshot: Boolean): ScreenSnapshot {
                return when (phase) {
                    0 -> ScreenSnapshot("com.shop", "Home", 1080, 2400, listOf(el(1, "我的订单"), el(2, "首页"), el(3, "分类"), el(4, "购物车")))
                    1 -> ScreenSnapshot("com.shop", "Verify", 1080, 2400, listOf(el(1, "请拖动滑块完成安全验证")))
                    else -> ScreenSnapshot("com.shop", "Orders", 1080, 2400, listOf(el(1, "待收货 1 件"), el(2, "全部订单"), el(3, "退换"), el(4, "评价")))
                }
            }
        }
        val executor = object : ActionExecutor {
            override suspend fun execute(action: AgentAction, snapshot: ScreenSnapshot): ExecutionResult {
                phase = 1
                return ExecutionResult(true, "已点击")
            }
        }
        val llm = object : VisionLlmClient {
            override suspend fun decideNextAction(systemPrompt: String, userPrompt: String, screenshotBase64: String?): String {
                llmCalls++
                return if (llmCalls == 1) {
                    """{"action":"click","id":1,"reason":"点我的订单"}"""
                } else {
                    """{"action":"done","summary":"已进入订单页，有 1 件待收货"}"""
                }
            }
        }

        val controller = AgentController(capturer, executor, { llm }, scope = this, delayFn = {})
        controller.startTask("查看我的待收货订单", baseConfig)
        advanceUntilIdle()

        assertEquals(AgentRunStatus.PAUSED_FOR_USER, controller.state.value.status)
        assertEquals(SafetyCategory.CAPTCHA_CHALLENGE, controller.state.value.pauseCategory)
        assertEquals(1, llmCalls)

        phase = 2
        controller.resumeAfterUser()
        advanceUntilIdle()

        assertEquals(AgentRunStatus.COMPLETED, controller.state.value.status)
        assertEquals(2, llmCalls)
        assertTrue(controller.state.value.history.any { it.blockedBySafety })
    }

    @Test
    fun toctouPreExecutionCheckCatchesPaymentPopupAppearingDuringLlmLatency() = runTest {
        // Real Stage-2 / TOCTOU test (ChatGPT #2 & #5 + Gemini #5):
        // 1st capture (before LLM) is completely safe -> LLM returns click(id=2) ->
        // While LLM was thinking, a payment popup appears -> fresh pre-execution re-capture MUST intercept!
        var captureCount = 0
        var executorInvoked = false
        var llmInvoked = false

        val safeScreen = ScreenSnapshot("com.shop", "Detail", 1080, 2400, listOf(el(1, "商品介绍"), el(2, "查看规格"), el(3, "收藏"), el(4, "客服")))
        val popupPayScreen = ScreenSnapshot("com.shop", "Detail", 1080, 2400, listOf(el(1, "快捷支付弹窗"), el(2, "确认付款 ¥99.00")))

        val controller = AgentController(
            capturer = object : ScreenCapturer {
                override suspend fun capture(includeScreenshot: Boolean): ScreenSnapshot {
                    captureCount++
                    return if (captureCount == 1) safeScreen else popupPayScreen
                }
            },
            executor = object : ActionExecutor {
                override suspend fun execute(action: AgentAction, snapshot: ScreenSnapshot): ExecutionResult {
                    executorInvoked = true
                    return ExecutionResult(true, "clicked")
                }
            },
            llmFactory = {
                object : VisionLlmClient {
                    override suspend fun decideNextAction(systemPrompt: String, userPrompt: String, screenshotBase64: String?): String {
                        llmInvoked = true
                        return """{"action":"click","id":2,"reason":"查看规格"}"""
                    }
                }
            },
            scope = this,
            delayFn = {}
        )

        controller.startTask("查看商品规格", baseConfig)
        advanceUntilIdle()

        assertTrue("LLM must have been called on the initially safe screen", llmInvoked)
        assertEquals(2, captureCount)
        assertFalse("Executor MUST NOT run when payment popup appeared during LLM call", executorInvoked)
        assertEquals(AgentRunStatus.PAUSED_FOR_USER, controller.state.value.status)
        assertEquals(SafetyCategory.PAYMENT_OR_AUTH, controller.state.value.pauseCategory)
        controller.emergencyStop()
    }

    @Test
    fun toctouPreExecutionCheckAbortsWhenForegroundAppSwitchesDuringLlmCall() = runTest {
        var captureCount = 0
        var executorInvoked = false

        val controller = AgentController(
            capturer = object : ScreenCapturer {
                override suspend fun capture(includeScreenshot: Boolean): ScreenSnapshot {
                    captureCount++
                    return if (captureCount == 1) {
                        ScreenSnapshot("com.shop", "Home", 1080, 2400, listOf(el(1, "推荐"), el(2, "搜索"), el(3, "分类"), el(4, "活动")))
                    } else {
                        ScreenSnapshot("com.sudden.ad", "Popup", 1080, 2400, listOf(el(1, "立即下载")))
                    }
                }
            },
            executor = object : ActionExecutor {
                override suspend fun execute(action: AgentAction, snapshot: ScreenSnapshot): ExecutionResult {
                    executorInvoked = true
                    return ExecutionResult(true, "clicked")
                }
            },
            llmFactory = {
                object : VisionLlmClient {
                    override suspend fun decideNextAction(systemPrompt: String, userPrompt: String, screenshotBase64: String?): String {
                        return """{"action":"click","id":2}"""
                    }
                }
            },
            scope = this,
            delayFn = {}
        )

        controller.startTask("搜索商品", baseConfig)
        advanceUntilIdle()

        assertFalse(executorInvoked)
        assertEquals(AgentRunStatus.PAUSED_FOR_USER, controller.state.value.status)
        assertEquals(SafetyCategory.FOREGROUND_CHANGED, controller.state.value.pauseCategory)
        controller.emergencyStop()
    }

    @Test
    fun trueStage2BlocksCoordinateClickOverDestructiveButtonWhenStrictModeOff() = runTest {
        // Demonstrates Stage-2 independently blocking a raw coordinate click even when Stage-1 allowed the screen (strictMode=false)
        var executorInvoked = false
        var llmCalled = false
        val deleteBounds = Bounds(300, 1200, 780, 1320)
        val snap = ScreenSnapshot(
            packageName = "com.android.settings",
            activityName = "AccountSettings",
            width = 1080,
            height = 2400,
            elements = listOf(
                el(1, "账号信息"),
                el(2, "修改昵称"),
                el(3, "通知设置"),
                el(4, "永久注销", bounds = deleteBounds)
            )
        )

        val controller = AgentController(
            capturer = object : ScreenCapturer {
                override suspend fun capture(includeScreenshot: Boolean) = snap
            },
            executor = object : ActionExecutor {
                override suspend fun execute(action: AgentAction, snapshot: ScreenSnapshot): ExecutionResult {
                    executorInvoked = true
                    return ExecutionResult(true, "clicked")
                }
            },
            llmFactory = {
                object : VisionLlmClient {
                    override suspend fun decideNextAction(systemPrompt: String, userPrompt: String, screenshotBase64: String?): String {
                        llmCalled = true
                        // LLM tries raw coordinate click without elementId!
                        return """{"action":"click","x":540,"y":1260,"reason":"点底部按钮"}"""
                    }
                }
            },
            scope = this,
            delayFn = {}
        )

        controller.startTask("修改昵称", baseConfig.copy(strictSafetyMode = false))
        advanceUntilIdle()

        assertTrue("Stage-1 allowed screen with strictMode=false so LLM ran", llmCalled)
        assertFalse("Stage-2 MUST catch coordinate click on 永久注销 before executor runs", executorInvoked)
        assertEquals(AgentRunStatus.PAUSED_FOR_USER, controller.state.value.status)
        assertEquals(SafetyCategory.DESTRUCTIVE_ACTION, controller.state.value.pauseCategory)
        controller.emergencyStop()
    }

    @Test
    fun stuckScreenEscalatesToVisionThenAbortsRunawayLoop() = runTest {
        val visionFlags = mutableListOf<Boolean>()
        val staticRichSnap = ScreenSnapshot(
            packageName = "com.stubborn.app",
            width = 1080,
            height = 2400,
            elements = listOf(el(1, "按钮A"), el(2, "按钮B"), el(3, "按钮C"), el(4, "按钮D")),
            screenshotBase64 = "somCompressedJpeg"
        )

        val controller = AgentController(
            capturer = object : ScreenCapturer {
                override suspend fun capture(includeScreenshot: Boolean) = staticRichSnap
            },
            executor = object : ActionExecutor {
                override suspend fun execute(action: AgentAction, snapshot: ScreenSnapshot) = ExecutionResult(true, "clicked")
            },
            llmFactory = {
                object : VisionLlmClient {
                    override suspend fun decideNextAction(systemPrompt: String, userPrompt: String, screenshotBase64: String?): String {
                        visionFlags.add(screenshotBase64 != null)
                        return """{"action":"click","id":1,"reason":"重试"}"""
                    }
                }
            },
            scope = this,
            delayFn = {}
        )

        controller.startTask("点一个没反应的按钮", baseConfig)
        advanceUntilIdle()

        assertEquals(listOf(false, true, true), visionFlags)
        assertEquals(AgentRunStatus.STOPPED, controller.state.value.status)
        assertTrue(controller.state.value.statusMessage.contains("死循环"))
    }

    @Test
    fun maxStepsCapPreventsInfiniteRun() = runTest {
        var counter = 0
        val controller = AgentController(
            capturer = object : ScreenCapturer {
                override suspend fun capture(includeScreenshot: Boolean): ScreenSnapshot {
                    counter++
                    return ScreenSnapshot("com.feed", "Feed", 1080, 2400, listOf(el(1, "动态 $counter"), el(2, "赞"), el(3, "评"), el(4, "转")))
                }
            },
            executor = object : ActionExecutor {
                override suspend fun execute(action: AgentAction, snapshot: ScreenSnapshot) = ExecutionResult(true, "scrolled")
            },
            llmFactory = {
                object : VisionLlmClient {
                    override suspend fun decideNextAction(systemPrompt: String, userPrompt: String, screenshotBase64: String?): String {
                        return """{"action":"scroll","direction":"down"}"""
                    }
                }
            },
            scope = this,
            delayFn = {}
        )

        controller.startTask("一直往下刷", baseConfig.copy(maxSteps = 3))
        advanceUntilIdle()

        assertEquals(AgentRunStatus.STOPPED, controller.state.value.status)
        assertEquals(3, controller.state.value.history.size)
        assertTrue(controller.state.value.statusMessage.contains("最大步数上限"))
    }

    @Test
    fun rejectsMissingApiKeyForCloudEndpoint() = runTest {
        val controller = AgentController(
            capturer = object : ScreenCapturer {
                override suspend fun capture(includeScreenshot: Boolean) = error("should not capture")
            },
            executor = object : ActionExecutor {
                override suspend fun execute(action: AgentAction, snapshot: ScreenSnapshot) = error("should not exec")
            },
            llmFactory = { OfflineDemoLlmClient() },
            scope = this,
            delayFn = {}
        )

        controller.startTask("打开设置", baseConfig.copy(apiKey = "", offlineDemoMode = false))
        assertEquals(AgentRunStatus.ERROR, controller.state.value.status)
        assertTrue(controller.state.value.statusMessage.contains("API Key"))
    }

    @Test
    fun offlineDemoModeCompletesThreeStepSelfTestWithoutApiKey() = runTest {
        var idx = 0
        val controller = AgentController(
            capturer = object : ScreenCapturer {
                override suspend fun capture(includeScreenshot: Boolean): ScreenSnapshot {
                    idx++
                    return ScreenSnapshot("com.demo", "Page$idx", 1080, 2400, listOf(el(1, "卡片$idx"), el(2, "B"), el(3, "C"), el(4, "D")))
                }
            },
            executor = object : ActionExecutor {
                override suspend fun execute(action: AgentAction, snapshot: ScreenSnapshot) = ExecutionResult(true, "ok")
            },
            llmFactory = { OfflineDemoLlmClient() },
            scope = this,
            delayFn = {}
        )

        controller.startTask("测试无障碍通道", baseConfig.copy(apiKey = "", offlineDemoMode = true))
        advanceUntilIdle()

        assertEquals(AgentRunStatus.COMPLETED, controller.state.value.status)
        assertEquals(3, controller.state.value.history.size)
    }

    @Test
    fun llmErrorTransitionsCleanlyToErrorState() = runTest {
        val controller = AgentController(
            capturer = object : ScreenCapturer {
                override suspend fun capture(includeScreenshot: Boolean) = ScreenSnapshot("com.app", "A", 1080, 2400, listOf(el(1, "首页")))
            },
            executor = object : ActionExecutor {
                override suspend fun execute(action: AgentAction, snapshot: ScreenSnapshot) = ExecutionResult(true, "ok")
            },
            llmFactory = {
                object : VisionLlmClient {
                    override suspend fun decideNextAction(systemPrompt: String, userPrompt: String, screenshotBase64: String?): String {
                        throw RuntimeException("HTTP 401 Invalid API Key")
                    }
                }
            },
            scope = this,
            delayFn = {}
        )

        controller.startTask("测试报错处理", baseConfig)
        advanceUntilIdle()

        assertEquals(AgentRunStatus.ERROR, controller.state.value.status)
        assertTrue(controller.state.value.statusMessage.contains("HTTP 401"))
    }

    @Test
    fun rebindsShiftedElementCoordinatesInsteadOfClickingStalePosition() = runTest {
        // Exact ChatGPT 6.3 P0 PoC:
        // Decision snapshot: "查看目录" is at y=210.
        // Pre-execution fresh snapshot: "查看书评" now occupies y=210, while "查看目录" shifted to y=710.
        // Controller MUST re-bind and dispatch y=710 (NOT stale y=210)!
        var captureCount = 0
        var dispatchedAction: AgentAction.Click? = null
        var dispatchedLabel = ""

        val snap1 = ScreenSnapshot(
            packageName = "com.reader.app",
            activityName = "BookActivity",
            width = 1080,
            height = 2400,
            elements = listOf(
                UiElement(1, text = "查看目录", className = "android.widget.Button", bounds = Bounds(100, 170, 900, 250), clickable = true),
                UiElement(2, text = "字体设置", className = "android.widget.Button", bounds = Bounds(100, 300, 900, 380), clickable = true),
                UiElement(3, text = "夜间模式", className = "android.widget.Button", bounds = Bounds(100, 430, 900, 510), clickable = true),
                UiElement(4, text = "听书", className = "android.widget.Button", bounds = Bounds(100, 560, 900, 640), clickable = true)
            )
        )
        val snap2 = ScreenSnapshot(
            packageName = "com.reader.app",
            activityName = "BookActivity",
            width = 1080,
            height = 2400,
            elements = listOf(
                UiElement(1, text = "查看书评", className = "android.widget.Button", bounds = Bounds(100, 170, 900, 250), clickable = true),
                UiElement(2, text = "查看目录", className = "android.widget.Button", bounds = Bounds(100, 670, 900, 750), clickable = true),
                UiElement(3, text = "字体设置", className = "android.widget.Button", bounds = Bounds(100, 800, 900, 880), clickable = true),
                UiElement(4, text = "听书", className = "android.widget.Button", bounds = Bounds(100, 930, 900, 1010), clickable = true)
            )
        )

        var llmCalls = 0
        val controller = AgentController(
            capturer = object : ScreenCapturer {
                override suspend fun capture(includeScreenshot: Boolean): ScreenSnapshot {
                    captureCount++
                    return if (captureCount == 1) snap1 else snap2
                }
            },
            executor = object : ActionExecutor {
                override suspend fun execute(action: AgentAction, snapshot: ScreenSnapshot): ExecutionResult {
                    val c = action as AgentAction.Click
                    dispatchedAction = c
                    dispatchedLabel = snapshot.elementsAt(c.x!!, c.y!!, 0).firstOrNull()?.label.orEmpty()
                    return ExecutionResult(true, "clicked $dispatchedLabel at y=${c.y}")
                }
            },
            llmFactory = {
                object : VisionLlmClient {
                    override suspend fun decideNextAction(systemPrompt: String, userPrompt: String, screenshotBase64: String?): String {
                        llmCalls++
                        return if (llmCalls == 1) {
                            """{"action":"click","id":1,"reason":"查看目录"}"""
                        } else {
                            """{"action":"done","summary":"已打开目录"}"""
                        }
                    }
                }
            },
            scope = this,
            delayFn = {}
        )

        controller.startTask("查看目录", baseConfig)
        advanceUntilIdle()

        assertEquals(AgentRunStatus.COMPLETED, controller.state.value.status)
        assertTrue(dispatchedAction != null)
        assertEquals("Must click rebound fresh y=710, NEVER stale y=210", 710, dispatchedAction!!.y)
        assertEquals(2, dispatchedAction!!.elementId)
        assertEquals("查看目录", dispatchedLabel)
    }

    @Test
    fun pausesWithLayoutShiftedWhenTargetElementDisappearsDuringLlmCall() = runTest {
        var captureCount = 0
        var executorInvoked = false
        val snap1 = ScreenSnapshot(
            packageName = "com.reader.app",
            activityName = "BookActivity",
            width = 1080,
            height = 2400,
            elements = listOf(
                UiElement(1, text = "查看目录", className = "android.widget.Button", bounds = Bounds(100, 170, 900, 250), clickable = true),
                UiElement(2, text = "设置", className = "android.widget.Button", bounds = Bounds(100, 300, 900, 380), clickable = true)
            )
        )
        val snap2 = ScreenSnapshot(
            packageName = "com.reader.app",
            activityName = "BookActivity",
            width = 1080,
            height = 2400,
            elements = listOf(
                UiElement(1, text = "立即开通会员", className = "android.widget.Button", bounds = Bounds(100, 170, 900, 250), clickable = true)
            )
        )

        val controller = AgentController(
            capturer = object : ScreenCapturer {
                override suspend fun capture(includeScreenshot: Boolean): ScreenSnapshot {
                    captureCount++
                    return if (captureCount == 1) snap1 else snap2
                }
            },
            executor = object : ActionExecutor {
                override suspend fun execute(action: AgentAction, snapshot: ScreenSnapshot): ExecutionResult {
                    executorInvoked = true
                    return ExecutionResult(true, "should never happen")
                }
            },
            llmFactory = {
                object : VisionLlmClient {
                    override suspend fun decideNextAction(systemPrompt: String, userPrompt: String, screenshotBase64: String?): String {
                        return """{"action":"click","id":1,"reason":"查看目录"}"""
                    }
                }
            },
            scope = this,
            delayFn = {}
        )

        controller.startTask("查看目录", baseConfig)
        advanceUntilIdle()

        assertFalse("Executor MUST NOT run when target button disappeared", executorInvoked)
        assertEquals(AgentRunStatus.PAUSED_FOR_USER, controller.state.value.status)
        assertEquals(SafetyCategory.LAYOUT_SHIFTED, controller.state.value.pauseCategory)
        controller.emergencyStop()
    }

    @Test
    fun offlineDemoFailsHonestlyWhenGestureExecutorReturnsFailure() = runTest {
        // Regression test for ChatGPT 6.3 P0: failing gesture in offline demo MUST end in ERROR, NEVER COMPLETED!
        val controller = AgentController(
            capturer = object : ScreenCapturer {
                override suspend fun capture(includeScreenshot: Boolean) =
                    ScreenSnapshot("com.demo", "Page", 1080, 2400, listOf(el(1, "A"), el(2, "B"), el(3, "C"), el(4, "D")))
            },
            executor = object : ActionExecutor {
                override suspend fun execute(action: AgentAction, snapshot: ScreenSnapshot) =
                    ExecutionResult(false, "滑动失败（无障碍手势被系统拦截）")
            },
            llmFactory = { OfflineDemoLlmClient() },
            scope = this,
            delayFn = {}
        )

        controller.startTask("测试无障碍通道", baseConfig.copy(apiKey = "", offlineDemoMode = true))
        advanceUntilIdle()

        assertEquals(AgentRunStatus.ERROR, controller.state.value.status)
        assertTrue(controller.state.value.statusMessage.contains("离线演示失败"))
    }

    @Test
    fun toctouPreExecutionCheckInterceptsScrollWhenPaymentPopupAppears() = runTest {
        var captures = 0
        var executed = false
        val safe = ScreenSnapshot("com.shop", "Feed", 1080, 2400, listOf(el(1, "A"), el(2, "B"), el(3, "C"), el(4, "D")))
        val payPopup = ScreenSnapshot("com.shop", "Feed", 1080, 2400, listOf(el(1, "确认支付 ¥199")))

        val controller = AgentController(
            capturer = object : ScreenCapturer {
                override suspend fun capture(includeScreenshot: Boolean): ScreenSnapshot {
                    captures++
                    return if (captures == 1) safe else payPopup
                }
            },
            executor = object : ActionExecutor {
                override suspend fun execute(action: AgentAction, snapshot: ScreenSnapshot): ExecutionResult {
                    executed = true
                    return ExecutionResult(true, "scrolled")
                }
            },
            llmFactory = {
                object : VisionLlmClient {
                    override suspend fun decideNextAction(systemPrompt: String, userPrompt: String, screenshotBase64: String?): String {
                        return """{"action":"scroll","direction":"down"}"""
                    }
                }
            },
            scope = this,
            delayFn = {}
        )

        controller.startTask("继续浏览", baseConfig)
        advanceUntilIdle()

        assertFalse("Scroll must NOT execute after payment popup appeared", executed)
        assertEquals(AgentRunStatus.PAUSED_FOR_USER, controller.state.value.status)
        assertEquals(SafetyCategory.PAYMENT_OR_AUTH, controller.state.value.pauseCategory)
        controller.emergencyStop()
    }

    @Test
    fun stage2BlocksOpenAppTargetingProtectedBankOrAlipay() = runTest {
        var executed = false
        val home = ScreenSnapshot("com.android.launcher", "Home", 1080, 2400, listOf(el(1, "设置"), el(2, "日历"), el(3, "相机"), el(4, "浏览器")))
        val controller = AgentController(
            capturer = object : ScreenCapturer {
                override suspend fun capture(includeScreenshot: Boolean) = home
            },
            executor = object : ActionExecutor {
                override suspend fun execute(action: AgentAction, snapshot: ScreenSnapshot): ExecutionResult {
                    executed = true
                    return ExecutionResult(true, "launched")
                }
            },
            llmFactory = {
                object : VisionLlmClient {
                    override suspend fun decideNextAction(systemPrompt: String, userPrompt: String, screenshotBase64: String?): String {
                        return """{"action":"open_app","package":"com.eg.android.AlipayGphone"}"""
                    }
                }
            },
            scope = this,
            delayFn = {}
        )

        controller.startTask("打开应用", baseConfig)
        advanceUntilIdle()

        assertFalse("OpenApp targeting Alipay must be blocked in Stage-2", executed)
        assertEquals(AgentRunStatus.PAUSED_FOR_USER, controller.state.value.status)
        assertEquals(SafetyCategory.PROTECTED_PACKAGE, controller.state.value.pauseCategory)
        controller.emergencyStop()
    }

    @Test
    fun rejectsUserinfoBypassUrlAsSelfHostedEndpoint() = runTest {
        val controller = AgentController(
            capturer = object : ScreenCapturer {
                override suspend fun capture(includeScreenshot: Boolean) = error("should not capture")
            },
            executor = object : ActionExecutor {
                override suspend fun execute(action: AgentAction, snapshot: ScreenSnapshot) = error("should not exec")
            },
            llmFactory = { OfflineDemoLlmClient() },
            scope = this,
            delayFn = {}
        )

        assertFalse(controller.isSelfHostedEndpoint("http://127.0.0.1:80@evil.com/v1"))
        assertFalse(controller.isSelfHostedEndpoint("https://localhost@attacker.org/v1"))
        assertTrue(controller.isSelfHostedEndpoint("http://127.0.0.1:11434/v1"))
        controller.startTask("测试", baseConfig.copy(baseUrl = "https://127.0.0.1@evil.com/v1", apiKey = ""))
        assertEquals(AgentRunStatus.ERROR, controller.state.value.status)
    }

    @Test
    fun rejectsSpoofedTenDotDomainAndMismatchedBoundKeyOrigin() = runTest {
        val controller = AgentController(
            capturer = object : ScreenCapturer {
                override suspend fun capture(includeScreenshot: Boolean) = error("should not capture")
            },
            executor = object : ActionExecutor {
                override suspend fun execute(action: AgentAction, snapshot: ScreenSnapshot) = error("should not exec")
            },
            llmFactory = { OfflineDemoLlmClient() },
            scope = this,
            delayFn = {}
        )

        assertFalse(controller.isSelfHostedEndpoint("https://10.evil.com/v1"))
        controller.startTask("测试", baseConfig.copy(baseUrl = "https://10.evil.com/v1", apiKey = ""))
        assertEquals(AgentRunStatus.ERROR, controller.state.value.status)

        controller.startTask(
            "测试跨源",
            baseConfig.copy(
                baseUrl = "https://api.openai.com/v1",
                apiKey = "sk-qwen-key",
        boundKeyOrigin = EndpointPolicy.originKeyOf("https://api.openai.com/v1"),
                boundKeyOrigin = "https://dashscope.aliyuncs.com:443"
            )
        )
        assertEquals(AgentRunStatus.ERROR, controller.state.value.status)
        assertTrue(controller.state.value.statusMessage.contains("绑定源"))
    }

    @Test
    fun twelveCombinationVisionModeMatrixWithTwoPhaseSmartCapture() = runTest {
        val nodes = (1..6).map { el(it, "模拟课程笔记$it") }
        for (mode in listOf(VisionMode.TEXT_ONLY, VisionMode.SMART, VisionMode.ALWAYS)) {
            for (size in listOf(2, 6)) {
                for (trunc in listOf(false, true)) {
                    var everCapturedImage = false
                    var modelCalls = 0
                    var modelSawImage = false
                    val ctrl = AgentController(
                        capturer = object : ScreenCapturer {
                            override suspend fun capture(includeScreenshot: Boolean): ScreenSnapshot {
                                if (includeScreenshot) everCapturedImage = true
                                return ScreenSnapshot(
                                    "org.example.notes",
                                    "Notes",
                                    1080,
                                    2400,
                                    nodes.take(size),
                                    screenshotBase64 = if (includeScreenshot) "dummy-image" else null,
                                    treeScanTruncated = trunc
                                )
                            }
                        },
                        executor = object : ActionExecutor {
                            override suspend fun execute(action: AgentAction, snapshot: ScreenSnapshot) = ExecutionResult(true, "dummy")
                        },
                        llmFactory = {
                            object : VisionLlmClient {
                                override suspend fun decideNextAction(systemPrompt: String, userPrompt: String, screenshotBase64: String?): String {
                                    modelCalls++
                                    modelSawImage = screenshotBase64 != null
                                    return """{"action":"finish","message":"模拟流程完成"}"""
                                }
                            }
                        },
                        scope = this,
                        delayFn = {}
                    )
                    ctrl.startTask(
                        "读取六项学习笔记",
                        AgentConfig(
                            baseUrl = "https://mock.invalid/v1",
                            apiKey = "dummy",
        boundKeyOrigin = EndpointPolicy.originKeyOf("https://mock.invalid/v1"),
                            model = "mock",
                            visionMode = mode,
                            strictSafetyMode = false,
                            maxSteps = 1,
                            stepDelayMs = 0L
                        )
                    )
                    advanceUntilIdle()
                    val rec = ctrl.state.value.history.single()
                    val tag = "$mode nodes=$size trunc=$trunc"
                    when {
                        mode == VisionMode.TEXT_ONLY -> {
                            assertFalse(tag, everCapturedImage)
                            assertFalse(tag, rec.capturedScreenshotLocally)
                            assertFalse(tag, modelSawImage)
                            assertEquals(tag, 1, modelCalls)
                            assertEquals(tag, AgentRunStatus.COMPLETED, ctrl.state.value.status)
                        }
                        mode == VisionMode.SMART && size == 6 -> {
                            // Key v1.0.4 fix: SMART on rich 6-node screen MUST NOT capture screenshot or false-pause on trunc!
                            assertFalse("$tag must NOT capture image", everCapturedImage)
                            assertFalse("$tag capturedScreenshotLocally", rec.capturedScreenshotLocally)
                            assertFalse("$tag sentScreenshotToModel", rec.sentScreenshotToModel)
                            assertTrue("$tag sentUiTextToModel", rec.sentUiTextToModel)
                            assertEquals(tag, 1, modelCalls)
                            assertEquals(tag, AgentRunStatus.COMPLETED, ctrl.state.value.status)
                        }
                        trunc -> {
                            // SMART with 2 nodes or ALWAYS: captures image -> fails closed on TREE_TRUNCATED
                            assertTrue(tag, everCapturedImage)
                            assertTrue(tag, rec.capturedScreenshotLocally)
                            assertTrue(tag, rec.pausedForSafety)
                            assertEquals(tag, 0, modelCalls)
                            assertEquals(tag, SafetyCategory.TREE_TRUNCATED, ctrl.state.value.pauseCategory)
                        }
                        else -> {
                            assertTrue(tag, everCapturedImage)
                            assertTrue(tag, rec.sentScreenshotToModel)
                            assertTrue(tag, modelSawImage)
                            assertEquals(tag, 1, modelCalls)
                            assertEquals(tag, AgentRunStatus.COMPLETED, ctrl.state.value.status)
                        }
                    }
                    ctrl.emergencyStop(silent = true)
                }
            }
        }
    }

    @Test
    fun toctouPreExecutionCheckBlocksAllExecutableActionsAndNullInputTarget() = runTest {
        val safeRich = ScreenSnapshot(
            "org.example.notes",
            "Notes",
            1080,
            2400,
            listOf(el(1, "标题", editable = true), el(2, "列表A"), el(3, "列表B"), el(4, "列表C"))
        )
        val payPopup = ScreenSnapshot("org.example.notes", "Notes", 1080, 2400, listOf(el(1, "确认支付", clickable = true)))

        for (actionJson in listOf(
            """{"action":"click","id":2}""",
            """{"action":"long_press","id":2}""",
            """{"action":"input","id":1,"text":"资料库"}""",
            """{"action":"scroll","direction":"down"}""",
            """{"action":"back"}""",
            """{"action":"home"}""",
            """{"action":"open_app","app":"日历"}"""
        )) {
            var llmCalled = false
            var execCount = 0
            val c = AgentController(
                capturer = object : ScreenCapturer {
                    override suspend fun capture(includeScreenshot: Boolean) = if (!llmCalled) safeRich else payPopup
                },
                executor = object : ActionExecutor {
                    override suspend fun execute(action: AgentAction, snapshot: ScreenSnapshot): ExecutionResult {
                        execCount++
                        return ExecutionResult(true, "ok")
                    }
                },
                llmFactory = {
                    object : VisionLlmClient {
                        override suspend fun decideNextAction(systemPrompt: String, userPrompt: String, screenshotBase64: String?): String {
                            llmCalled = true
                            return actionJson
                        }
                    }
                },
                scope = this,
                delayFn = {}
            )
            c.startTask("浏览笔记", baseConfig.copy(maxSteps = 1))
            advanceUntilIdle()
            assertEquals("Must block $actionJson", 0, execCount)
            assertEquals("Must pause on $actionJson", AgentRunStatus.PAUSED_FOR_USER, c.state.value.status)
            assertEquals("Must flag PAYMENT_OR_AUTH for $actionJson", SafetyCategory.PAYMENT_OR_AUTH, c.state.value.pauseCategory)
            c.emergencyStop(silent = true)
        }

        // InputText without elementId MUST fail closed even when strictSafetyMode=false
        var blindExec = 0
        val blindCtrl = AgentController(
            capturer = object : ScreenCapturer {
                override suspend fun capture(includeScreenshot: Boolean) = safeRich
            },
            executor = object : ActionExecutor {
                override suspend fun execute(action: AgentAction, snapshot: ScreenSnapshot): ExecutionResult {
                    blindExec++
                    return ExecutionResult(true, "should never run")
                }
            },
            llmFactory = {
                object : VisionLlmClient {
                    override suspend fun decideNextAction(systemPrompt: String, userPrompt: String, screenshotBase64: String?) =
                        """{"action":"input","text":"盲输内容"}"""
                }
            },
            scope = this,
            delayFn = {}
        )
        blindCtrl.startTask("测试无ID输入", baseConfig.copy(strictSafetyMode = false, maxSteps = 1))
        advanceUntilIdle()
        assertEquals(0, blindExec)
        assertEquals(SafetyCategory.UNKNOWN_TARGET, blindCtrl.state.value.pauseCategory)
        blindCtrl.emergencyStop(silent = true)
    }
}
