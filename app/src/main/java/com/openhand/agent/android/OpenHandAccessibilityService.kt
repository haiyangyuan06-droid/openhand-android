package com.openhand.agent.android

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.util.DisplayMetrics
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.openhand.agent.core.ActionExecutor
import com.openhand.agent.core.AgentAction
import com.openhand.agent.core.Bounds
import com.openhand.agent.core.ExecutionResult
import com.openhand.agent.core.SafetyCategory
import com.openhand.agent.core.SafetyGuard
import com.openhand.agent.core.ScreenCapturer
import com.openhand.agent.core.ScreenSnapshot
import com.openhand.agent.core.ScrollDirection
import com.openhand.agent.core.UiElement
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs
import kotlin.random.Random

/**
 * Root-free Android AccessibilityService acting as both Eyes and Hands of OpenHand (v1.0.4).
 *
 * Hardening:
 * - Reads `node.hintText` into UiElement & full-tree SafetyGuard scanning.
 * - Preserves `currentActivity` across transient Dialog/Popup/IME/Toast/Snackbar windows.
 * - Strict `performInputText`: requires explicit target elementId, locates live node matching target,
 *   checks tap/focus success, re-verifies package & non-password state before ACTION_SET_TEXT & ACTION_IME_ENTER.
 * - Passes resolved launcher label into secondary `isProtectedAppLaunch` check.
 * - Uses leak-free `AgentRuntime.setHudOverlayVisible(...)` StateFlow instead of static Service reference.
 */
class OpenHandAccessibilityService : AccessibilityService(), ScreenCapturer, ActionExecutor {

    companion object {
        @Volatile
        var instance: OpenHandAccessibilityService? = null
            private set

        fun isConnected(): Boolean = instance != null

        private const val MAX_PROMPT_ELEMENTS = 60
        private const val MAX_SAFETY_SCAN_NODES = 400
    }

    @Volatile
    private var currentPackage: String = ""

