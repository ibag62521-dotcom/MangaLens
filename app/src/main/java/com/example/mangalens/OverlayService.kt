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
import android.graphics.Rect
import android.os.SystemClock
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
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.*
import kotlin.math.abs
import kotlin.math.sqrt

private const val COLS = 36
private const val ROWS = 64

class OverlayService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var wm: WindowManager
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var translator: MangaTranslator? = null
    private var button: TextView? = null
    private val bubbleViews = mutableListOf<View>()
    private val bubbleRects = mutableListOf<Rect>()
    private var reader: ImageReader? = null
    private var frame: Bitmap? = null
    private var loop: Job? = null
    private var paused = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) { stopSelf(); return START_NOT_STICKY }
        if (projection != null) return START_NOT_STICKY // 설정을 바꾸려면 종료 후 다시 시작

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
        translator = MangaTranslator(
            intent.getStringExtra("lang") ?: "ja", intent.getStringExtra("key").orEmpty()
        )
        attachReader()
        addButton()
        startLoop()
        return START_NOT_STICKY
    }

    // 화면이 바뀔 때마다 최신 프레임을 저장해 둡니다.
    private fun attachReader() {
        val vd = display ?: return
        val bounds = wm.maximumWindowMetrics.bounds
        val w = bounds.width()
        val h = bounds.height()
        val next = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        next.setOnImageAvailableListener({ r ->
            r.acquireLatestImage()?.use {
                val plane = it.planes[0]
                val padded = Bitmap.createBitmap(plane.rowStride / plane.pixelStride, h, Bitmap.Config.ARGB_8888)
                padded.copyPixelsFromBuffer(plane.buffer)
                frame = Bitmap.createBitmap(padded, 0, 0, w, h)
            }
        }, handler)
        vd.resize(w, h, resources.configuration.densityDpi)
        vd.surface = next.surface
        reader?.close()
        reader = next
        frame = null
    }

    // 화면을 작은 흑백 격자로 줄여 비교용으로 만듭니다.
    private fun signature(bitmap: Bitmap): IntArray {
        val small = Bitmap.createScaledBitmap(bitmap, COLS, ROWS, true)
        val pixels = IntArray(COLS * ROWS)
        small.getPixels(pixels, 0, COLS, 0, 0, COLS, ROWS)
        return IntArray(pixels.size) {
            val c = pixels[it]
            (Color.red(c) + Color.green(c) + Color.blue(c)) / 3
        }
    }

    // 상태 표시줄, 떠 있는 버튼, 번역 말풍선이 있는 칸은 비교에서 뺍니다.
    private fun changed(a: IntArray, b: IntArray, width: Int, height: Int): Boolean {
        val ignored = bubbleRects + listOfNotNull(buttonRect())
        var total = 0
        var different = 0
        for (row in 2 until ROWS) for (col in 0 until COLS) {
            val cell = Rect(col * width / COLS, row * height / ROWS, (col + 1) * width / COLS, (row + 1) * height / ROWS)
            if (ignored.any { Rect.intersects(it, cell) }) continue
            total++
            if (abs(a[row * COLS + col] - b[row * COLS + col]) > 18) different++
        }
        return total > 0 && different > total * 0.02f
    }

    private fun buttonRect(): Rect? {
        val lp = button?.layoutParams as? WindowManager.LayoutParams ?: return null
        return Rect(lp.x, lp.y, lp.x + lp.width, lp.y + lp.height).apply { inset(-dp(8), -dp(8)) }
    }

    private fun startLoop() {
        loop?.cancel()
        loop = scope.launch {
            var previous: IntArray? = null
            var done: IntArray? = null
            var stable = 0
            var nextRequest = 0L
            while (isActive) {
                delay(250)
                val shot = frame ?: continue
                val now = signature(shot)
                val moving = previous?.let { changed(it, now, shot.width, shot.height) } ?: true
                previous = now
                val fresh = done?.let { changed(it, now, shot.width, shot.height) } ?: true
                // 화면이 넘어가면 이전 번역을 바로 지웁니다.
                if (fresh && bubbleViews.isNotEmpty()) {
                    clearOverlay()
                    done = null
                    stable = 0
                    continue
                }
                stable = if (moving) 0 else stable + 1
                // 화면이 멈췄고 새 내용일 때만, 무료 한도를 넘지 않는 간격으로 요청합니다.
                if (stable < 2 || !fresh || SystemClock.elapsedRealtime() < nextRequest) continue
                val engine = translator ?: continue
                nextRequest = SystemClock.elapsedRealtime() + 3500
                button?.text = "…"
                try {
                    val bubbles = engine.translate(shot)
                    val latest = frame ?: shot
                    if (latest.width == shot.width && !changed(now, signature(latest), shot.width, shot.height)) {
                        show(bubbles)
                        done = now
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: ApiException) {
                    when (e.code) {
                        429 -> {
                            toast("모든 무료 모델의 한도를 사용했어요. 풀리면 자동으로 이어갑니다")
                            nextRequest = maxOf(engine.nextAvailable(), SystemClock.elapsedRealtime() + 20000)
                        }
                        400, 401, 403 -> toast("API 키를 확인해 주세요: ${e.message}")
                        else -> toast("번역 서버 오류 ${e.code}: ${e.message}")
                    }
                    // 같은 오류로 한도를 낭비하지 않도록 멈춥니다. 버튼을 누르면 다시 시도합니다.
                    if (e.code in listOf(400, 401, 403)) {
                        setPaused(true)
                    } else if (e.code != 429) nextRequest = SystemClock.elapsedRealtime() + 15000
                } catch (e: Exception) {
                    toast("번역 실패: ${e.message}")
                    nextRequest = SystemClock.elapsedRealtime() + 15000
                }
                button?.text = if (paused) "▶" else "Ⅱ"
            }
        }
    }

    private fun setPaused(value: Boolean) {
        paused = value
        button?.text = if (value) "▶" else "Ⅱ"
        if (value) {
            clearOverlay()
            loop?.cancel()
        } else startLoop()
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
            text = "Ⅱ"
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
                MotionEvent.ACTION_UP -> if (!moved) setPaused(!paused)
            }
            true
        }
        button = view
        wm.addView(view, lp)
    }

    // 말풍선마다 작은 창을 띄워, 나머지 부분에서는 만화를 그대로 넘길 수 있게 합니다.
    private fun show(bubbles: List<Bubble>) {
        clearOverlay()
        val screen = wm.maximumWindowMetrics.bounds
        bubbles.sortedBy { it.box.top }.forEach { bubble ->
            val box = bubble.box
            // 세로쓰기 자리는 좁으므로 가로 글씨가 들어가도록 폭을 넓힙니다.
            val wanted = if (bubble.vertical) sqrt(box.width().toFloat() * box.height()).toInt() else 0
            val width = maxOf(box.width(), wanted, bubble.glyph * 3) + dp(6)
            val room = maxOf(box.height(), bubble.glyph) + dp(6)
            val size = fit(bubble, width - dp(4), room - dp(4))
            val paint = TextPaint().apply { textSize = size; typeface = Typeface.DEFAULT_BOLD }
            val needed = StaticLayout.Builder
                .obtain(bubble.text, 0, bubble.text.length, paint, width - dp(4))
                .setIncludePad(false).build().height + dp(4)
            val height = maxOf(room, needed)
            val view = TextView(this).apply {
                text = bubble.text
                gravity = Gravity.CENTER
                includeFontPadding = false
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(if (Color.luminance(bubble.background) > 0.4f) Color.BLACK else Color.WHITE)
                background = rounded(bubble.background, 8)
                setPadding(dp(2), dp(2), dp(2), dp(2))
                setTextSize(TypedValue.COMPLEX_UNIT_PX, size)
                setOnClickListener { it.visibility = View.INVISIBLE } // 누르면 원문 보기
            }
            val spot = place(
                Rect(box.centerX() - width / 2, box.centerY() - height / 2,
                    box.centerX() + width / 2, box.centerY() + height / 2),
                screen.width(), screen.height()
            )
            val lp = params(width, height).apply {
                x = spot.left
                y = spot.top
            }
            wm.addView(view, lp)
            bubbleViews.add(view)
            bubbleRects.add(Rect(lp.x, lp.y, lp.x + width, lp.y + height))
        }
        // 버튼이 말풍선에 가려지지 않게 맨 위로 올립니다.
        button?.let {
            val lp = it.layoutParams
            wm.removeView(it)
            wm.addView(it, lp)
        }
    }

    private fun overlapArea(a: Rect, b: Rect): Long {
        val r = Rect(a)
        return if (r.intersect(b)) r.width().toLong() * r.height() else 0L
    }

    // 이미 놓인 말풍선·버튼과 겹치지 않는 가장 가까운 자리를 찾습니다.
    private fun place(want: Rect, sw: Int, sh: Int): Rect {
        val gap = dp(3)
        val others = bubbleRects.toList()
        fun clamp(r: Rect): Rect {
            val dx = (-r.left).coerceAtLeast(0) - (r.right - sw).coerceAtLeast(0)
            val dy = (-r.top).coerceAtLeast(0) - (r.bottom - sh).coerceAtLeast(0)
            return Rect(r).apply { offset(dx, dy) }
        }
        fun cost(r: Rect) = others.sumOf { overlapArea(r, it) }
        var best = clamp(want)
        var bestCost = cost(best)
        if (bestCost == 0L) return best
        val w = want.width()
        val h = want.height()
        val step = dp(12)
        // 위·아래·좌·우로 조금씩 옮겨 보며 겹침이 가장 적은 자리를 고릅니다.
        for (i in 1..30) {
            val d = i * step
            for ((dx, dy) in listOf(0 to d, 0 to -d, d to 0, -d to 0, d to d, -d to d, d to -d, -d to -d)) {
                val r = clamp(Rect(want).apply { offset(dx, dy) })
                val c = cost(r)
                if (c < bestCost || (c == bestCost && c > 0 && abs(dx) + abs(dy) < abs(best.left - want.left) + abs(best.top - want.top))) {
                    best = r; bestCost = c
                }
                if (c == 0L) return best
            }
            // 원문 위치에서 너무 멀어지면 그만두고 가장 나은 자리를 씁니다.
            if (bestCost < w.toLong() * h / 10 && d > h) break
        }
        return best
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
        bubbleViews.forEach { wm.removeView(it) }
        bubbleViews.clear()
        bubbleRects.clear()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (projection != null) {
            clearOverlay()
            attachReader()
        }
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
        reader?.close()
        super.onDestroy()
    }
}
