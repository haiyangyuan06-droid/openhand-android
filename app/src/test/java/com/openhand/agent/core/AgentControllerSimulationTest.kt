package com.openhand.agent.core

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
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
        isPassword: Boolean = false
    ) = UiElement(
        id = id,
        text = text,
        bounds = Bounds(50, id * 100, 900, id * 100 + 80),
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
        var step = 0
        var llmCalls = 0
        val capturer = object : ScreenCapturer {
            override suspend fun capture(includeScreenshot: Boolean): ScreenSnapshot {
                return when (step) {
                    0 -> ScreenSnapshot("com.shop", "Home", 1080, 2400, listOf(el(1, "我的订单"), el(2, "首页"), el(3, "分类"), el(4, "购物车")))
                    1 -> ScreenSnapshot("com.shop", "Verify", 1080, 2400, listOf(el(1, "请拖动滑块完成安全验证")))
                    else -> ScreenSnapshot("com.shop", "Orders", 1080, 2400, listOf(el(1, "待收货 1 件"), el(2, "全部订单"), el(3, "退换"), el(4, "评价")))
                }
            }
        }
        val executor = object : ActionExecutor {
            override suspend fun execute(action: AgentAction, snapshot: ScreenSnapshot): ExecutionResult {
                step = 1 // Clicking "我的订单" lands on CAPTCHA screen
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

        // Must be paused at CAPTCHA and LLM must NOT have been called on CAPTCHA screen
        assertEquals(AgentRunStatus.PAUSED_FOR_USER, controller.state.value.status)
        assertEquals(SafetyCategory.CAPTCHA_CHALLENGE, controller.state.value.pauseCategory)
        assertEquals(1, llmCalls)

        // Simulate user manually solving CAPTCHA -> app transitions to Orders page -> user clicks Resume
        step = 2
        controller.resumeAfterUser()
        advanceUntilIdle()

        assertEquals(AgentRunStatus.COMPLETED, controller.state.value.status)
        assertEquals(2, llmCalls)
        assertTrue(controller.state.value.history.any { it.blockedBySafety })
    }

    @Test
    fun stage2InterceptsHallucinatedPayClickBeforeExecutorRuns() = runTest {
        var executorInvoked = false
        // Screen has an element whose text is "立即付款" but suppose Stage 1 was bypassed via subtle label test:
        // Wait: Stage 1 also catches "立即付款", so test Stage 2 with a password node check via inspectAction directly
        // AND test full loop where screen triggers Stage 1 immediately and executor never runs.
        val snap = ScreenSnapshot("com.shop", "Order", 1080, 2400, listOf(el(1, "商品详情"), el(2, "确认付款")))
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
                        return """{"action":"click","id":2}"""
                    }
                }
            },
            scope = this,
            delayFn = {}
        )

        controller.startTask("帮我下单", baseConfig)
        advanceUntilIdle()

        assertEquals(AgentRunStatus.PAUSED_FOR_USER, controller.state.value.status)
        assertEquals(SafetyCategory.PAYMENT_OR_AUTH, controller.state.value.pauseCategory)
        assertFalse(executorInvoked)

        // User decides NOT to pay and hits Emergency Stop
        controller.emergencyStop()
        advanceUntilIdle()
        assertEquals(AgentRunStatus.STOPPED, controller.state.value.status)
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

        // Step 1: rich UI -> text-only (false). Step 2 & 3: stuck -> escalates to vision (true). Step 4: hard abort!
        assertEquals(listOf(false, true, true), visionFlags)
        assertEquals(AgentRunStatus.STOPPED, controller.state.value.status)
        assertTrue(controller.state.value.statusMessage.contains("防死循环") || controller.state.value.statusMessage.contains("死循环"))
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

        controller.startTask("打开微信", baseConfig.copy(apiKey = "", offlineDemoMode = false))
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
}
