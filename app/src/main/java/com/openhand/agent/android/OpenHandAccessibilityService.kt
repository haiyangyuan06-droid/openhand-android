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
import com.openhand.agent.core.ScreenCapturer
import com.openhand.agent.core.ScreenSnapshot
import com.openhand.agent.core.ScrollDirection
import com.openhand.agent.core.UiElement
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.random.Random

/**
 * Root-free Android AccessibilityService acting as both the Eyes (UI tree + API 30 screenshot)
 * and Hands (humanized gestures + text injection + global navigation) of OpenHand.
 */
class OpenHandAccessibilityService : AccessibilityService(), ScreenCapturer, ActionExecutor {

    companion object {
        @Volatile
        var instance: OpenHandAccessibilityService? = null
            private set

        fun isConnected(): Boolean = instance != null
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

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val pkg = event.packageName?.toString().orEmpty()
            val cls = event.className?.toString().orEmpty()
            if (pkg.isNotBlank() && pkg != packageName) {
                currentPackage = pkg
                if (cls.isNotBlank()) currentActivity = cls
            }
        }
    }

    override fun onInterrupt() {
        AgentRuntime.controller.emergencyStop()
    }

    override suspend fun capture(includeScreenshot: Boolean): ScreenSnapshot {
        val (screenW, screenH) = getScreenSize()
        val root = rootInActiveWindow
        val pkg = root?.packageName?.toString()?.takeIf { it.isNotBlank() } ?: currentPackage

        val elements = mutableListOf<UiElement>()
        if (root != null) {
            val seenKeys = HashSet<String>()
            collectNodes(root, elements, seenKeys, screenW, screenH)
        }

        var screenshotB64: String? = null
        var isBlack = false

        if (includeScreenshot) {
            // Briefly hide our own floating HUD so it does not cover target UI
            FloatingHudService.setOverlayVisible(false)
            delay(80L)
            try {
                val bmp = captureRawBitmap()
                if (bmp != null) {
                    isBlack = SomAnnotator.isMostlyBlack(bmp)
                    if (!isBlack) {
                        screenshotB64 = SomAnnotator.annotateAndCompress(bmp, elements)
                    }
                    bmp.recycle()
                }
            } finally {
                FloatingHudService.setOverlayVisible(true)
            }
        }

        return ScreenSnapshot(
            packageName = pkg,
            activityName = currentActivity,
            width = screenW,
            height = screenH,
            elements = elements,
            screenshotBase64 = screenshotB64,
            isBlackScreen = isBlack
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

            is AgentAction.InputText -> {
                val ok = performInputText(action, snapshot, humanize)
                ExecutionResult(ok, if (ok) "已输入「${action.text}」" else "未能定位输入框，输入失败")
            }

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

    private fun collectNodes(
        node: AccessibilityNodeInfo,
        out: MutableList<UiElement>,
        seenKeys: MutableSet<String>,
        screenW: Int,
        screenH: Int,
        depth: Int = 0
    ) {
        if (depth > 28 || out.size >= 60) return
        if (!node.isVisibleToUser) return

        val rect = Rect()
        node.getBoundsInScreen(rect)
        val clampedLeft = rect.left.coerceIn(0, screenW)
        val clampedTop = rect.top.coerceIn(0, screenH)
        val clampedRight = rect.right.coerceIn(0, screenW)
        val clampedBottom = rect.bottom.coerceIn(0, screenH)
        val bounds = Bounds(clampedLeft, clampedTop, clampedRight, clampedBottom)

        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        val resId = node.viewIdResourceName.orEmpty()
        val cls = node.className?.toString().orEmpty()
        val clickable = node.isClickable
        val editable = node.isEditable
        val scrollable = node.isScrollable
        val isPassword = node.isPassword

        val isMeaningful = bounds.isValid &&
            bounds.width >= 10 &&
            bounds.height >= 10 &&
            (clickable || editable || isPassword || text.isNotBlank() || desc.isNotBlank())

        if (isMeaningful) {
            val dedupKey = "${bounds.left / 8},${bounds.top / 8},${bounds.right / 8},${bounds.bottom / 8}|$text|$desc|$isPassword"
            if (seenKeys.add(dedupKey)) {
                out.add(
                    UiElement(
                        id = out.size + 1,
                        text = text,
                        contentDesc = desc,
                        resourceId = resId,
                        className = cls,
                        bounds = bounds,
                        clickable = clickable,
                        editable = editable,
                        scrollable = scrollable,
                        isPassword = isPassword,
                        checked = node.isChecked
                    )
                )
            }
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectNodes(child, out, seenKeys, screenW, screenH, depth + 1)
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

    private suspend fun performInputText(
        action: AgentAction.InputText,
        snapshot: ScreenSnapshot,
        humanize: Boolean
    ): Boolean {
        val targetEl = snapshot.findElement(action.elementId)
            ?: snapshot.elements.firstOrNull { it.editable && !it.isPassword }

        if (targetEl != null) {
            // Tap to ensure focus first
            dispatchTap(targetEl.bounds.centerX, targetEl.bounds.centerY, longPress = false, humanize = humanize)
            delay(250L)
        }

        val root = rootInActiveWindow ?: return false
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: findFirstEditable(root)
            ?: return false

        if (focused.isPassword) return false

        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, action.text)
        }
        val setOk = focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)

        if (setOk && action.submit) {
            delay(180L)
            focused.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        }
        return setOk
    }

    private fun findFirstEditable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isEditable && !node.isPassword && node.isVisibleToUser) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findFirstEditable(child)
            if (found != null) return found
        }
        return null
    }

    private fun launchApp(pkgHint: String, appNameHint: String): ExecutionResult {
        val pm = packageManager
        var resolvedPkg = pkgHint.takeIf { it.isNotBlank() && pm.getLaunchIntentForPackage(it) != null }

        if (resolvedPkg == null && appNameHint.isNotBlank()) {
            val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val apps = pm.queryIntentActivities(mainIntent, PackageManager.MATCH_ALL)
            val targetLower = appNameHint.trim().lowercase()
            val match = apps.firstOrNull { info ->
                val label = info.loadLabel(pm).toString().lowercase()
                label == targetLower || label.contains(targetLower) || info.activityInfo.packageName.lowercase().contains(targetLower)
            }
            resolvedPkg = match?.activityInfo?.packageName
        }

        if (resolvedPkg == null) {
            return ExecutionResult(false, "未找到应用「${appNameHint.ifBlank { pkgHint }}」")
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
