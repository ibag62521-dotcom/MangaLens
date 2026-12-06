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

private class Stale : Exception()

private const val COLS = 36
private const val ROWS = 64

class OverlayService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var wm: WindowManager
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var translator: MangaTranslator? = null
    private var offline: OfflineTranslator? = null
    private var mode = "fast"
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
        val lang = intent.getStringExtra("lang") ?: "ja"
        mode = intent.getStringExtra("mode") ?: "fast"
        val glossary = intent.getStringExtra("glossary").orEmpty()
        translator = MangaTranslator(lang, intent.getStringExtra("key").orEmpty(), mode, glossary)
        intent.getStringExtra("model")?.takeIf { java.io.File(it).exists() }?.let { path ->
            val local = OfflineTranslator(this, lang, path, glossary)
            offline = local
            // 오프라인 모드는 시작할 때 모델을 미리 올려 둡니다. (몇 초~수십 초 걸릴 수 있어요)
            if (mode == "offline") scope.launch {
                toast("오프라인 모델을 불러오는 중이에요…")
                try {
                    local.warmUp()
                    toast("오프라인 모델 준비 완료")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    toast("오프라인 모델을 불러오지 못했어요: ${e.javaClass.simpleName} ${e.message}")
                }
            }
        }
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

    // 화면을 반씩 줄여 가며 평균을 내서 작은 흑백 격자로 만듭니다. (일부 픽셀만 뽑으면 글자 때문에 흔들려요)
    private fun signature(bitmap: Bitmap): IntArray {
        var current = bitmap
        while (current.width >= COLS * 2 && current.height >= ROWS * 2) {
            val next = Bitmap.createScaledBitmap(current, current.width / 2, current.height / 2, true)
            if (current !== bitmap) current.recycle()
            current = next
        }
        val small = Bitmap.createScaledBitmap(current, COLS, ROWS, true)
        if (current !== bitmap) current.recycle()
        val pixels = IntArray(COLS * ROWS)
        small.getPixels(pixels, 0, COLS, 0, 0, COLS, ROWS)
        if (small !== bitmap) small.recycle()
        return IntArray(pixels.size) {
            val c = pixels[it]
            (Color.red(c) + Color.green(c) + Color.blue(c)) / 3
        }
    }

    // 상태 표시줄, 떠 있는 버튼, 번역 말풍선이 있는 칸은 비교에서 뺍니다.
    private fun changed(a: IntArray, b: IntArray, width: Int, height: Int, ratio: Float = 0.02f): Boolean {
        val ignored = bubbleRects + listOfNotNull(buttonRect()) +
            (if (chip != null) listOf(Rect(0, 0, 100000, dp(90))) else emptyList())
        var total = 0
        var different = 0
        for (row in 2 until ROWS) for (col in 0 until COLS) {
            val cell = Rect(col * width / COLS, row * height / ROWS, (col + 1) * width / COLS, (row + 1) * height / ROWS)
            if (ignored.any { Rect.intersects(it, cell) }) continue
            total++
            if (abs(a[row * COLS + col] - b[row * COLS + col]) > 24) different++
        }
        return total > 0 && different > total * ratio
    }

    // 시스템 상태 표시줄과 내비게이션 바는 번역할 게 없으니 잘라서 보냅니다.
    private fun cropRect(shot: Bitmap): Rect {
        fun system(name: String): Int {
            val id = resources.getIdentifier(name, "dimen", "android")
            return if (id > 0) resources.getDimensionPixelSize(id) else 0
        }
        val top = system("status_bar_height").coerceIn(0, shot.height / 10)
        val bottom = system("navigation_bar_height").coerceIn(0, shot.height / 10)
        return Rect(0, top, shot.width, shot.height - bottom)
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
            var staleCount = 0
            while (isActive) {
                delay(250)
                val shot = frame ?: continue
                val now = signature(shot)
                val moving = previous?.let { changed(it, now, shot.width, shot.height) } ?: true
                previous = now
                // 페이지가 넘어가면 대부분의 칸이 바뀝니다. 고해상도 로딩 같은 작은 변화는 같은 페이지로 봅니다.
                val fresh = done?.let { changed(it, now, shot.width, shot.height, 0.15f) } ?: true
                if (!fresh) done = now
                // 화면이 넘어가면 이전 번역을 바로 지웁니다.
                if (fresh && bubbleViews.isNotEmpty()) {
                    clearOverlay()
                    done = null
                    stable = 0
                    continue
                }
                stable = if (moving) 0 else stable + 1
                // 화면이 멈췄고 새 내용일 때만, 무료 한도를 넘지 않는 간격으로 요청합니다.
                if (stable < 1 || !fresh || SystemClock.elapsedRealtime() < nextRequest) continue
                val engine = translator ?: continue
                nextRequest = SystemClock.elapsedRealtime() + 3000
                button?.text = "…"
                try {
                    val started = SystemClock.elapsedRealtime()
                    var count = 0
                    val crop = cropRect(shot)
                    val sink: suspend (Bubble) -> Unit = { bubble ->
                        count++
                        // 번역하는 사이 화면이 넘어갔다면 중단합니다.
                        val latest = frame
                        if (staleCount < 2 && latest != null && changed(now, signature(latest), shot.width, shot.height, 0.15f)) throw Stale()
                        try {
                            addBubble(bubble)
                        } catch (e: Exception) {
                            toast("표시 오류: ${e.javaClass.simpleName} ${e.message}")
                        }
                    }
                    val local = offline
                    var label = ""
                    if (local != null && (mode == "offline" || engine.nextAvailable() > SystemClock.elapsedRealtime())) {
                        label = "오프라인(Gemma 4)"
                        local.translate(shot, crop, sink)
                    } else {
                        try {
                            engine.translate(shot, crop, sink)
                            label = engine.lastModel
                        } catch (e: ApiException) {
                            if (e.code == 429 && local != null) {
                                toast("무료 한도를 다 써서 오프라인 번역으로 바꿉니다")
                                clearOverlay()
                                count = 0
                                label = "오프라인(Gemma 4)"
                                local.translate(shot, crop, sink)
                            } else throw e
                        }
                    }
                    done = now
                    staleCount = 0
                    toast("$label · 말풍선 ${count}개 · ${(SystemClock.elapsedRealtime() - started) / 100 / 10.0}초")
                } catch (e: Stale) {
                    staleCount++
                    if (staleCount >= 2) toast("화면이 계속 바뀌는 것으로 보여 변화 감지를 잠시 끕니다")
                    clearOverlay()
                    done = null
                    nextRequest = SystemClock.elapsedRealtime() + 1000
                } catch (e: CancellationException) {
                    throw e
                } catch (e: ApiException) {
                    when (e.code) {
                        429 -> {
                            val wait = ((engine.nextAvailable() - SystemClock.elapsedRealtime()) / 60000).coerceAtLeast(1)
                            toast("모든 무료 모델의 한도를 사용했어요. 약 ${wait / 60}시간 ${wait % 60}분 뒤 자동으로 이어갑니다")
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
                    toast("번역 실패: ${e.javaClass.simpleName} ${e.message}")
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

    // 말풍선이 하나 도착할 때마다 바로 화면에 올립니다. 원문 글자 영역만 덮어 그림이 최대한 보입니다.
    private fun addBubble(bubble: Bubble) {
        val view = BubbleView(this, bubble)
        val screen = wm.maximumWindowMetrics.bounds
        val box = bubble.box
        val width = view.boxWidth
        val height = view.boxHeight
        view.setOnClickListener { it.visibility = View.INVISIBLE } // 누르면 원문 보기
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
        // 버튼이 말풍선에 가려지지 않게 맨 위로 올립니다.
        button?.let {
            val blp = it.layoutParams
            wm.removeView(it)
            wm.addView(it, blp)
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

    private fun clearOverlay() {
        bubbleViews.forEach { wm.removeView(it) }
        bubbleViews.clear()
        bubbleRects.clear()
    }

    // 토스트는 금방 사라져서, 상태를 화면 위쪽에 잠시 띄웁니다. (터치는 통과)
    private var chip: TextView? = null
    private val hideChip = Runnable {
        chip?.let { runCatching { wm.removeView(it) } }
        chip = null
    }

    private fun toast(s: String) {
        handler.removeCallbacks(hideChip)
        val view = chip ?: TextView(this).apply {
            textSize = 12f
            setTextColor(Color.WHITE)
            background = rounded(Color.parseColor("#CC1C1C1E"), 10)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            maxLines = 4
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                PixelFormat.TRANSLUCENT
            ).apply { gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL; y = dp(6) }
            wm.addView(this, lp)
            chip = this
        }
        view.text = s
        handler.postDelayed(hideChip, 10000)
    }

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
        offline?.close()
        super.onDestroy()
    }
}
