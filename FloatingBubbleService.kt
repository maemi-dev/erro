package com.madclip.app

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.min

class FloatingBubbleService : Service() {

    private lateinit var wm: WindowManager
    private var bubble: BubbleView? = null
    private var params: WindowManager.LayoutParams? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var sizePx = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureNotificationChannel(this)
        val notif = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_madclip)
            .setContentTitle("MadClip")
            .setContentText("Bolha de clipe ativa")
            .setOngoing(true)
            .build()
        val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        ServiceCompat.startForeground(this, NOTIF_ID_BUBBLE, notif, type)

        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (bubble == null) addBubble()
        return START_NOT_STICKY
    }

    private fun addBubble() {
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        sizePx = (56 * resources.displayMetrics.density).toInt()

        val lp = WindowManager.LayoutParams(
            sizePx, sizePx,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = (160 * resources.displayMetrics.density).toInt()
        }
        params = lp

        val view = BubbleView(
            this,
            onTap = {
                startService(Intent(this, ScreenRecorderService::class.java).setAction(ScreenRecorderService.ACTION_SAVE_CLIP))
            },
            onDrag = { dx, dy ->
                lp.x += dx
                lp.y += dy
                bubbleOrNull()?.let { wm.updateViewLayout(it, lp) }
            },
            onDragEnd = {
                val screenW = resources.displayMetrics.widthPixels
                lp.x = if (lp.x + sizePx / 2 < screenW / 2) 0 else screenW - sizePx
                bubbleOrNull()?.let { wm.updateViewLayout(it, lp) }
            }
        )
        bubble = view
        wm.addView(view, lp)

        // Anel de progresso = quanto do clipe já está no buffer
        scope.launch {
            combine(ScreenRecorderService.bufferedSeconds, ScreenRecorderService.clipWindowSec) { b, w ->
                if (w <= 0) 0f else (b.toFloat() / w).coerceIn(0f, 1f)
            }.collect { view.progress = it }
        }
        scope.launch {
            ScreenRecorderService.clipSaved.collect { view.pulse() }
        }
    }

    private fun bubbleOrNull() = bubble

    override fun onDestroy() {
        scope.cancel()
        bubble?.let { runCatching { wm.removeView(it) } }
        bubble = null
        super.onDestroy()
    }
}

/** Bolha desenhada em Canvas: círculo preto, anel roxo e "M" de linhas finas. */
@SuppressLint("ViewConstructor", "ClickableViewAccessibility")
class BubbleView(
    context: Context,
    private val onTap: () -> Unit,
    private val onDrag: (dx: Int, dy: Int) -> Unit,
    private val onDragEnd: () -> Unit
) : View(context) {

    var progress: Float = 0f
        set(v) { field = v; invalidate() }

    private var flash = 0f
    private val d = resources.displayMetrics.density
    private val violet = Color.parseColor("#9D00FF")

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(235, 0, 0, 0) }
    private val ringDim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 1.5f * d; color = Color.argb(90, 157, 0, 255)
    }
    private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 2.5f * d; color = violet; strokeCap = Paint.Cap.ROUND
    }
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = violet }
    private val mPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 1.6f * d; color = violet
        strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }
    private val mPath = Path()
    private val rect = RectF()

    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var moved = false
    private val slop = ViewConfiguration.get(context).scaledTouchSlop

    fun pulse() {
        ValueAnimator.ofFloat(1f, 0f).apply {
            duration = 650
            addUpdateListener { flash = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    override fun onDraw(c: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val r = min(width, height) / 2f - 4 * d

        if (flash > 0f) {
            glow.alpha = (flash * 110).toInt()
            c.drawCircle(cx, cy, r + 3 * d * flash, glow)
        }
        c.drawCircle(cx, cy, r, fill)
        c.drawCircle(cx, cy, r, ringDim)

        if (progress > 0f) {
            rect.set(cx - r, cy - r, cx + r, cy + r)
            c.drawArc(rect, -90f, 360f * progress, false, arc)
        }

        val w = width.toFloat()
        val h = height.toFloat()
        mPath.reset()
        mPath.moveTo(w * 0.31f, h * 0.67f)
        mPath.lineTo(w * 0.31f, h * 0.33f)
        mPath.lineTo(w * 0.50f, h * 0.56f)
        mPath.lineTo(w * 0.69f, h * 0.33f)
        mPath.lineTo(w * 0.69f, h * 0.67f)
        c.drawPath(mPath, mPaint)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.rawX; downY = e.rawY
                lastX = e.rawX; lastY = e.rawY
                moved = false
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!moved && (abs(e.rawX - downX) > slop || abs(e.rawY - downY) > slop)) moved = true
                if (moved) onDrag((e.rawX - lastX).toInt(), (e.rawY - lastY).toInt())
                lastX = e.rawX; lastY = e.rawY
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (moved) onDragEnd() else { performClick(); onTap() }
                return true
            }
        }
        return super.onTouchEvent(e)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}
