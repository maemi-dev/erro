package com.madclip.app

import android.app.Service
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

class FloatingBubbleService : Service() {
    private lateinit var windowManager: WindowManager
    private lateinit var bubbleView: ImageView

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel(this)
        ServiceCompat.startForeground(this, NOTIF_ID_BUBBLE, 
            NotificationCompat.Builder(this, CHANNEL_ID).setContentTitle("MadClip Bubble").setSmallIcon(R.drawable.ic_stat_madclip).build(),
            android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        )
        showBubble()
    }

    private fun showBubble() {
        if (!Settings.canDrawOverlays(this)) return
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        bubbleView = ImageView(this).apply {
            setBackgroundColor(Color.parseColor("#9D00FF"))
            val params = WindowManager.LayoutParams(
                150, 150, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT
            ).apply { gravity = Gravity.TOP or Gravity.START; x = 100; y = 100 }
            setOnTouchListener(object : View.OnTouchListener {
                var initialX = 0; var initialY = 0; var initialTouchX = 0f; var initialTouchY = 0f; var isClick = false
                override fun onTouch(v: View, event: MotionEvent): Boolean {
                    when (event.action) {
                        MotionEvent.ACTION_DOWN -> {
                            initialX = params.x; initialY = params.y
                            initialTouchX = event.rawX; initialTouchY = event.rawY
                            isClick = true
                        }
                        MotionEvent.ACTION_MOVE -> {
                            if (Math.abs(event.rawX - initialTouchX) > 10 || Math.abs(event.rawY - initialTouchY) > 10) isClick = false
                            params.x = initialX + (event.rawX - initialTouchX).toInt()
                            params.y = initialY + (event.rawY - initialTouchY).toInt()
                            windowManager.updateViewLayout(this@apply, params)
                        }
                        MotionEvent.ACTION_UP -> {
                            if (isClick) {
                                startService(Intent(this@FloatingBubbleService, ScreenRecorderService::class.java).apply { action = ScreenRecorderService.ACTION_SAVE_CLIP })
                            }
                        }
                    }
                    return true
                }
            })
            windowManager.addView(this, params)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (::bubbleView.isInitialized && bubbleView.isAttachedToWindow) windowManager.removeView(bubbleView)
    }
}
