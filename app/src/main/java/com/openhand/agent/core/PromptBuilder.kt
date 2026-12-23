package com.openhand.agent.core

/**
 * Constructs concise, safety-hardened prompts and decides whether a step needs
 * a compressed Set-of-Mark (SoM) screenshot or can run text-only to save latency and tokens.
 */
object PromptBuilder {

    const val SYSTEM_PROMPT = """你是 OpenHand，运行在用户本人安卓手机上的自动化操作助手。
每次你会收到：用户任务目标、最近执行历史、当前屏幕控件编号列表（以及可能附带的带编号截图）。
你必须严格只输出一个 JSON 对象，不要输出任何额外解释或 Markdown 废话。

可用动作（action 必须是以下之一）：
1. {"action":"click","id":编号,"reason":"简短原因"} — 优先使用控件编号点击
2. {"action":"long_press","id":编号,"reason":"简短原因"}
3. {"action":"input","id":编号,"text":"要输入的内容","submit":true或false,"reason":"简短原因"}
4. {"action":"scroll","direction":"down|up|left|right","reason":"简短原因"}
5. {"action":"back","reason":"简短原因"}
6. {"action":"home","reason":"简短原因"}
7. {"action":"open_app","app":"应用名或包名","reason":"简短原因"}
8. {"action":"wait","duration_ms":1500,"reason":"等待加载"}
9. {"action":"ask_user","reason":"说明需要用户手动做什么"} — 遇到验证码、密码、登录授权、支付付款、删号等敏感界面时必须立刻返回此动作
10. {"action":"done","summary":"向用户汇报已完成的结果"}

绝对安全红线：
- 严禁尝试破解或绕过验证码、图形滑块、人机校验。
- 严禁猜测或填写密码、支付密码、银行卡号。
- 严禁替用户点击“确认支付/立即付款/转账/卸载/注销”。
- 遇到以上情况立刻返回 ask_user，交由用户亲自处理。"""

    /**
     * Pure tree-level check for two-phase SMART capture: decides whether a screenshot should be
     * requested at all, avoiding unnecessary screen captures on text-rich pages (>= 4 interactive nodes).
     */
    fun needsVisionForTree(snapshot: ScreenSnapshot, isStuck: Boolean): Boolean {
        if (isStuck || snapshot.hasOpaqueWebOrSurface) return true
        val richInteractive = snapshot.elements.count {
            (it.clickable || it.editable) && (it.text.isNotBlank() || it.contentDesc.isNotBlank() || it.hintText.isNotBlank())
        }
        return richInteractive < 4
    }

    /**
     * SMART vision policy:
     * - TEXT_ONLY -> never attach image
     * - ALWAYS -> attach image whenever available
     * - SMART -> attach image only if UI tree is sparse (< 4 labeled interactive nodes), opaque WebView/Canvas, or agent is stuck
     */
    fun shouldAttachVision(
        snapshot: ScreenSnapshot,
        mode: VisionMode,
        isStuck: Boolean
    ): Boolean {
        if (snapshot.screenshotBase64.isNullOrBlank() || snapshot.isBlackScreen) return false
        return when (mode) {
            VisionMode.TEXT_ONLY -> false
            VisionMode.ALWAYS -> true
            VisionMode.SMART -> needsVisionForTree(snapshot, isStuck)
        }
    }

    fun buildUserPrompt(
        goal: String,
        snapshot: ScreenSnapshot,
        history: List<StepRecord>,
        stepIndex: Int,
        maxSteps: Int,
        stuckHint: String?,
        includeVision: Boolean
    ): String = buildString {
        appendLine("【任务目标】${SafetyGuard.redactSensitiveText(goal)}")
        appendLine("【进度】第 $stepIndex / $maxSteps 步")
        appendLine("【当前应用】${snapshot.packageName}${if (snapshot.activityName.isNotBlank()) " (${snapshot.activityName})" else ""}")
        appendLine("【屏幕尺寸】${snapshot.width}x${snapshot.height} | 视觉截图：${if (includeVision) "已附带 SoM 编号截图" else "本次为省流纯文本模式"}")

        if (history.isNotEmpty()) {
            appendLine("\n【最近操作记录】")
            history.takeLast(5).forEach { rec ->
                val safeSummary = SafetyGuard.redactSensitiveText(rec.actionSummary)
                val safeOutcome = SafetyGuard.redactSensitiveText(rec.outcome)
                appendLine("- 第${rec.stepIndex}步：$safeSummary -> $safeOutcome")
            }
        }

        if (!stuckHint.isNullOrBlank()) {
            appendLine("\n【纠偏提示】${SafetyGuard.redactSensitiveText(stuckHint)}")
        }

        appendLine("\n【当前可交互控件列表（最多展示 55 个）】")
        if (snapshot.elements.isEmpty()) {
            appendLine("(未抓取到文字控件，请结合截图或尝试 scroll/back/open_app)")
        } else {
            snapshot.elements.take(55).forEach { el ->
                val flags = buildList {
                    if (el.clickable) add("可点")
                    if (el.editable) add("可输入")
                    if (el.scrollable) add("可滚动")
                    if (el.checked) add("已选")
                }.joinToString(",")
                // ALWAYS redact PII BEFORE truncating so a bank card/ID straddling char 48 never leaks half-digits!
                val redacted = SafetyGuard.redactSensitiveText(el.label.replace("\n", " "))
                val label = ActionParser.takeCodePoints(redacted, 48)
                appendLine("[${el.id}] ${el.shortType()} \"$label\" ($flags) 中心(${el.bounds.centerX},${el.bounds.centerY})")
            }
        }

        append("\n请输出下一步的单一 JSON 动作：")
    }
}
