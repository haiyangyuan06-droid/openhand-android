package com.openhand.agent.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StuckDetectorAndPromptTest {

    private fun makeSnap(
        pkg: String = "com.example.app",
        labels: List<String> = listOf("首页", "分类", "搜索", "我的", "订单"),
        hasShot: Boolean = true,
        black: Boolean = false
    ) = ScreenSnapshot(
        packageName = pkg,
        width = 1080,
        height = 2400,
        elements = labels.mapIndexed { i, t ->
            UiElement(
                id = i + 1,
                text = t,
                bounds = Bounds(50, i * 120, 500, i * 120 + 80),
                clickable = true
            )
        },
        screenshotBase64 = if (hasShot) "fakeBase64JpegData" else null,
        isBlackScreen = black
    )

    @Test
    fun screenHashIsDeterministicAndSensitiveToChanges() {
        val detector = StuckDetector()
        val h1 = detector.computeHash(makeSnap(labels = listOf("A", "B")))
        val h2 = detector.computeHash(makeSnap(labels = listOf("A", "B")))
        val h3 = detector.computeHash(makeSnap(labels = listOf("A", "C")))
        assertEquals(h1, h2)
        assertNotEquals(h1, h3)
    }

    @Test
    fun detectsSoftStuckAtTwoIdenticalFramesAndHardAbortAtFour() {
        val detector = StuckDetector(maxIdenticalStreak = 2, maxHardStuck = 4)
        val h = detector.computeHash(makeSnap())

        val s1 = detector.record(h)
        assertFalse(s1.isStuck)
        assertFalse(s1.shouldAbort)

        val s2 = detector.record(h)
        assertTrue(s2.isStuck)
        assertFalse(s2.shouldAbort)
        assertNotNull(s2.hint)

        val s3 = detector.record(h)
        assertTrue(s3.isStuck)
        assertFalse(s3.shouldAbort)

        val s4 = detector.record(h)
        assertTrue(s4.isStuck)
        assertTrue(s4.shouldAbort)
    }

    @Test
    fun detectsPingPongOscillationLoop() {
        val detector = StuckDetector()
        val hA = detector.computeHash(makeSnap(labels = listOf("页面A")))
        val hB = detector.computeHash(makeSnap(labels = listOf("页面B")))

        assertFalse(detector.record(hA).isStuck)
        assertFalse(detector.record(hB).isStuck)
        assertFalse(detector.record(hA).isStuck)
        val osc = detector.record(hB)
        assertTrue(osc.isStuck)
        assertTrue(osc.hint!!.contains("来回跳转"))
    }

    @Test
    fun smartVisionSkipsImageOnRichUiAndEscalatesWhenSparseOrStuck() {
        val rich = makeSnap(labels = listOf("首页", "发现", "搜索", "设置", "消息"))
        assertFalse(PromptBuilder.shouldAttachVision(rich, VisionMode.SMART, isStuck = false))
        assertTrue(PromptBuilder.shouldAttachVision(rich, VisionMode.SMART, isStuck = true))

        val sparse = makeSnap(labels = listOf("仅一个按钮"))
        assertTrue(PromptBuilder.shouldAttachVision(sparse, VisionMode.SMART, isStuck = false))
    }

    @Test
    fun textOnlyNeverAttachesVisionAndBlackScreenNeverAttachesVision() {
        val sparse = makeSnap(labels = listOf("图"))
        assertFalse(PromptBuilder.shouldAttachVision(sparse, VisionMode.TEXT_ONLY, isStuck = true))

        val black = makeSnap(labels = listOf("图"), black = true)
        assertFalse(PromptBuilder.shouldAttachVision(black, VisionMode.ALWAYS, isStuck = true))
    }

    @Test
    fun promptIncludesGoalHistoryElementsAndSafetySystemRules() {
        val snap = makeSnap(labels = listOf("搜索", "推荐"))
        val hist = listOf(StepRecord(1, "abc", "点击 [1]", "已点击", false, 120L))
        val prompt = PromptBuilder.buildUserPrompt(
            goal = "查附近拉面",
            snapshot = snap,
            history = hist,
            stepIndex = 2,
            maxSteps = 15,
            stuckHint = "请换个按钮",
            includeVision = true
        )
        assertTrue(prompt.contains("查附近拉面"))
        assertTrue(prompt.contains("第 2 / 15 步"))
        assertTrue(prompt.contains("[1] 可点元素 \"搜索\""))
        assertTrue(prompt.contains("请换个按钮"))
        assertTrue(PromptBuilder.SYSTEM_PROMPT.contains("严禁尝试破解或绕过验证码"))
    }

    @Test
    fun promptRedactsPiiInGoalHistoryAndStuckHint() {
        val snap = makeSnap(labels = listOf("联系人 13812345678", "银行卡 6222 0212 3456 7890 123"))
        val hist = listOf(
            StepRecord(1, "abc", "输入「+86 139 8765 4321」", "已输入 010-66668888", false, 80L)
        )
        val prompt = PromptBuilder.buildUserPrompt(
            goal = "把手机号 13812345678 和卡号 6222 0212 3456 7890 123 填进备注",
            snapshot = snap,
            history = hist,
            stepIndex = 2,
            maxSteps = 10,
            stuckHint = "勿重复提交 110101199001011234",
            includeVision = false
        )
        assertFalse(prompt.contains("13812345678"))
        assertFalse(prompt.contains("8765 4321"))
        assertFalse(prompt.contains("66668888"))
        assertFalse(prompt.contains("0212 3456"))
        assertFalse(prompt.contains("110101199001011234"))
        assertTrue(prompt.contains("138****5678"))
    }

    @Test
    fun redactsBankCardStraddlingFortyEightCodePointsBoundary() {
        val label = "备注：" + "普通描述文字".repeat(6) + "卡号6222021001123456789"
        val snap = makeSnap(labels = listOf(label))
        val prompt = PromptBuilder.buildUserPrompt("核对备注", snap, emptyList(), 1, 5, null, false)
        assertFalse("Partial raw card digits leaked before redaction: $prompt", prompt.contains("62220210"))
    }
}