    @Volatile
    private var currentActivity: String = ""

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        AgentRuntime.onServiceStatusChanged(true)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        AgentRuntime.onServiceStatusChanged(false)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        AgentRuntime.onServiceStatusChanged(false)
        super.onDestroy()
    }

    private fun isTransientOverlayOrWidgetClass(cls: String): Boolean {
        return cls.startsWith("android.widget.") ||
            cls.startsWith("android.view.") ||
            cls.startsWith("android.inputmethodservice.") ||
            cls == "android.app.Dialog" ||
            cls == "android.app.AlertDialog" ||
            cls == "androidx.appcompat.app.AlertDialog" ||
            cls.endsWith("Dialog") ||
            cls.contains("Popup") ||
            cls.contains("Toast") ||
            cls.contains("Snackbar") ||
            cls.startsWith("com.google.android.material.bottomsheet.")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val pkg = event.packageName?.toString().orEmpty()
            val cls = event.className?.toString().orEmpty()
            if (pkg.isNotBlank() && pkg != packageName) {
                if (pkg != currentPackage) {
                    currentPackage = pkg
                    currentActivity = ""
                }
                if (cls.isNotBlank() && !isTransientOverlayOrWidgetClass(cls)) {
                    currentActivity = cls
                }
            }
        }
    }

    override fun onInterrupt() {
        AgentRuntime.controller.emergencyStop()
    }

    private class TreeScanContext {
        val elements = mutableListOf<UiElement>()
        val seenKeys = HashSet<String>()
        val sensitiveSignals = mutableListOf<String>()
        val sensitiveBounds = mutableListOf<com.openhand.agent.core.SensitiveRegion>()
        val piiBounds = mutableListOf<Bounds>()
        val keypadDigits = HashSet<Char>()
        var hasSecurityKeypadCue = false
        var hasOpaqueWebOrSurface = false
        var truncated = false
        var visitedNodes = 0
    }

    override suspend fun capture(includeScreenshot: Boolean): ScreenSnapshot {
        val (screenW, screenH) = getScreenSize()
        val root = rootInActiveWindow
        val pkg = root?.packageName?.toString()?.takeIf { it.isNotBlank() } ?: currentPackage

        val scan = TreeScanContext()
        if (root != null) {
            scanTree(root, scan, screenW, screenH, depth = 0)
        }

        var screenshotB64: String? = null
        var isFullBlack = false
        var isPartialBlack = false
        var captureFailed = false

        if (includeScreenshot) {
            AgentRuntime.setHudOverlayVisible(false)
            delay(80L)
            try {
                val bmp = captureRawBitmap()
                if (bmp == null) {
                    captureFailed = true
                } else {
                    val blackout = SomAnnotator.detectSecureBlackout(bmp)
                    isFullBlack = blackout.isFullBlack
                    isPartialBlack = blackout.isPartialBlack
                    if (!isFullBlack && !isPartialBlack) {
                        screenshotB64 = SomAnnotator.annotateAndCompress(
                            source = bmp,
                            elements = scan.elements,
                            extraPiiBounds = scan.piiBounds
                        )
                    }
                    bmp.recycle()
                }
            } finally {
                AgentRuntime.setHudOverlayVisible(true)
            }
        }

        val fullTreeKeypad = !SafetyGuard.isNonSecurityKeypadPackage(pkg) &&
            scan.keypadDigits.size >= 8 &&
            scan.hasSecurityKeypadCue

        return ScreenSnapshot(
            packageName = pkg,
            activityName = currentActivity,
            width = screenW,
            height = screenH,
            elements = scan.elements,
            screenshotBase64 = screenshotB64,
            isBlackScreen = isFullBlack,
            isPartialBlackScreen = isPartialBlack,
            screenshotCaptureFailed = captureFailed,
            fullTreeSensitiveSignals = scan.sensitiveSignals.distinct(),
            fullTreeSensitiveBounds = scan.sensitiveBounds,
            fullTreeHasCustomKeypad = fullTreeKeypad,
            treeScanTruncated = scan.truncated,
            hasOpaqueWebOrSurface = scan.hasOpaqueWebOrSurface
        )
    }

    override suspend fun execute(action: AgentAction, snapshot: ScreenSnapshot): ExecutionResult {
        val config = AgentRuntime.loadConfig(this)
        val humanize = config.humanizeGestures

        return when (action) {
            is AgentAction.Click -> {
                val x = action.x ?: snapshot.findElement(action.elementId)?.bounds?.centerX
                val y = action.y ?: snapshot.findElement(action.elementId)?.bounds?.centerY
                if (x == null || y == null) {
                    ExecutionResult(false, "找不到点击坐标")
                } else {
                    val ok = dispatchTap(x, y, longPress = false, humanize = humanize)
                    ExecutionResult(ok, if (ok) "已点击 ($x,$y)" else "手势分发失败")
                }
            }

            is AgentAction.LongPress -> {
                val x = action.x ?: snapshot.findElement(action.elementId)?.bounds?.centerX
                val y = action.y ?: snapshot.findElement(action.elementId)?.bounds?.centerY
                if (x == null || y == null) {
                    ExecutionResult(false, "找不到长按坐标")
                } else {
                    val ok = dispatchTap(x, y, longPress = true, humanize = humanize)
                    ExecutionResult(ok, if (ok) "已长按 ($x,$y)" else "长按手势失败")
                }
            }

            is AgentAction.InputText -> performInputText(action, snapshot, humanize)

            is AgentAction.Scroll -> {
                val ok = dispatchScroll(action.direction, snapshot.width, snapshot.height, humanize)
                ExecutionResult(ok, if (ok) "已向 ${action.direction.name} 滑动" else "滑动失败")
            }

            is AgentAction.Back -> {
                val ok = performGlobalAction(GLOBAL_ACTION_BACK)
                ExecutionResult(ok, if (ok) "已执行系统返回" else "返回失败")
            }

            is AgentAction.Home -> {
                val ok = performGlobalAction(GLOBAL_ACTION_HOME)
                ExecutionResult(ok, if (ok) "已回到桌面" else "回桌面失败")
            }

            is AgentAction.OpenApp -> launchApp(action.packageName, action.appName)

            is AgentAction.Wait -> ExecutionResult(true, "已等待 ${action.durationMs}ms")

            is AgentAction.AskUser -> ExecutionResult(true, "已转人工处理")

            is AgentAction.Done -> ExecutionResult(true, action.summary)
        }
    }

    private fun scanTree(
        node: AccessibilityNodeInfo,
        ctx: TreeScanContext,
        screenW: Int,
        screenH: Int,
        depth: Int
    ) {
        if (depth > 35 || ctx.visitedNodes >= MAX_SAFETY_SCAN_NODES) {
            ctx.truncated = true
            return
        }
        if (!node.isVisibleToUser) return
        ctx.visitedNodes++

        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        val hintText = node.hintText?.toString()?.trim().orEmpty()
        val resId = node.viewIdResourceName.orEmpty()
        val cls = node.className?.toString().orEmpty()
        val isPassword = node.isPassword
        val clickable = node.isClickable
        val editable = node.isEditable

        val rect = Rect()
        node.getBoundsInScreen(rect)
        val bounds = Bounds(
            rect.left.coerceIn(0, screenW),
            rect.top.coerceIn(0, screenH),
            rect.right.coerceIn(0, screenW),
            rect.bottom.coerceIn(0, screenH)
        )

        val clsLow = cls.lowercase()
        if (clsLow.contains("webview") || clsLow.contains("surfaceview") || clsLow.contains("flutterview")) {
            ctx.hasOpaqueWebOrSurface = true
        }

        if (clickable && text.length == 1 && text[0] in '0'..'9') {
            ctx.keypadDigits.add(text[0])
        }
        val probe = "$text $desc $hintText ${resId.substringAfterLast('/')} ${cls.substringAfterLast('.')}".lowercase()
        if (!ctx.hasSecurityKeypadCue && probe.isNotBlank()) {
            if (SafetyGuard.SECURITY_KEYPAD_CUES.any { SafetyGuard.matchesKeyword(probe, it) }) {
                ctx.hasSecurityKeypadCue = true
            }
        }

        if (bounds.isValid && (isPassword || SafetyGuard.containsSensitivePii(text) || SafetyGuard.containsSensitivePii(desc))) {
            ctx.piiBounds.add(bounds)
        }

        val hits = SafetyGuard.classifyNodeSignals(
            text = text,
            contentDesc = desc,
            hintText = hintText,
            resourceId = resId,
            className = cls,
            editable = editable,
            isPassword = isPassword
        )
        for ((cat, sig) in hits) {
            ctx.sensitiveSignals.add(sig)
            if (bounds.isValid) {
                ctx.sensitiveBounds.add(
                    com.openhand.agent.core.SensitiveRegion(
                        label = text.ifBlank { desc.ifBlank { hintText.ifBlank { sig } } },
                        category = cat,
                        bounds = bounds
                    )
                )
            }
        }

        if (ctx.elements.size < MAX_PROMPT_ELEMENTS) {
            val scrollable = node.isScrollable
            val isMeaningful = bounds.isValid &&
                bounds.width >= 10 &&
                bounds.height >= 10 &&
                (clickable || editable || isPassword || text.isNotBlank() || desc.isNotBlank() || hintText.isNotBlank())

            if (isMeaningful) {
                val dedupKey = "${bounds.left / 8},${bounds.top / 8},${bounds.right / 8},${bounds.bottom / 8}|$text|$desc|$hintText|$isPassword"
                if (ctx.seenKeys.add(dedupKey)) {
                    ctx.elements.add(
                        UiElement(
                            id = ctx.elements.size + 1,
                            text = text,
                            contentDesc = desc,
                            resourceId = resId,
                            className = cls,
                            bounds = bounds,
                            clickable = clickable,
                            editable = editable,
                            scrollable = scrollable,
                            isPassword = isPassword,
                            checked = node.isChecked,
                            hintText = hintText
                        )
                    )
                }
            }
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            scanTree(child, ctx, screenW, screenH, depth + 1)
        }
    }

    private suspend fun captureRawBitmap(): Bitmap? {
        val deferred = CompletableDeferred<Bitmap?>()
        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        val hw = Bitmap.wrapHardwareBuffer(screenshot.hardwareBuffer, screenshot.colorSpace)
                        val soft = hw?.copy(Bitmap.Config.ARGB_8888, false)
                        hw?.recycle()
                        screenshot.hardwareBuffer.close()
                        deferred.complete(soft)
                    }

                    override fun onFailure(errorCode: Int) {
                        deferred.complete(null)
                    }
                }
            )
        } catch (_: Exception) {
            deferred.complete(null)
        }
        return withTimeoutOrNull(3500L) { deferred.await() }
    }

    private suspend fun dispatchTap(
        x: Int,
        y: Int,
        longPress: Boolean,
        humanize: Boolean
    ): Boolean {
        val jitterX = if (humanize) Random.nextInt(-4, 5) else 0
        val jitterY = if (humanize) Random.nextInt(-4, 5) else 0
        val fx = (x + jitterX).coerceAtLeast(1).toFloat()
        val fy = (y + jitterY).coerceAtLeast(1).toFloat()
        val duration = when {
            longPress -> 650L
            humanize -> Random.nextLong(75L, 130L)
            else -> 60L
        }

        val path = Path().apply { moveTo(fx, fy) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, duration)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGestureSuspend(gesture)
    }

    private suspend fun dispatchScroll(
        direction: ScrollDirection,
        width: Int,
        height: Int,
        humanize: Boolean
    ): Boolean {
        val cx = width * 0.5f + if (humanize) Random.nextInt(-18, 19) else 0
        val cy = height * 0.5f + if (humanize) Random.nextInt(-18, 19) else 0

        val (startX, startY, endX, endY) = when (direction) {
            ScrollDirection.DOWN -> listOf(cx, height * 0.76f, cx, height * 0.26f)
            ScrollDirection.UP -> listOf(cx, height * 0.28f, cx, height * 0.78f)
            ScrollDirection.LEFT -> listOf(width * 0.80f, cy, width * 0.20f, cy)
            ScrollDirection.RIGHT -> listOf(width * 0.20f, cy, width * 0.80f, cy)
        }

        val path = Path().apply {
            moveTo(startX, startY)
            lineTo(endX, endY)
        }
        val duration = if (humanize) Random.nextLong(320L, 460L) else 300L
        val stroke = GestureDescription.StrokeDescription(path, 0L, duration)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGestureSuspend(gesture)
    }

    private suspend fun dispatchGestureSuspend(gesture: GestureDescription): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        val dispatched = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    deferred.complete(true)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    deferred.complete(false)
                }
            },
            null
        )
        if (!dispatched) return false
        return withTimeoutOrNull(2500L) { deferred.await() } ?: false
    }

    private fun findMatchingLiveEditable(
        node: AccessibilityNodeInfo,
        target: UiElement,
        depth: Int = 0
    ): AccessibilityNodeInfo? {
        if (depth > 35 || !node.isVisibleToUser) return null
        if (node.isEditable && !node.isPassword) {
            val r = Rect()
            node.getBoundsInScreen(r)
            val idMatch = target.resourceId.isNotBlank() && node.viewIdResourceName == target.resourceId
            val dist = abs(r.centerX() - target.bounds.centerX) + abs(r.centerY() - target.bounds.centerY)
            val hintMatch = target.hintText.isNotBlank() && node.hintText?.toString()?.trim() == target.hintText.trim()
            if ((idMatch && dist <= 48) || (hintMatch && dist <= 48) || dist <= 24) {
                return node
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val hit = findMatchingLiveEditable(child, target, depth + 1)
            if (hit != null) return hit
        }
        return null
    }

    private fun isLiveNodeSafeForInput(node: AccessibilityNodeInfo): Boolean {
        if (node.isPassword || !node.isEditable) return false
        val signals = SafetyGuard.classifyNodeSignals(
            text = node.text?.toString().orEmpty(),
            contentDesc = node.contentDescription?.toString().orEmpty(),
            hintText = node.hintText?.toString().orEmpty(),
            resourceId = node.viewIdResourceName.orEmpty(),
            className = node.className?.toString().orEmpty(),
            editable = true,
            isPassword = node.isPassword
        )
        return signals.none { it.first == SafetyCategory.PASSWORD_FIELD }
    }

    private suspend fun performInputText(
        action: AgentAction.InputText,
        snapshot: ScreenSnapshot,
        humanize: Boolean
    ): ExecutionResult {
        val targetId = action.elementId
            ?: return ExecutionResult(false, "安全中止：输入动作缺少明确目标控件编号")
        val targetEl = snapshot.findElement(targetId)
            ?: return ExecutionResult(false, "安全中止：目标控件 [#$targetId] 不存在")
        if (targetEl.isPassword) {
            return ExecutionResult(false, "安全中止：拒绝向密码框写入文本")
        }
        val stage2 = SafetyGuard.inspectAction(action, snapshot)
        if (stage2.blocked) {
            return ExecutionResult(false, stage2.reason)
        }

        val rootBefore = rootInActiveWindow
            ?: return ExecutionResult(false, "无法读取当前窗口，已中止输入")
        val beforePkg = rootBefore.packageName?.toString().orEmpty()
        if (snapshot.packageName.isNotBlank() && beforePkg.isNotBlank() && beforePkg != snapshot.packageName) {
            return ExecutionResult(false, "安全中止：输入前前台应用已切换（${snapshot.packageName} -> $beforePkg）")
        }

        val liveTarget = findMatchingLiveEditable(rootBefore, targetEl)
            ?: return ExecutionResult(false, "安全中止：实时界面中未找到与 [#$targetId] 一致的可编辑输入框")
        if (!isLiveNodeSafeForInput(liveTarget)) {
            return ExecutionResult(false, "安全中止：实时目标控件已变为密码/敏感输入框")
        }

        // Focus/tap target AND verify focus succeeded before calling ACTION_SET_TEXT
        val focusedDirectly = liveTarget.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        if (!focusedDirectly) {
            val tapped = dispatchTap(targetEl.bounds.centerX, targetEl.bounds.centerY, longPress = false, humanize = humanize)
            if (!tapped) {
                return ExecutionResult(false, "安全中止：无法聚焦目标输入框，已拒绝盲输")
            }
            delay(220L)
        }

        val rootWrite = rootInActiveWindow
            ?: return ExecutionResult(false, "聚焦后窗口失联，已中止输入")
        val writePkg = rootWrite.packageName?.toString().orEmpty()
        if (snapshot.packageName.isNotBlank() && writePkg.isNotBlank() && writePkg != snapshot.packageName) {
            return ExecutionResult(false, "安全中止：聚焦后前台应用突变（${snapshot.packageName} -> $writePkg）")
        }
        val writeNode = findMatchingLiveEditable(rootWrite, targetEl)
            ?: return ExecutionResult(false, "安全中止：聚焦后目标输入框失联，拒绝写入其他控件")
        if (!isLiveNodeSafeForInput(writeNode)) {
            return ExecutionResult(false, "安全中止：写入前检测到密码/敏感字段")
        }

        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, action.text)
        }
        val setOk = writeNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (!setOk) {
            return ExecutionResult(false, "目标控件拒绝写入文本，已中止")
        }

        if (action.submit) {
            delay(180L)
            val freshSnap = capture(includeScreenshot = false)
            if (snapshot.packageName.isNotBlank() && freshSnap.packageName.isNotBlank() && freshSnap.packageName != snapshot.packageName) {
                return ExecutionResult(false, "已写入但提交前前台应用变化，已取消自动提交")
            }
            val cfg = AgentRuntime.loadConfig(this)
            val freshSafety = SafetyGuard.inspectScreen(freshSnap, cfg.strictSafetyMode, cfg.protectWeChatCompletely)
            if (freshSafety.blocked) {
                return ExecutionResult(false, "已写入但提交前触发安全拦截（${freshSafety.category.name}），已取消自动提交")
            }
            val submitRoot = rootInActiveWindow
                ?: return ExecutionResult(false, "已写入但提交前窗口失联，已取消自动提交")
            val submitNode = findMatchingLiveEditable(submitRoot, targetEl)
                ?: return ExecutionResult(false, "已写入但提交前目标输入框失联，已取消自动提交")
            if (!isLiveNodeSafeForInput(submitNode)) {
                return ExecutionResult(false, "已写入但提交前检测到敏感字段，已取消自动提交")
            }
            submitNode.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        }

        return ExecutionResult(true, "已输入「${SafetyGuard.redactSensitiveText(action.text)}」")
    }

    private fun launchApp(pkgHint: String, appNameHint: String): ExecutionResult {
        val cfg = AgentRuntime.loadConfig(this)
        val preVerdict = SafetyGuard.isProtectedAppLaunch(pkgHint, appNameHint, cfg.protectWeChatCompletely)
        if (preVerdict.blocked) {
            return ExecutionResult(false, preVerdict.reason)
        }

        val pm = packageManager
        var resolvedPkg = pkgHint.takeIf { it.isNotBlank() && pm.getLaunchIntentForPackage(it) != null }
        var resolvedLabel = appNameHint

        if (resolvedPkg == null && appNameHint.isNotBlank()) {
            val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val apps = pm.queryIntentActivities(mainIntent, PackageManager.MATCH_ALL)
            val targetLower = appNameHint.trim().lowercase()
            val match = apps.firstOrNull { info ->
                val label = info.loadLabel(pm).toString()
                val labelLow = label.lowercase()
                labelLow == targetLower || labelLow.contains(targetLower) || info.activityInfo.packageName.lowercase().contains(targetLower)
            }
            resolvedPkg = match?.activityInfo?.packageName
            if (match != null) {
                resolvedLabel = match.loadLabel(pm).toString()
            }
        } else if (resolvedPkg != null) {
            runCatching {
                val appInfo = pm.getApplicationInfo(resolvedPkg, 0)
                resolvedLabel = pm.getApplicationLabel(appInfo).toString()
            }
        }

        if (resolvedPkg == null) {
            return ExecutionResult(false, "未找到应用「${appNameHint.ifBlank { pkgHint }}」")
        }

        val resolvedVerdict = SafetyGuard.isProtectedAppLaunch(resolvedPkg, resolvedLabel, cfg.protectWeChatCompletely)
        if (resolvedVerdict.blocked) {
            return ExecutionResult(false, resolvedVerdict.reason)
        }

        val launch = pm.getLaunchIntentForPackage(resolvedPkg)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } ?: return ExecutionResult(false, "无法启动应用 $resolvedPkg")

        startActivity(launch)
        return ExecutionResult(true, "已启动应用 $resolvedPkg")
    }

    private fun getScreenSize(): Pair<Int, Int> {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val bounds = wm.currentWindowMetrics.bounds
        return if (bounds.width() > 0 && bounds.height() > 0) {
            bounds.width() to bounds.height()
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            dm.widthPixels to dm.heightPixels
        }
    }
}
