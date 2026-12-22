package com.openhand.agent.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import androidx.core.app.NotificationCompat
import com.openhand.agent.R
import com.openhand.agent.core.AgentRunStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Draggable Floating HUD Overlay providing:
 * - Real-time step status across any foreground app
 * - One-tap Emergency STOP button
 * - One-tap RESUME button after user finishes CAPTCHA/password/payment manually
 */
class FloatingHudService : Service() {

    companion object {
        private const val CHANNEL_ID = "openhand_hud_channel"
        private const val NOTIF_ID = 1001

        @Volatile
        private var instance: FloatingHudService? = null

        private val mainHandler = Handler(Looper.getMainLooper())

        fun isRunning(): Boolean = instance != null

        fun setOverlayVisible(visible: Boolean) {
            val svc = instance ?: return
            mainHandler.post {
                svc.hudView?.visibility = if (visible) View.VISIBLE else View.INVISIBLE
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var windowManager: WindowManager? = null
    private var hudView: View? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        startForegroundNotification()

        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return
        }

        attachFloatingView()
        observeState()
    }

    override fun onDestroy() {
        instance = null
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
            "OpenHand 悬浮控制条",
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
            .setContentTitle("OpenHand 正在运行")
            .setContentText("可随时点击悬浮条上的「急停」中止自动操作")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentIntent(openAppIntent)
            .setOngoing(true)
            .build()

        startForeground(NOTIF_ID, notification)
    }

    private fun attachFloatingView() {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        windowManager = wm

        val view = LayoutInflater.from(this).inflate(R.layout.floating_hud, null)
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

        // Draggable pill support
        var initialX = 0
        var initialY = 0
        var touchX = 0f
        var touchY = 0f

        view.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    params.x = initialX + (event.rawX - touchX).toInt()
                    params.y = initialY + (event.rawY - touchY).toInt()
                    wm.updateViewLayout(view, params)
                    true
                }

                else -> false
            }
        }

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

    private fun observeState() {
        val statusText = hudView?.findViewById<TextView>(R.id.hud_status_text) ?: return
        val resumeBtn = hudView?.findViewById<Button>(R.id.hud_btn_resume) ?: return
        val stopBtn = hudView?.findViewById<Button>(R.id.hud_btn_stop) ?: return

        scope.launch {
            AgentRuntime.controller.state.collect { st ->
                statusText.text = when (st.status) {
                    AgentRunStatus.RUNNING -> "运行中 (${st.currentStep}/${st.maxSteps}) · ${st.statusMessage}"
                    AgentRunStatus.PAUSED_FOR_USER -> "⚠️ 待人工接管：${st.pauseReason ?: st.statusMessage}"
                    AgentRunStatus.COMPLETED -> "已完成 · ${st.statusMessage}"
                    AgentRunStatus.STOPPED -> "已停止 · ${st.statusMessage}"
                    AgentRunStatus.ERROR -> "出错 · ${st.statusMessage}"
                    AgentRunStatus.IDLE -> "OpenHand 就绪（拖动可移动）"
                }

                resumeBtn.visibility = if (st.status == AgentRunStatus.PAUSED_FOR_USER) View.VISIBLE else View.GONE
                stopBtn.isEnabled = st.status == AgentRunStatus.RUNNING || st.status == AgentRunStatus.PAUSED_FOR_USER
            }
        }
    }
}
