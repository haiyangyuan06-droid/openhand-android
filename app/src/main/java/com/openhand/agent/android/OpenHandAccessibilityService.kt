package com.openhand.agent.android

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.os.Build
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
import com.openhand.agent.core.VerifiedInput
import com.openhand.agent.core.InputTargetEvidence
import com.openhand.agent.core.ExecutionOutcome
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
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
        val pkg = root?.packageName?.toString().orEmpty()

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
            hasOpaqueWebOrSurface = scan.hasOpaqueWebOrSurface,
            windowId = root?.windowId?.takeIf { it >= 0 }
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

            is AgentAction.InputText -> performInputText(action, snapshot)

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
                            hintText = hintText,
                            nativeUniqueId = nativeId(node)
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

    private fun nativeId(node: AccessibilityNodeInfo): String =
        if (Build.VERSION.SDK_INT >= 33) node.uniqueId.orEmpty() else ""

    private fun nodeEvidence(node: AccessibilityNodeInfo): InputTargetEvidence {
        val rect = Rect()
        node.getBoundsInScreen(rect)
        return InputTargetEvidence(
            node.packageName?.toString().orEmpty(), node.windowId.takeIf { it >= 0 },
            UiElement(id = 0, text = node.text?.toString().orEmpty(),
                contentDesc = node.contentDescription?.toString()?.trim().orEmpty(),
                resourceId = node.viewIdResourceName.orEmpty(), className = node.className?.toString().orEmpty(),
                bounds = Bounds(rect.left,rect.top,rect.right,rect.bottom),
                editable = node.isEditable, isPassword = node.isPassword,
                hintText = node.hintText?.toString()?.trim().orEmpty(), nativeUniqueId = nativeId(node)),
            focused = node.isFocused, visible = node.isVisibleToUser, enabled = node.isEnabled
        )
    }

    private fun sameRoot(root: AccessibilityNodeInfo?, snapshot: ScreenSnapshot): Boolean =
        root != null && snapshot.packageName.isNotBlank() && snapshot.windowId != null &&
            root.packageName?.toString() == snapshot.packageName && root.windowId == snapshot.windowId

    private fun uniqueTarget(root: AccessibilityNodeInfo, snapshot: ScreenSnapshot, target: UiElement): AccessibilityNodeInfo? {
        var visited = 0
        var incomplete = false
        val matches = mutableListOf<AccessibilityNodeInfo>()
        fun walk(node: AccessibilityNodeInfo, depth: Int) {
            if (++visited > MAX_SAFETY_SCAN_NODES || depth > 35) { incomplete = true; return }
            if (VerifiedInput.matches(snapshot.packageName,snapshot.windowId,target,nodeEvidence(node),false,target.text)) matches.add(node)
            if (incomplete || matches.size > 1) return
            for (i in 0 until node.childCount) {
                val child = node.getChild(i)
                if (child == null) { incomplete = true; return }
                walk(child, depth+1)
                if (incomplete || matches.size > 1) return
            }
        }
        walk(root,0)
        return if (!incomplete) matches.singleOrNull() else null
    }

    private suspend fun performInputText(
        action: AgentAction.InputText,
        snapshot: ScreenSnapshot
    ): ExecutionResult {
        val targetEl = snapshot.findElement(action.elementId)
            ?: return ExecutionResult(false,"输入动作缺少明确目标，未写入",ExecutionOutcome.INPUT_FAILED)
        val cfg = AgentRuntime.loadConfig(this)
        if (!targetEl.editable || targetEl.isPassword || snapshot.windowId == null ||
            SafetyGuard.inspectAction(action,snapshot,cfg.strictSafetyMode,cfg.protectWeChatCompletely).blocked) {
            return ExecutionResult(false,"输入目标不安全或不可确认，未写入",ExecutionOutcome.INPUT_FAILED)
        }
        // Read fresh root and actual focused node after every capture. No coordinate-only fallback
        // and no reuse of a node selected before a suspension.
        suspend fun focused(expectedText: String): AccessibilityNodeInfo? {
            val fresh = capture(includeScreenshot = false)
            if (fresh.packageName != snapshot.packageName || fresh.windowId != snapshot.windowId ||
                fresh.treeScanTruncated || SafetyGuard.inspectScreen(fresh,cfg.strictSafetyMode,cfg.protectWeChatCompletely).blocked) return null
            val root = rootInActiveWindow
            if (!sameRoot(root,snapshot)) return null
            val node = root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return null
            if (!node.refresh() || !VerifiedInput.matches(snapshot.packageName,snapshot.windowId,targetEl,nodeEvidence(node),true,expectedText)) return null
            if (!sameRoot(rootInActiveWindow,snapshot)) return null
            return node
        }
        return VerifiedInput.execute(
            text=action.text, submit=action.submit,
            focusTarget={
                val root = rootInActiveWindow
                if (!sameRoot(root,snapshot)) false else {
                    val target = uniqueTarget(root!!,snapshot,targetEl)
                    if (target == null || !target.refresh() || !sameRoot(rootInActiveWindow,snapshot) ||
                        !VerifiedInput.matches(snapshot.packageName,snapshot.windowId,targetEl,nodeEvidence(target),false,targetEl.text)) false
                    else if (target.isFocused) true
                    else if (target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)) { delay(180L); true }
                    else {
                        // Only after a unique, safe live target; gesture refusal is terminal.
                        val now = rootInActiveWindow
                        if (!sameRoot(now,snapshot) || uniqueTarget(now!!,snapshot,targetEl) == null) false
                        else if (!dispatchTap(targetEl.bounds.centerX,targetEl.bounds.centerY,false,humanize=false)) false
                        else { delay(220L); true }
                    }
                }
            },
            beforeWrite={ focused(targetEl.text) },
            write={ node, text ->
                val args=Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,text) }
                sameRoot(rootInActiveWindow,snapshot) && node.refresh() &&
                    VerifiedInput.matches(snapshot.packageName,snapshot.windowId,targetEl,nodeEvidence(node),true,targetEl.text) &&
                    node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT,args)
            },
            afterWrite={ delay(180L); focused(action.text) },
            beforeSubmit={ focused(action.text) },
            enter={ node -> sameRoot(rootInActiveWindow,snapshot) && node.refresh() &&
                VerifiedInput.matches(snapshot.packageName,snapshot.windowId,targetEl,nodeEvidence(node),true,action.text) &&
                node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id) }
        )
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
