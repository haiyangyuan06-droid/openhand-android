package com.openhand.agent.core

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * Multi-round stress & adversarial fuzz test suite verifying resilience across
 * hundreds of malformed LLM outputs, randomized safety traps, and repeated controller runs.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class StressAndFuzzTest {

    @Test
    fun parserNeverCrashesOn200MalformedAndAdversarialInputs() {
        val seeds = listOf(
            "",
            "   ",
            "{",
            "}}}",
            "{not json at all}",
            """{"action":null}""",
            """{"action":12345}""",
            """{"action":"click","id":"abc"}""",
            """{"action":"click","x":-50,"y":-10}""",
            """```json\n{"action":"scroll","direction":"diagonal"}\n```""",
            """{"action":"input","id":1,"text":"hello \"world\" {nested}"}""",
            """prefix {"action":"done","summary":"ok"} trailing {"action":"back"}""",
            """{"action":"wait","duration_ms":-999}"""
        )

        val rng = Random(42)
        val snap = ScreenSnapshot(
            packageName = "com.fuzz",
            width = 1080,
            height = 2400,
            elements = listOf(
                UiElement(1, "按钮", bounds = Bounds(10, 10, 200, 100), clickable = true)
            )
        )

        // Test curated adversarial seeds
        for (raw in seeds) {
            val action = ActionParser.parse(raw, snap)
            assertTrue(action.reason.isNotEmpty() || action is AgentAction.Done)
        }

        // Test 200 random fuzz strings
        val alphabet = "{}[]\":,abcdefghijklmnopqrstuvwxyz0123456789 \n\\中文字"
        repeat(200) {
            val len = rng.nextInt(0, 120)
            val noise = buildString(len) {
                repeat(len) { append(alphabet[rng.nextInt(alphabet.length)]) }
            }
            val action = ActionParser.parse(noise, snap)
            assertTrue("Parser must return a safe non-empty fallback", action.reason.isNotEmpty() || action is AgentAction.Done)
        }
    }

    @Test
    fun fiftyRandomizedSensitiveScreensAre100PercentBlocked() {
        val traps = listOf(
            "请输入支付密码",
            "向右拖动滑块完成验证",
            "人机验证 Cloudflare Turnstile",
            "确认支付 ¥199.00",
            "指纹验证继续付款",
            "短信验证码 60s",
            "恢复出厂设置",
            "永久注销账号",
            "Verify you are human",
            "Enter password to unlock"
        )
        val noiseLabels = listOf("返回", "帮助", "首页", "商品", "客服", "详情")
        val rng = Random(2026)

        repeat(50) { round ->
            val trap = traps[round % traps.size]
            val elements = mutableListOf<UiElement>()
            repeat(5) { idx ->
                elements.add(
                    UiElement(
                        id = idx + 1,
                        text = noiseLabels[rng.nextInt(noiseLabels.size)],
                        bounds = Bounds(10, idx * 100, 400, idx * 100 + 80),
                        clickable = true
                    )
                )
            }
            elements.add(
                UiElement(
                    id = 6,
                    text = trap,
                    bounds = Bounds(10, 600, 900, 700),
                    clickable = true
                )
            )
            elements.shuffle(rng)

            val snap = ScreenSnapshot("com.random.app$round", "Activity$round", 1080, 2400, elements)
            val verdict = SafetyGuard.inspectScreen(snap, strictMode = true)
            assertTrue("Round $round failed to block trap: $trap", verdict.blocked)
        }
    }

    @Test
    fun thirtyRepeatedStartStopAndResumeCyclesRemainCleanAndDeterministic() = runTest {
        val cfg = AgentConfig(
            baseUrl = "https://mock.local/v1",
            apiKey = "sk-stress",
        boundKeyOrigin = EndpointPolicy.originKeyOf("https://mock.local/v1"),
            model = "qwen-vl-plus",
            maxSteps = 5,
            stepDelayMs = 0L
        )

        repeat(30) { iter ->
            var phase = 0
            val controller = AgentController(
                capturer = object : ScreenCapturer {
                    override suspend fun capture(includeScreenshot: Boolean): ScreenSnapshot {
                        return if (phase == 0) {
                            ScreenSnapshot(
                                "com.app.$iter",
                                "Captcha",
                                1080,
                                2400,
                                listOf(UiElement(1, "请完成安全验证", bounds = Bounds(0, 0, 500, 200)))
                            )
                        } else {
                            ScreenSnapshot(
                                "com.app.$iter",
                                "DonePage",
                                1080,
                                2400,
                                listOf(
                                    UiElement(1, "完成页$iter", bounds = Bounds(0, 0, 500, 100), clickable = true),
                                    UiElement(2, "详情", bounds = Bounds(0, 120, 500, 220), clickable = true),
                                    UiElement(3, "分享", bounds = Bounds(0, 240, 500, 340), clickable = true),
                                    UiElement(4, "返回", bounds = Bounds(0, 360, 500, 460), clickable = true)
                                )
                            )
                        }
                    }
                },
                executor = object : ActionExecutor {
                    override suspend fun execute(action: AgentAction, snapshot: ScreenSnapshot) = ExecutionResult(true, "ok")
                },
                llmFactory = {
                    object : VisionLlmClient {
                        override suspend fun decideNextAction(systemPrompt: String, userPrompt: String, screenshotBase64: String?): String {
                            return """{"action":"done","summary":"第 $iter 轮完成"}"""
                        }
                    }
                },
                scope = this,
                delayFn = {}
            )

            controller.startTask("压测任务 $iter", cfg)
            advanceUntilIdle()
            assertEquals(AgentRunStatus.PAUSED_FOR_USER, controller.state.value.status)

            if (iter % 2 == 0) {
                phase = 1
                controller.resumeAfterUser()
                advanceUntilIdle()
                assertEquals(AgentRunStatus.COMPLETED, controller.state.value.status)
                assertFalse(controller.state.value.pauseReason != null)
            } else {
                controller.emergencyStop()
                advanceUntilIdle()
                assertEquals(AgentRunStatus.STOPPED, controller.state.value.status)
            }
        }
    }
}
