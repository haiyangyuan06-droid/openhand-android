package com.openhand.agent.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.graphics.PixelFormat
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import com.openhand.agent.R
import com.openhand.agent.core.AgentRunStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * Draggable Floating HUD Overlay (v1.0.4):
 * - Eliminates static Service reference (`StaticFieldLeak`) by communicating strictly through AgentRuntime StateFlows.
 * - Uses parent container during inflate (`InflateParams`) and calls `performClick()` on non-drag touch up (`ClickableViewAccessibility`).
 */
class FloatingHudService : Service() {

    companion object {
        private const val CHANNEL_ID = "openhand_hud_channel"
        private const val NOTIF_ID = 1001
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var windowManager: WindowManager? = null
    private var hudView: View? = null

    override fun onCreate() {
        super.onCreate()
        AgentRuntime.onHudRunningChanged(true)
        startForegroundNotification()

        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return
        }

        attachFloatingView()
        observeState()
    }

    override fun onDestroy() {
        AgentRuntime.onHudRunningChanged(false)
        scope.cancel()
        hudView?.let { v -> runCatching { windowManager?.removeView(v) } }
        hudView = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startForegroundNotification() {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.hud_channel_name),
            NotificationManager.IMPORTANCE_LOW
        )
        manager.createNotificationChannel(channel)

        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )

        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.hud_notif_title))
            .setContentText(getString(R.string.hud_notif_text))
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentIntent(openAppIntent)
            .setOngoing(true)
            .build()

        startForeground(NOTIF_ID, notification)
    }

    private fun attachFloatingView() {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        windowManager = wm

        val rootContainer = FrameLayout(this)
        val view = LayoutInflater.from(this).inflate(R.layout.floating_hud, rootContainer, false)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 24
            y = 160
        }

        view.setOnTouchListener(HudDragTouchListener(wm, view, params))

        view.findViewById<Button>(R.id.hud_btn_stop).setOnClickListener {
            AgentRuntime.controller.emergencyStop()
        }

        view.findViewById<Button>(R.id.hud_btn_resume).setOnClickListener {
            AgentRuntime.controller.resumeAfterUser()
        }

        view.findViewById<Button>(R.id.hud_btn_close).setOnClickListener {
            AgentRuntime.controller.emergencyStop()
            stopSelf()
        }

        wm.addView(view, params)
        hudView = view
    }

    private class HudDragTouchListener(
        private val wm: WindowManager,
        private val target: View,
        private val params: WindowManager.LayoutParams
    ) : View.OnTouchListener {
        private var initialX = 0
        private var initialY = 0
        private var touchX = 0f
        private var touchY = 0f
        private var dragged = false

        override fun onTouch(v: View, event: MotionEvent): Boolean {
            return when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    dragged = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchX).toInt()
                    val dy = (event.rawY - touchY).toInt()
                    if (abs(dx) > 6 || abs(dy) > 6) dragged = true
                    params.x = initialX + dx
                    params.y = initialY + dy
                    wm.updateViewLayout(target, params)
                    true
                }

                MotionEvent.ACTION_UP -> {
                    if (!dragged) v.performClick()
                    true
                }

                else -> false
            }
        }
    }

    private fun observeState() {
        val statusText = hudView?.findViewById<TextView>(R.id.hud_status_text) ?: return
        val resumeBtn = hudView?.findViewById<Button>(R.id.hud_btn_resume) ?: return
        val stopBtn = hudView?.findViewById<Button>(R.id.hud_btn_stop) ?: return

        scope.launch {
            AgentRuntime.hudVisible.collect { visible ->
                hudView?.visibility = if (visible) View.VISIBLE else View.INVISIBLE
            }
        }

        scope.launch {
            AgentRuntime.controller.state.collect { st ->
                statusText.text = when (st.status) {
                    AgentRunStatus.RUNNING -> getString(R.string.hud_running_fmt, st.currentStep, st.maxSteps, st.statusMessage)
                    AgentRunStatus.PAUSED_FOR_USER -> getString(R.string.hud_paused_fmt, st.pauseReason ?: st.statusMessage)
                    AgentRunStatus.COMPLETED -> getString(R.string.hud_completed_fmt, st.statusMessage)
                    AgentRunStatus.STOPPED -> getString(R.string.hud_stopped_fmt, st.statusMessage)
                    AgentRunStatus.ERROR -> getString(R.string.hud_error_fmt, st.statusMessage)
                    AgentRunStatus.IDLE -> getString(R.string.hud_ready_drag)
                }

                resumeBtn.visibility = if (st.status == AgentRunStatus.PAUSED_FOR_USER) View.VISIBLE else View.GONE
                stopBtn.isEnabled = st.status == AgentRunStatus.RUNNING || st.status == AgentRunStatus.PAUSED_FOR_USER
            }
        }
    }
}
