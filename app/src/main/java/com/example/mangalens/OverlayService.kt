package com.example.mangalens

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.text.StaticLayout
import android.text.TextPaint
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.*
import kotlin.math.abs
import kotlin.math.sqrt

class OverlayService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var wm: WindowManager
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var translator: MangaTranslator? = null
    private var button: TextView? = null
    private var overlay: FrameLayout? = null
    private var busy = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) { stopSelf(); return START_NOT_STICKY }
        if (projection != null) return START_NOT_STICKY // 언어를 바꾸려면 종료 후 다시 시작

        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("run", "번역 실행 중", NotificationManager.IMPORTANCE_LOW))
        val notification = Notification.Builder(this, "run")
            .setSmallIcon(R.drawable.ic_app)
            .setContentTitle("망가렌즈 실행 중")
            .build()
        startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)

        wm = getSystemService(WindowManager::class.java)
        @Suppress("DEPRECATION")
        val data = intent.getParcelableExtra<Intent>("data") ?: run { stopSelf(); return START_NOT_STICKY }
        val mp = getSystemService(MediaProjectionManager::class.java)
            .getMediaProjection(intent.getIntExtra("code", Activity.RESULT_CANCELED), data)
            ?: run { stopSelf(); return START_NOT_STICKY }
        projection = mp
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { stopSelf() }
        }, handler)

        val bounds = wm.maximumWindowMetrics.bounds
        display = mp.createVirtualDisplay(
            "mangalens", bounds.width(), bounds.height(), resources.configuration.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, null, null, handler
        )
        translator = MangaTranslator(intent.getStringExtra("lang") ?: "ja")
        addButton()
        // 첫 번역이 빨라지도록 시작할 때 번역 모델을 미리 준비합니다.
        scope.launch {
            try {
                translator?.prepare()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast("번역 모델을 받지 못했어요. 인터넷을 확인해 주세요")
            }
        }
        return START_NOT_STICKY
    }

    private fun params(w: Int, h: Int) = WindowManager.LayoutParams(
        w, h,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        fitInsetsTypes = 0
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun addButton() {
        val view = TextView(this).apply {
            text = "번"
            textSize = 20f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#007AFF"))
            background = rounded(Color.parseColor("#E6FFFFFF"), 28)
            elevation = dp(6).toFloat()
        }
        val lp = params(dp(56), dp(56)).apply { x = dp(12); y = dp(200) }
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        view.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; startX = lp.x; startY = lp.y; moved = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val mx = e.rawX - downX
                    val my = e.rawY - downY
                    if (abs(mx) > dp(8) || abs(my) > dp(8)) moved = true
                    if (moved) {
                        lp.x = startX + mx.toInt()
                        lp.y = startY + my.toInt()
                        wm.updateViewLayout(view, lp)
                    }
                }
                MotionEvent.ACTION_UP -> if (!moved) capture()
            }
            true
        }
        button = view
        wm.addView(view, lp)
    }

    private fun capture() {
        if (busy) return
        busy = true
        clearOverlay()
        button?.visibility = View.INVISIBLE
        scope.launch {
            try {
                delay(80) // 버튼이 사라진 뒤 캡처
                val bitmap = grab()
                button?.visibility = View.VISIBLE
                button?.text = "…"
                val engine = translator ?: return@launch
                engine.prepare()
                val bubbles = engine.translate(bitmap)
                bitmap.recycle()
                if (bubbles.isEmpty()) toast("글자를 찾지 못했어요") else show(bubbles)
            } catch (e: CancellationException) {
                if (e !is TimeoutCancellationException) throw e
                toast("화면을 가져오지 못했어요")
            } catch (e: Exception) {
                toast("번역 실패: ${e.message}")
            } finally {
                button?.visibility = View.VISIBLE
                button?.text = "번"
                busy = false
            }
        }
    }

    private suspend fun grab(): Bitmap {
        val vd = display ?: error("화면 공유가 종료됐어요")
        val bounds = wm.maximumWindowMetrics.bounds
        val w = bounds.width()
        val h = bounds.height()
        val reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        val result = CompletableDeferred<Bitmap>()
        reader.setOnImageAvailableListener({ r ->
            val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            image.use {
                if (!result.isCompleted) {
                    val plane = it.planes[0]
                    val padded = Bitmap.createBitmap(plane.rowStride / plane.pixelStride, h, Bitmap.Config.ARGB_8888)
                    padded.copyPixelsFromBuffer(plane.buffer)
                    result.complete(Bitmap.createBitmap(padded, 0, 0, w, h))
                }
            }
        }, handler)
        try {
            vd.resize(w, h, resources.configuration.densityDpi)
            vd.surface = reader.surface
            return withTimeout(3000) { result.await() }
        } finally {
            vd.surface = null
            reader.setOnImageAvailableListener(null, null)
            reader.close()
        }
    }

    private fun show(bubbles: List<Bubble>) {
        val layer = FrameLayout(this)
        layer.setOnClickListener { clearOverlay() }
        val views = bubbles.map { bubble ->
            val box = bubble.box
            // 세로쓰기 자리는 좁으므로 가로 글씨가 들어가도록 폭을 넓힙니다.
            val wanted = if (bubble.vertical) sqrt(box.width().toFloat() * box.height()).toInt() else 0
            val width = maxOf(box.width(), wanted, bubble.glyph * 3) + dp(6)
            val height = maxOf(box.height(), bubble.glyph) + dp(6)
            val view = TextView(this).apply {
                text = bubble.text
                gravity = Gravity.CENTER
                includeFontPadding = false
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(if (Color.luminance(bubble.background) > 0.4f) Color.BLACK else Color.WHITE)
                background = rounded(bubble.background, 8)
                setPadding(dp(2), dp(2), dp(2), dp(2))
                setTextSize(TypedValue.COMPLEX_UNIT_PX, fit(bubble, width - dp(4), height - dp(4)))
                minHeight = height
            }
            layer.addView(view, FrameLayout.LayoutParams(width, -2))
            view to box
        }
        overlay = layer
        wm.addView(layer, params(-1, -1))
        layer.post {
            val origin = IntArray(2)
            layer.getLocationOnScreen(origin)
            views.forEach { (view, box) ->
                view.x = (box.centerX() - view.width / 2 - origin[0]).toFloat()
                view.y = (box.centerY() - view.height / 2 - origin[1]).toFloat()
            }
        }
        // 번역을 지울 때도 쓸 수 있게 버튼을 맨 위로 올립니다.
        button?.let {
            val lp = it.layoutParams
            wm.removeView(it)
            wm.addView(it, lp)
        }
    }

    // 원문 글자 크기에서 시작해 자리에 들어갈 때까지 줄입니다.
    private fun fit(bubble: Bubble, width: Int, height: Int): Float {
        val min = dp(9).toFloat()
        var size = maxOf(bubble.glyph * 0.95f, min)
        val paint = TextPaint().apply { typeface = Typeface.DEFAULT_BOLD }
        while (size > min) {
            paint.textSize = size
            val layout = StaticLayout.Builder
                .obtain(bubble.text, 0, bubble.text.length, paint, width)
                .setIncludePad(false)
                .build()
            val longest = bubble.text.split(" ").maxOf { paint.measureText(it) }
            if (layout.height <= height && longest <= width) break
            size -= 1f
        }
        return size
    }

    private fun clearOverlay() {
        overlay?.let { wm.removeView(it) }
        overlay = null
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (projection != null) clearOverlay()
    }

    override fun onDestroy() {
        scope.cancel()
        if (projection != null) {
            clearOverlay()
            button?.let { wm.removeView(it) }
        }
        display?.release()
        projection?.stop()
        projection = null
        translator?.close()
        super.onDestroy()
    }
}
