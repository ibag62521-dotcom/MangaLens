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
import java.io.File
import kotlinx.coroutines.*
import kotlin.math.abs
import kotlin.math.sqrt

private class Stale : Exception()

private const val COLS = 36
private const val ROWS = 64

class OverlayService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val handler = Handler(Looper.getMainLooper())
    // 화면 복사는 UI 스레드를 쓰지 않고 따로 처리합니다.
    private val captureThread = android.os.HandlerThread("capture").also { it.start() }
    private val captureHandler = Handler(captureThread.looper)
    private lateinit var wm: WindowManager
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    companion object {
        @Volatile var running = false
        const val ACTION_CONFIG = "com.example.mangalens.CONFIG"
        const val ACTION_TOGGLE = "com.example.mangalens.TOGGLE"
        const val ACTION_SHOW = "com.example.mangalens.SHOW_BUTTON"
        const val ACTION_STOP = "com.example.mangalens.STOP"
    }

    private var cloud: MangaTranslator? = null
    private var offline: OfflineTranslator? = null
    private var offlinePath: String? = null
    private var scanner: OcrScanner? = null
    private var scannerLang = ""
    private var lang = "ja"
    private var mode = "auto"
    private var callback: MediaProjection.Callback? = null
    private var reset = false // 설정이 바뀌었거나 강제 번역을 눌렀을 때
    private var force = false
    private var lastStatus = ""
    private var button: TextView? = null
    private val bubbleViews = mutableListOf<View>()
    private val bubbleRects = mutableListOf<Rect>()
    private val bubbleItems = mutableListOf<Bubble>()
    // 같은 장면을 다시 번역할 때(길게 눌러 강제 번역 등): 기존 말풍선을 지우지 않고 두었다가,
    // 새 결과와 같은 번역이면 그대로 두고, 달라진 것만 바꿉니다. 끝까지 짝이 없는 옛 말풍선만 지웁니다.
    private val oldBubbles: MutableSet<Bubble> = java.util.Collections.newSetFromMap(java.util.IdentityHashMap())

    // 같은 대사가 두 번 오면(본 번역 + 보충 번역, 모델의 중복 출력) 옆으로 밀어 붙이지 않고 하나만 남깁니다.
    private fun norm(s: String) = s.filter { it.isLetterOrDigit() }
    private fun sameText(a: String, b: String): Boolean {
        val x = norm(a)
        val y = norm(b)
        if (x.isEmpty() || y.isEmpty()) return false
        if (x == y) return true
        val (short, long) = if (x.length <= y.length) x to y else y to x
        if (short.length >= 4 && long.contains(short)) return true
        // 표현만 조금 다른 같은 번역("그룹 이름" / "그룹명")도 같은 대사로 봅니다: 두 글자씩 묶어 70% 이상 겹치면 같음
        if (short.length < 8 || short.length * 10 < long.length * 6) return false
        fun pairs(s: String) = s.windowed(2).toSet()
        val p = pairs(x)
        val q = pairs(y)
        return (p intersect q).size * 10 >= minOf(p.size, q.size) * 7
    }
    private fun near(a: Rect, b: Rect, factor: Double = 2.5): Boolean {
        val reach = maxOf(a.width(), a.height(), b.width(), b.height()) * factor
        val dx = (a.centerX() - b.centerX()).toDouble()
        val dy = (a.centerY() - b.centerY()).toDouble()
        return dx * dx + dy * dy < reach * reach
    }
    private fun heavyOverlap(a: Rect, b: Rect): Boolean {
        val smaller = minOf(a.width().toLong() * a.height(), b.width().toLong() * b.height())
        return smaller > 0 && overlapArea(a, b) > 0.5 * smaller
    }
    /** 이미 화면에 있는 같은 말풍선의 번호, 없으면 -1 */
    private fun duplicateOf(b: Bubble, except: Int = -1): Int = bubbleItems.indices.firstOrNull { i ->
        val it = bubbleItems[i]
        // 아주 짧은 대사("흔들", "어?")는 같은 말이 여러 번 나올 수 있어 바로 붙어 있을 때만 중복으로 봅니다.
        i != except && heavyOverlap(it.box, b.box) && (sameText(it.text, b.text) || norm(it.text) == norm(b.text))
    } ?: -1
    private fun removeBubbleAt(i: Int) {
        runCatching { wm.removeView(bubbleViews[i]) }
        bubbleViews.removeAt(i)
        bubbleRects.removeAt(i)
        bubbleItems.removeAt(i)
    }
    private var reader: ImageReader? = null
    @Volatile private var frame: Bitmap? = null
    private var loop: Job? = null
    @Volatile private var liveItems: List<OcrItem>? = null
    private var startedAt = 0L
    private var lastStaleCheck = 0L
    private var readerAttachedAt = 0L

    // 이미 번역한 페이지는 저장해 두었다가, 다시 보면 요청 없이 바로 보여줍니다.
    private class Cached(val lang: String, val mode: String, val width: Int, val height: Int, val sig: IntArray, val bubbles: List<Bubble>)
    private val cache = ArrayDeque<Cached>()
    private var paused = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) { stopSelf(); return START_NOT_STICKY }
        // 앱에서 설정(모드·키·언어 등)을 바꾸면, 화면 공유를 다시 시작하지 않아도 바로 적용합니다.
        if (intent.action == ACTION_CONFIG) {
            if (projection != null) applyConfig(false) else stopSelf()
            return START_NOT_STICKY
        }
        // 알림창의 버튼(일시정지·버튼 보이기·종료)
        when (intent.action) {
            ACTION_TOGGLE -> { if (projection != null) setPaused(!paused); return START_NOT_STICKY }
            ACTION_SHOW -> {
                if (projection != null && button == null) { addButton(); refreshNotification() }
                return START_NOT_STICKY
            }
            ACTION_STOP -> { stopSelf(); return START_NOT_STICKY }
        }

        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("run", "번역 실행 중", NotificationManager.IMPORTANCE_LOW))
        startForeground(1, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)

        wm = getSystemService(WindowManager::class.java)
        // 이미 실행 중인데 화면 공유를 새로 받았다면, 이전 것을 정리하고 새로 시작합니다.
        if (projection != null) stopCapture()
        @Suppress("DEPRECATION")
        val data = intent.getParcelableExtra<Intent>("data") ?: run { stopSelf(); return START_NOT_STICKY }
        val mp = getSystemService(MediaProjectionManager::class.java)
            .getMediaProjection(intent.getIntExtra("code", Activity.RESULT_CANCELED), data)
            ?: run { stopSelf(); return START_NOT_STICKY }
        projection = mp
        val cb = object : MediaProjection.Callback() {
            override fun onStop() { stopSelf() }
        }
        callback = cb
        mp.registerCallback(cb, handler)

        val bounds = wm.maximumWindowMetrics.bounds
        display = mp.createVirtualDisplay(
            "mangalens", bounds.width(), bounds.height(), resources.configuration.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, null, null, handler
        )
        running = true
        startedAt = SystemClock.elapsedRealtime()
        applyConfig(true)
        attachReader()
        addButton()
        startLoop()
        return START_NOT_STICKY
    }

    private fun modelPath(prefs: android.content.SharedPreferences): String? {
        val big = prefs.getString("omodel", "e2b") == "e4b"
        val file = File(getExternalFilesDir(null), if (big) "gemma-4-E4B-it.litertlm" else "gemma-4-E2B-it.litertlm")
        val min = if (big) 3_500_000_000L else 2_400_000_000L
        return file.takeIf { it.exists() && it.length() > min }?.path
    }

    // 앱에 저장된 설정을 읽어 번역기를 맞춥니다.
    private fun applyConfig(first: Boolean) {
        val prefs = getSharedPreferences("settings", MODE_PRIVATE)
        lang = prefs.getString("lang", "ja") ?: "ja"
        mode = prefs.getString("mode", "auto") ?: "auto"
        val glossary = prefs.getString("glossary", "").orEmpty()
        // 키는 공백·줄바꿈·쉼표로 여러 개 적을 수 있습니다. 앞에 적은 키부터 쓰고, 한도가 차면 다음 키로 넘어갑니다.
        fun list(name: String) = prefs.getString(name, "").orEmpty().split(Regex("[\\s,;]+")).filter { it.length > 8 }.distinct()
        val keys = mapOf(
            "gemini" to list("key"),
            "groq" to list("key_groq"),
            "mistral" to list("key_mistral"),
            "openrouter" to list("key_openrouter")
        )
        (cloud ?: MangaTranslator().also { m ->
            cloud = m
            // 하루 안에 확인한 '쓸 수 없는 모델' 목록은 다시 시도하지 않습니다.
            val state = getSharedPreferences("models", MODE_PRIVATE)
            if (System.currentTimeMillis() - state.getLong("at", 0L) < 24 * 3600_000L) m.loadState(state.getString("state", "").orEmpty())
        }).apply { mock = prefs.getString("e2e_mock", "") == "1" }.update(lang, keys, glossary)
        if (scanner == null || scannerLang != lang) {
            scanner?.close()
            scanner = OcrScanner(lang).also { sc -> scope.launch(Dispatchers.Default) { sc.warmUp() } }
            scannerLang = lang
        }
        val path = modelPath(prefs)
        if (path != offlinePath) {
            offline?.close()
            offline = path?.let { OfflineTranslator(this, it) }
            offlinePath = path
        }
        offline?.let { it.lang = lang; it.glossary = glossary }
        if (mode != "offline") {
            offline?.unload() // 온라인으로 바꾸면 모델이 차지하던 램을 돌려줍니다.
        } else offline?.let { local ->
            // 오프라인 모드는 모델을 미리 올려 둡니다. (몇 초~수십 초 걸릴 수 있어요)
            scope.launch {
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
        scope.launch { cloud?.warmUp() }
        cache.clear()
        clearOverlay()
        reset = true
        if (!first) {
            val name = mapOf("auto" to "자동", "fast" to "빠름", "quality" to "정확", "offline" to "오프라인")[mode]
            toast("설정을 적용했어요 · 모드: $name")
        }
    }

    // 화면 공유를 정리합니다. (설정은 그대로 둡니다)
    private fun stopCapture() {
        closeMenu()
        loop?.cancel()
        loop = null
        clearOverlay()
        button?.let { runCatching { wm.removeView(it) } }
        button = null
        display?.release()
        display = null
        val old = reader
        reader = null
        captureHandler.post { runCatching { old?.close() } }
        frame = null
        projection?.let { p ->
            callback?.let { p.unregisterCallback(it) } // 직접 멈출 때는 서비스가 같이 꺼지지 않게 합니다.
            p.stop()
        }
        projection = null
    }

    // 화면이 바뀔 때마다 최신 프레임을 저장해 둡니다.
    private fun attachReader() {
        val vd = display ?: return mlog("attachReader: display 없음")
        mlog("attachReader")
        readerAttachedAt = SystemClock.elapsedRealtime()
        val bounds = wm.maximumWindowMetrics.bounds
        val w = bounds.width()
        val h = bounds.height()
        val next = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        next.setOnImageAvailableListener({ r ->
            // 캡처를 다시 연결하는 순간 이전 화면이 닫힐 수 있습니다. 그때는 그 화면만 건너뜁니다. (예전에는 여기서 앱이 꺼졌습니다)
            try {
                r.acquireLatestImage()?.use {
                    val plane = it.planes[0]
                    val stride = plane.rowStride / plane.pixelStride
                    val padded = Bitmap.createBitmap(stride, h, Bitmap.Config.ARGB_8888)
                    padded.copyPixelsFromBuffer(plane.buffer)
                    // 줄 끝에 여백이 없으면 복사 없이 그대로 씁니다.
                    frame = if (stride == w) padded else Bitmap.createBitmap(padded, 0, 0, w, h).also { padded.recycle() }
                }
            } catch (e: IllegalStateException) {
                mlog("닫힌 화면 건너뜀: ${e.message}")
            }
        }, captureHandler)
        frame = null
        vd.resize(w, h, resources.configuration.densityDpi)
        vd.surface = next.surface
        // 이전 캡처는 화면 복사 스레드에서 닫아, 복사 중인 화면과 부딪히지 않게 합니다.
        val old = reader
        reader = next
        captureHandler.post { runCatching { old?.close() } }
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
    private fun changed(a: IntArray, b: IntArray, width: Int, height: Int, ratio: Float = 0.02f): Boolean =
        changeRatio(a, b, width, height) > ratio

    /** 바뀐 칸의 비율. 앱이 띄운 것(말풍선·버튼·메뉴·안내 칩)은 물론, 그 바로 옆 칸도 뺍니다.
     *  (화면을 줄여 비교하면 말풍선의 흰색이 옆 칸까지 번져, 말풍선이 많을 때 '페이지가 넘어갔다'고 오판해 번역을 지우곤 했습니다) */
    private fun changeRatio(a: IntArray, b: IntArray, width: Int, height: Int): Float {
        val mx = width / COLS * 2
        val my = height / ROWS * 2
        val ignored = (bubbleRects + listOfNotNull(buttonRect(), menuRect()) +
            (if (chip != null) listOf(Rect(0, 0, 100000, dp(110))) else emptyList()))
            .map { Rect(it).apply { inset(-mx, -my) } }
        var total = 0
        var different = 0
        for (row in 2 until ROWS) for (col in 0 until COLS) {
            val cell = Rect(col * width / COLS, row * height / ROWS, (col + 1) * width / COLS, (row + 1) * height / ROWS)
            if (ignored.any { Rect.intersects(it, cell) }) continue
            total++
            if (abs(a[row * COLS + col] - b[row * COLS + col]) > 24) different++
        }
        return if (total == 0) 0f else different.toFloat() / total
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

    /** 잠깐 앱의 창을 가리고, 만화 원본만 담긴 새 프레임을 받습니다. */
    private suspend fun captureOriginal(): Bitmap? {
        val before = frame ?: return null
        val visible = (bubbleViews + listOfNotNull(button, menu, chip))
            .filter { it.visibility == View.VISIBLE && it.alpha > 0f }
        if (visible.isEmpty()) return before

        visible.forEach { it.visibility = View.INVISIBLE }
        return try {
            withTimeoutOrNull(1500) {
                // 화면 합성 및 ImageReader 복사가 끝난 프레임을 기다립니다.
                delay(100)
                var captured = frame
                while (captured == null || captured === before) {
                    delay(30)
                    captured = frame
                }
                captured
            }
        } finally {
            visible.forEach { view -> if (view.isAttachedToWindow) view.visibility = View.VISIBLE }
        }
    }

    private fun buildNotification(): Notification {
        fun pi(action: String, code: Int) = android.app.PendingIntent.getService(
            this, code, Intent(this, OverlayService::class.java).setAction(action),
            android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT
        )
        fun action(label: String, intent: android.app.PendingIntent) =
            Notification.Action.Builder(null as android.graphics.drawable.Icon?, label, intent).build()
        val hidden = running && button == null
        val b = Notification.Builder(this, "run")
            .setSmallIcon(R.drawable.ic_app)
            .setContentTitle(if (paused) "망가렌즈 일시정지됨" else "망가렌즈 번역 중")
            .setContentText(if (hidden) "누르면 버튼이 다시 나타나요 · 펼치면 일시정지·종료" else "화면의 버튼을 누르면 메뉴가 열려요")
            .setOngoing(true)
            // 숨긴 상태에서는 알림을 누르기만 해도 버튼이 다시 나타납니다. 평소에는 앱 설정 화면을 엽니다.
            .setContentIntent(if (hidden) pi(ACTION_SHOW, 14) else android.app.PendingIntent.getActivity(
                this, 15, Intent(this, MainActivity::class.java), android.app.PendingIntent.FLAG_IMMUTABLE))
            .addAction(action(if (paused) "다시 시작" else "일시정지", pi(ACTION_TOGGLE, 11)))
        if (hidden) b.addAction(action("버튼 보이기", pi(ACTION_SHOW, 12)))
        b.addAction(action("종료", pi(ACTION_STOP, 13)))
        return b.build()
    }

    private fun refreshNotification() {
        runCatching { getSystemService(NotificationManager::class.java).notify(1, buildNotification()) }
    }

    // ---------- 떠 있는 버튼의 메뉴: 누르면 옆으로 칸이 펼쳐집니다 ----------
    private var menu: View? = null
    private val hideMenu = Runnable { closeMenu() }

    private fun menuRect(): Rect? {
        val lp = menu?.layoutParams as? WindowManager.LayoutParams ?: return null
        return Rect(lp.x, lp.y, lp.x + lp.width, lp.y + lp.height).apply { inset(-dp(6), -dp(6)) }
    }

    private fun closeMenu() {
        handler.removeCallbacks(hideMenu)
        val v = menu ?: return
        menu = null
        v.animate().alpha(0f).setDuration(140).withEndAction { runCatching { wm.removeView(v) } }.start()
    }

    private fun toggleMenu() {
        if (menu != null) { closeMenu(); return }
        val btn = button ?: return
        val blp = btn.layoutParams as WindowManager.LayoutParams
        val blue = Color.parseColor("#007AFF")
        fun item(label: String, color: Int, onTap: () -> Unit) = TextView(this).apply {
            text = label
            textSize = 15f
            setTextColor(color)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(18), 0, dp(18), 0)
            pressable()
            setOnClickListener { onTap() }
        }
        val bar = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val edge = rounded(Color.argb(0x22, 0, 0, 0), 26)
            val fill = rounded(Color.WHITE, 26)
            background = android.graphics.drawable.LayerDrawable(arrayOf(edge, fill)).apply { setLayerInset(1, 1, 1, 1, 1) }
            elevation = dp(8).toFloat()
            addView(item(if (paused) "▶  다시 시작" else "Ⅱ  일시정지", blue) { closeMenu(); setPaused(!paused) },
                android.widget.LinearLayout.LayoutParams(-2, -1))
            addView(View(this@OverlayService).apply { setBackgroundColor(Color.parseColor("#D8D8DC")) },
                android.widget.LinearLayout.LayoutParams(1, dp(24)))
            addView(item("버튼 숨기기", Color.parseColor("#3C3C43")) { closeMenu(); hideButton() },
                android.widget.LinearLayout.LayoutParams(-2, -1))
        }
        bar.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
        val w = bar.measuredWidth
        val h = dp(52)
        val screenW = wm.maximumWindowMetrics.bounds.width()
        // 버튼이 화면 왼쪽에 있으면 오른쪽으로, 오른쪽에 있으면 왼쪽으로 펼칩니다.
        val toRight = blp.x + blp.width / 2 < screenW / 2
        val lp = params(w, h).apply {
            x = (if (toRight) blp.x + blp.width + dp(8) else blp.x - w - dp(8)).coerceIn(0, maxOf(0, screenW - w))
            y = blp.y + (blp.height - h) / 2
        }
        bar.alpha = 0f
        bar.translationX = (if (toRight) -dp(14) else dp(14)).toFloat()
        wm.addView(bar, lp)
        bar.animate().alpha(1f).translationX(0f).setDuration(200)
            .setInterpolator(android.view.animation.DecelerateInterpolator()).start()
        menu = bar
        handler.postDelayed(hideMenu, 4000)
    }

    private fun hideButton() {
        button?.let { runCatching { wm.removeView(it) } }
        button = null
        refreshNotification()
        toast("버튼을 숨겼어요. 알림창에서 일시정지·버튼 보이기·종료를 할 수 있어요")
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
            var sigFrame: Bitmap? = null
            var sigCache: IntArray? = null
            var beat = 0L
            mlog("loop 시작 mode=$mode lang=$lang")
            while (isActive) {
              try {
                delay(150)
                if (SystemClock.elapsedRealtime() - beat > 5000) {
                    beat = SystemClock.elapsedRealtime()
                    mlog("상태: frame=${frame?.let { "${it.width}x${it.height}" }} stable=$stable done=${done != null} paused=$paused bubbles=${bubbleViews.size} next=${nextRequest - beat}")
                }
                // 시작 직후 첫 화면이 안 들어오는 경우를 대비합니다. 화면이 안 바뀌면 캡처가 멈춰 있을 수 있어서, 프레임이 없으면 캡처를 다시 연결합니다.
                if (frame == null && SystemClock.elapsedRealtime() - readerAttachedAt > 8000) {
                    runCatching { attachReader() }
                    if (SystemClock.elapsedRealtime() - startedAt > 4000) toast("화면을 가져오는 중이에요…")
                }
                if (reset) {
                    reset = false
                    done = null
                    stable = 0
                    nextRequest = 0L
                    staleCount = 0
                    if (force && bubbleItems.isNotEmpty()) oldBubbles.addAll(bubbleItems) else clearOverlay()
                }
                if (MainActivity.isVisible) {
                    if (bubbleViews.isNotEmpty()) clearOverlay()
                    previous = null
                    done = null
                    stable = 0
                    continue
                }
                val visibleFrame = frame ?: continue
                // 화면이 그대로면 같은 프레임이므로 다시 계산하지 않습니다. 계산은 UI 스레드 밖에서 합니다.
                val now = if (visibleFrame === sigFrame && sigCache != null) sigCache!! else
                    withContext(Dispatchers.Default) { signature(visibleFrame) }.also { sigFrame = visibleFrame; sigCache = it }
                val moving = previous?.let { changed(it, now, visibleFrame.width, visibleFrame.height) } ?: true
                previous = now
                // 페이지가 넘어가면 대부분의 칸이 바뀝니다. 고해상도 로딩 같은 작은 변화는 같은 페이지로 봅니다.
                // 페이지를 넘기면 보통 절반 넘는 칸이 바뀝니다. 광고·로딩·안내 칩 같은 작은 변화로 번역을 지우지 않도록 25%를 기준으로 합니다.
                val ratio = done?.let { changeRatio(it, now, visibleFrame.width, visibleFrame.height) }
                // Keep the last translated frame as the anchor: small scrolls accumulate.
                val fresh = ratio == null || ratio > 0.12f
                // 화면이 넘어가면 이전 번역을 바로 지웁니다.
                if (fresh && bubbleViews.isNotEmpty() && oldBubbles.isEmpty()) {
                    mlog("CLEAR 화면 바뀜 ${"%.2f".format(ratio ?: 1f)} 말풍선 ${bubbleViews.size}개")
                    clearOverlay()
                    done = null
                    stable = 0
                    continue
                }
                stable = if (moving) 0 else stable + 1
                // 화면이 멈췄고 새 내용일 때만 번역합니다.
                if (stable < 1 || !fresh || SystemClock.elapsedRealtime() < nextRequest) continue

                // 1) 이미 번역한 페이지면 요청 없이 바로 보여줍니다.
                val hit = cache.firstOrNull { it.lang == lang && it.mode == mode && it.width == visibleFrame.width && it.height == visibleFrame.height && !changed(it.sig, now, visibleFrame.width, visibleFrame.height, 0.015f) }
                if (hit != null && !force) {
                    hit.bubbles.forEach { runCatching { addBubble(it) } }
                    done = now
                    toast("저장해 둔 번역을 보여줬어요 · 요청 없음")
                    continue
                }
                val engine = cloud ?: continue
                val shot = captureOriginal()
                if (shot == null || MainActivity.isVisible) {
                    nextRequest = SystemClock.elapsedRealtime() + 500
                    continue
                }
                val crop = cropRect(shot)
                val originalSignature = if (shot === visibleFrame) now else
                    withContext(Dispatchers.Default) { signature(shot) }
                val forced = force
                force = false
                nextRequest = SystemClock.elapsedRealtime() + 2000
                button?.text = "…"
                try {
                  coroutineScope {
                    // 번역하는 동안 페이지가 넘어가면, 기다리지 않고 바로 이 번역을 멈추고 새 페이지로 넘어갑니다.
                    val watcher = launch {
                        var checked: Bitmap? = null
                        var changedFrames = 0
                        while (true) {
                            delay(350)
                            if (MainActivity.isVisible) throw Stale()
                            val latest = frame ?: continue
                            if (latest === checked || latest === shot) continue
                            checked = latest
                            val sig = withContext(Dispatchers.Default) { signature(latest) }
                            val r = changeRatio(originalSignature, sig, shot.width, shot.height)
                            changedFrames = if (r > 0.18f) changedFrames + 1 else 0
                            if (changedFrames >= 2) { mlog("STALE 번역 중 화면 바뀜 ${"%.2f".format(r)}"); throw Stale() }
                        }
                    }
                  try {
                  try {
                    val started = SystemClock.elapsedRealtime()
                    var count = 0
                    var ocrMs = -1L
                    var firstMs = -1L
                    val collected = mutableListOf<Bubble>()

                    // 2) 기기에서 글자를 찾습니다. 빠름·정확 모드는 글자 인식과 번역 요청을 동시에 시작해 시간을 줄입니다.
                    //    자동 모드는 글자 인식 결과로 빈 페이지를 건너뛰고 모델을 고르기 때문에 먼저 합니다.
                    val local = offline
                    var canCache = true
                    val useOffline = mode == "offline" ||
                        (local != null && (!engine.hasUsable() || engine.nextAvailable() > SystemClock.elapsedRealtime()))
                    val parallel = !useOffline && (mode == "fast" || mode == "quality")
                    liveItems = null
                    scope.launch { engine.preEncode(shot, crop) } // 글자 인식과 동시에 이미지를 미리 압축
                    scope.launch { engine.warmUp() } // 서버 연결도 미리 열어 둡니다
                    // 페이지가 넘어가 이 번역이 취소되면 글자 인식도 같이 멈추도록, 이 번역의 하위 작업으로 둡니다.
                    // 글자 인식을 두 번에 나눕니다: ① 화면 전체를 빠르게 한 번 읽어 바로 번역 요청을 시작하고,
                    // ② 작은 글씨까지 확대해 읽는 정밀 인식은 그동안 뒤에서 돌려, 말풍선 위치 맞추기와 빠진 글자 보충에 씁니다.
                    suspend fun read(quick: Boolean): List<OcrItem>? = try {
                        withContext(Dispatchers.Default) { scanner?.scan(shot, crop, quick) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        toast("글자 인식 실패: ${e.javaClass.simpleName} ${e.message}")
                        null
                    }
                    val ocrJob = async {
                        read(true).also {
                            if (liveItems == null) liveItems = it
                            ocrMs = SystemClock.elapsedRealtime() - started
                            mlog("OCR(빠른) ${it?.size ?: 0}개 ${ocrMs}ms")
                            it?.forEachIndexed { i, o -> mlog("OCR#${i + 1} '${o.source}' [${o.furigana}] ${o.box.toShortString()} g=${o.glyph} v=${o.vertical}") }
                        }
                    }
                    val fullJob = async {
                        ocrJob.join() // 같은 인식기를 쓰므로 빠른 인식이 끝난 뒤 시작합니다
                        read(false).also {
                            if (it != null) liveItems = it
                            mlog("OCR(정밀) ${it?.size ?: 0}개 ${SystemClock.elapsedRealtime() - started}ms")
                            it?.forEachIndexed { i, o -> mlog("OCR+#${i + 1} '${o.source}' [${o.furigana}] ${o.box.toShortString()} g=${o.glyph}") }
                        }
                    }
                    var items: List<OcrItem>? = null
                    if (!parallel) {
                        items = ocrJob.await()
                        // 빠른 인식에서 글자가 없으면 정밀 인식 결과까지 보고 판단합니다. (작은 글씨만 있는 장면)
                        if (items != null && items.isEmpty()) items = fullJob.await()
                        if (items != null && items.isEmpty() && !forced && (useOffline || !engine.hasVisionUsable())) {
                            done = originalSignature
                            toast("글자를 찾지 못해 건너뛰었어요 · 요청 없음\n(버튼을 길게 누르면 강제로 번역해요)")
                            return@coroutineScope
                        }
                    }
                    // 그림을 보지 못하는 번역(다른 서비스·오프라인)은 글자 인식 결과가 전부라서 정밀 인식 결과를 씁니다.
                    val itemsOf: suspend () -> List<OcrItem> = { (fullJob.await() ?: ocrJob.await()).orEmpty() }
                    val tier = when (mode) {
                        "fast" -> Tier.LIGHT
                        "quality" -> Tier.STRONG
                        else -> if (items != null) OcrScanner.tierFor(items, lang) else Tier.STRONG
                    }
                    val scene = if (mode == "auto") (if (tier == Tier.LIGHT) "단순한 장면" else "복잡한 장면") else ""

                    var recovering = false
                    // Coverage is directional: a tiny overlap with a neighbouring bubble is not a translation.
                    fun covers(bubble: Bubble, item: OcrItem): Boolean {
                        val area = item.box.width().toLong() * item.box.height()
                        return area > 0 && bubble.box.contains(item.box.centerX(), item.box.centerY()) &&
                            overlapArea(item.box, bubble.box) * 10 >= area * 8 && sourceMatches(bubble.source, item.source)
                    }
                    fun covered(item: OcrItem) = collected.any { covers(it, item) }
                    val sink: suspend (Bubble) -> Unit = sink@{ raw ->
                        // 모델이 알려 준 위치는 약간 어긋날 수 있어서, 기기가 찾은 글자 영역까지 넓혀 원문이 삐져나오지 않게 합니다.
                        val bubble = snap(raw, liveItems)
                        if (oldBubbles.isNotEmpty()) {
                            val same = bubbleItems.indexOfFirst { it in oldBubbles && sameText(it.text, bubble.text) &&
                                sourceMatches(bubble.source, it.source) &&
                                (heavyOverlap(it.box, bubble.box) || near(it.box, bubble.box, 1.0)) }
                            if (same >= 0) {
                                // 번역이 같으면 그대로 둡니다. (다시 그리지 않음)
                                val kept = bubbleItems[same]
                                bubbleViews[same].visibility = View.VISIBLE
                                oldBubbles.remove(kept)
                                collected.add(kept)
                                count++
                                if (firstMs < 0) firstMs = SystemClock.elapsedRealtime() - started
                                mlog("KEEP '${kept.text}'")
                                return@sink
                            }
                            // 같은 자리의 번역이 달라졌으면 옛것을 지우고 새것으로 바꿉니다.
                            bubbleItems.indices.filter { bubbleItems[it] in oldBubbles && heavyOverlap(bubbleItems[it].box, bubble.box) }
                                .sortedDescending().forEach { i ->
                                    mlog("CHANGE '${bubbleItems[i].text}' -> '${bubble.text}'")
                                    oldBubbles.remove(bubbleItems[i])
                                    removeBubbleAt(i)
                                }
                        }
                        // 화면의 상당 부분을 덮는 비정상적으로 큰 상자는 그리지 않습니다.
                        val tooBig = bubble.box.width().toLong() * bubble.box.height() > 0.18 * shot.width * shot.height
                        var dupAt = if (tooBig) -1 else if (!recovering) duplicateOf(bubble) else bubbleItems.indexOfFirst { existing ->
                            val area = bubble.box.width().toLong() * bubble.box.height()
                            val existingArea = existing.box.width().toLong() * existing.box.height()
                            val overlap = overlapArea(existing.box, bubble.box)
                            area > 0 && existingArea > 0 && overlap * 10 >= area * 8 &&
                                overlap * 10 >= existingArea * 6
                        }
                        if (recovering && dupAt >= 0) {
                            val existing = bubbleItems[dupAt]
                            val detected = liveItems.orEmpty()
                            if (detected.any { covers(bubble, it) && !covered(it) } &&
                                detected.none { covers(existing, it) && !covers(bubble, it) }) {
                                collected.remove(existing)
                                removeBubbleAt(dupAt)
                                count--
                                dupAt = -1
                            }
                        }
                        if (tooBig) mlog("SKIP 너무 큼 '${bubble.text}' ${bubble.box.toShortString()}")
                        else if (dupAt >= 0) mlog("SKIP 중복 '${bubble.text}' ~ '${bubbleItems[dupAt].text}'")
                        if (!tooBig && dupAt < 0) {
                            mlog("ADD '${bubble.text}' ${bubble.box.toShortString()} g=${bubble.glyph} v=${bubble.vertical} (모델 ${raw.box.toShortString()})")
                            try {
                                addBubble(bubble)
                                count++
                                if (firstMs < 0) firstMs = SystemClock.elapsedRealtime() - started
                                collected.add(bubble)
                            } catch (e: Exception) {
                                toast("표시 오류: ${e.javaClass.simpleName} ${e.message}")
                            }
                        }
                    }

                    // 3) 번역: 온라인 모델을 장면에 맞게 고르고, 한도가 다 차면 오프라인으로 넘어갑니다.
                    var label = ""
                    var trail = ""
                    if (useOffline) {
                        if (local == null) throw ApiException(404, "오프라인 모델이 없어요. 앱에서 먼저 받아 주세요")
                        label = "오프라인(Gemma 4)"
                        local.translate(itemsOf(), sink)
                    } else {
                        try {
                            engine.translate(shot, crop, itemsOf, tier, sink, hints = items)
                            label = engine.lastModel
                            trail = engine.lastTrail
                            canCache = engine.lastRequestComplete
                        } catch (e: ApiException) {
                            val fallback = itemsOf()
                            if ((e.code == 429 || e.code == 401 || e.code == 599) && local != null && !fallback.isNullOrEmpty()) {
                                toast(if (e.code == 599) "인터넷이 불안정해서 오프라인 번역으로 바꿉니다" else "무료 한도를 다 써서 오프라인 번역으로 바꿉니다")
                                clearOverlay()
                                collected.clear()
                                count = 0
                                label = "오프라인(Gemma 4)"
                                local.translate(fallback, sink)
                            } else throw e
                        }
                    }
                    // 4) 모델이 빠뜨린 글자가 없는지 기기가 찾은 글자와 대조해, 빠진 곳만 다시 번역합니다.
                    // 빠진 글자 찾기와 상자 넓히기는 작은 글씨까지 읽은 정밀 인식 결과로 합니다.
                    val precise = fullJob.await().orEmpty()
                    val quick = ocrJob.await().orEmpty()
                    val ready = precise + quick.filter { first ->
                        precise.none { better ->
                            val area = first.box.width().toLong() * first.box.height()
                            overlapArea(first.box, better.box) * 10 >= area * 8 &&
                                sourceMatches(better.source, first.source)
                        }
                    }
                    liveItems = ready
                    // Never hide an unverified neighbouring line by merely expanding a translated box.
                    // Reconcile every OCR candidate, including short lines, in bounded batches.
                    val candidates = ready
                    recovering = true
                    try {
                        // A detector cannot recover text that it never detected. Independently inspect
                        // overlapping high-resolution regions, even when full-page OCR reported zero.
                        if (!useOffline && mode != "fast" && !engine.mock && engine.hasVisionUsable()) {
                            val tiles = if (crop.height() >= crop.width()) {
                                val mid = crop.centerY()
                                val pad = crop.height() / 8
                                listOf(Rect(crop.left, crop.top, crop.right, mid + pad),
                                    Rect(crop.left, mid - pad, crop.right, crop.bottom))
                            } else {
                                val mid = crop.centerX()
                                val pad = crop.width() / 8
                                listOf(Rect(crop.left, crop.top, mid + pad, crop.bottom),
                                    Rect(mid - pad, crop.top, crop.right, crop.bottom))
                            }
                            for ((index, tile) in tiles.withIndex()) {
                                if (!engine.hasVisionUsable()) {
                                    canCache = false
                                    break
                                }
                                val before = collected.size
                                try {
                                    engine.translate(shot, tile, { emptyList() }, Tier.STRONG, sink,
                                        maxTries = 2, visionOnly = true)
                                    canCache = canCache && engine.lastRequestComplete
                                    mlog("VISION_TILE index=${index + 1} added=${collected.size - before}")
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    canCache = false
                                    mlog("VISION_TILE failed ${e.javaClass.simpleName}")
                                }
                            }
                        }
                        for (pass in 0 until 2) {
                            val pending = candidates.filterNot(::covered)
                            if (pending.isEmpty()) break
                            mlog("COVERAGE pass=${pass + 1} pending=${pending.size} total=${candidates.size}")
                            for (batch in pending.chunked(if (pass == 0) 8 else 3)) {
                                val pick = batch.filterNot(::covered)
                                if (pick.isEmpty()) continue
                                try {
                                    if (label == "오프라인(Gemma 4)" && local != null) {
                                        local.translate(pick, sink)
                                    } else {
                                        engine.translate(shot, crop, { pick }, Tier.STRONG, sink,
                                            hybridOnly = true, maxTries = 3, hints = pick)
                                    }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Stale) {
                                    throw e
                                } catch (e: Exception) {
                                    mlog("COVERAGE recovery failed ${e.javaClass.simpleName}")
                                }
                                if (label != "오프라인(Gemma 4)" && local != null && pass == 1) {
                                    val remaining = pick.filterNot(::covered)
                                    if (remaining.isNotEmpty()) {
                                        try { local.translate(remaining, sink) }
                                        catch (e: CancellationException) { throw e }
                                        catch (e: Exception) { mlog("COVERAGE local fallback failed ${e.javaClass.simpleName}") }
                                    }
                                }
                            }
                        }
                    } finally { recovering = false }
                    val unresolved = candidates.count { !covered(it) }
                    mlog("COVERAGE total=${candidates.size} unresolved=$unresolved")
                    if (oldBubbles.isNotEmpty()) {
                        // 새 결과에 없는 옛 말풍선만 지웁니다.
                        bubbleItems.indices.filter { bubbleItems[it] in oldBubbles }.sortedDescending().forEach { removeBubbleAt(it) }
                        oldBubbles.clear()
                    }
                    done = originalSignature
                    staleCount = 0
                    if (canCache && collected.isNotEmpty() && unresolved == 0) {
                        cache.addFirst(Cached(lang, mode, shot.width, shot.height, originalSignature, collected.toList()))
                        while (cache.size > 6) cache.removeLast()
                    }
                    toast("$label · ${if (scene.isEmpty()) "" else "$scene · "}말풍선 ${count}개 · ${(SystemClock.elapsedRealtime() - started) / 100 / 10.0}초" +
                        "\n글자 인식 ${if (ocrMs < 0) "-" else "${ocrMs / 100 / 10.0}초"} · 첫 말풍선 ${if (firstMs < 0) "-" else "${firstMs / 100 / 10.0}초"}" +
                        // 앞 모델이 실패해 다음 모델로 넘어갔다면 그 이유를 보여줍니다. (429=한도, 503=서버 혼잡, 시간초과 등)
                        (if (trail.contains("→")) "\n시도: $trail" else "") +
                        (if (unresolved > 0) "\n미확인 OCR 영역 ${unresolved}개 · 길게 눌러 다시 번역" else ""))
                } catch (e: Stale) {
                    staleCount++
                    if (staleCount >= 2) toast("화면이 멈추면 새 장면을 번역해요")
                    clearOverlay()
                    done = null
                    nextRequest = SystemClock.elapsedRealtime() + 1000
                } catch (e: CancellationException) {
                    throw e
                } catch (e: ApiException) {
                    when (e.code) {
                        429 -> {
                            val wait = ((engine.nextAvailable() - SystemClock.elapsedRealtime()) / 60000).coerceAtLeast(1)
                            toast(if (wait > 100000) "지금 쓸 수 있는 모델이 없어요" else
                                "모든 무료 모델의 한도를 사용했어요. 약 ${wait / 60}시간 ${wait % 60}분 뒤 자동으로 이어갑니다")
                            nextRequest = minOf(engine.nextAvailable(), SystemClock.elapsedRealtime() + 600000)
                                .coerceAtLeast(SystemClock.elapsedRealtime() + 20000)
                        }
                        401, 404 -> {
                            toast(e.message ?: "설정을 확인해 주세요")
                            setPaused(true)
                        }
                        599 -> {
                            toast("인터넷 연결이 불안정해요. 잠시 뒤 다시 시도할게요")
                            nextRequest = SystemClock.elapsedRealtime() + 4000
                        }
                        else -> {
                            toast("번역 서버 오류 ${e.code}: ${e.message}")
                            nextRequest = SystemClock.elapsedRealtime() + 15000
                        }
                    }
                } catch (e: java.io.IOException) {
                    toast("인터넷 연결이 불안정해요. 잠시 뒤 다시 시도할게요")
                    nextRequest = SystemClock.elapsedRealtime() + 4000
                } catch (e: Exception) {
                    toast("번역 실패: ${e.javaClass.simpleName} ${e.message}")
                    nextRequest = SystemClock.elapsedRealtime() + 15000
                } finally {
                    // 다시 번역이 도중에 끝나도(오류·취소) 옛 말풍선 표시는 남기되, 비교 대기 상태는 풉니다.
                    oldBubbles.clear()
                    // 키 오류 같은 알림은 결과 메시지와 함께 보여줍니다.
                    runCatching {
                        val st = engine.saveState()
                        val p = getSharedPreferences("models", MODE_PRIVATE)
                        if (st != p.getString("state", "")) p.edit().putString("state", st).putLong("at", System.currentTimeMillis()).apply()
                    }
                    val notes = engine.takeNotices()
                    if (notes.isNotEmpty()) toast(notes.joinToString("\n") + "\n" + lastStatus)
                    button?.text = if (paused) "▶" else "Ⅱ"
                }
                  } finally { watcher.cancel() }
                  }
                } catch (e: Stale) {
                    // 번역 도중 페이지가 넘어감: 이전 말풍선을 지우고 바로 새 페이지를 시작합니다.
                    staleCount++
                    clearOverlay()
                    done = null
                    nextRequest = SystemClock.elapsedRealtime() + 300
                    button?.text = if (paused) "▶" else "Ⅱ"
                }
              } catch (e: CancellationException) {
                throw e
              } catch (e: Exception) {
                // 예상 못 한 오류로 번역 루프가 조용히 멈추는 일이 없게 합니다.
                toast("내부 오류: ${e.javaClass.simpleName} ${e.message}")
                button?.text = if (paused) "▶" else "Ⅱ"
                delay(1500)
              }
            }
        }
    }

    private fun snap(b: Bubble, items: List<OcrItem>?): Bubble {
        if (items.isNullOrEmpty()) return b
        val area = Rect(b.box).apply { inset(-b.box.width() / 10, -b.box.height() / 10) }
        val near = items.filter {
            area.contains(it.box.centerX(), it.box.centerY()) &&
                sourceMatches(b.source, it.source, allowRecognitionErrors = true)
        }
        if (near.isEmpty()) return b
        // 이웃한 다른 말풍선의 글자까지 합쳐져 상자가 커지지 않게, 모델이 가리킨 곳과 가장 많이 겹치는 한 덩어리만 씁니다.
        val groups = OcrScanner.clusters(near)
        fun unionOf(c: List<OcrItem>) = Rect(c[0].box).also { u -> c.forEach { u.union(it.box) } }
        val best = groups.maxBy { c ->
            val u = unionOf(c)
            if (u.intersect(b.box)) u.width().toLong() * u.height() else 0L
        }
        // 후리가나 때문에 줄 사이가 벌어져 한 말풍선이 여러 덩어리로 나뉜 경우, 모델 상자 안에 중심이 있는 덩어리는 모두 함께 덮습니다.
        val inside = groups.filter { c -> c === best || unionOf(c).let { b.box.contains(it.centerX(), it.centerY()) } }.flatten()
        // 원문 글자가 있는 자리만 정확히 덮습니다. 모델이 준 위치가 훨씬 넓으면 그림을 가리지 않게 글자 영역을 씁니다.
        val union = Rect(inside[0].box)
        inside.forEach { union.union(it.box) }
        val modelArea = b.box.width().toLong() * b.box.height()
        val textArea = union.width().toLong() * union.height()
        // 글자 인식이 일부만 읽었다고 보이면(모델 상자의 30% 미만) 모델이 알려 준 상자를 그대로 씁니다.
        val pageArea = (frame?.width ?: 1080).toLong() * (frame?.height ?: 2400)
        if (textArea * 10 < modelArea && modelArea < pageArea / 10) return b
        if (modelArea <= textArea * 1.6) union.union(b.box)
        val glyphs = inside.map { it.glyph }.sorted()
        return b.copy(box = union, glyph = glyphs[glyphs.size / 2],
            vertical = inside.count { it.vertical } * 2 > inside.size, background = inside[0].background)
    }

    private fun setPaused(value: Boolean) {
        paused = value
        refreshNotification()
        button?.text = if (value) "▶" else "Ⅱ"
        button?.let { v ->
            // 상태가 바뀔 때 톡 튀어 오르는 반응
            v.scaleX = 0.9f
            v.scaleY = 0.9f
            v.animate().scaleX(1f).scaleY(1f).setDuration(260).setInterpolator(android.view.animation.OvershootInterpolator(1.2f)).start()
        }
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
            background = floatingBackground()
            elevation = dp(8).toFloat()
        }
        val lp = params(dp(56), dp(56)).apply { x = dp(12); y = dp(200) }
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        var downAt = 0L
        view.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; startX = lp.x; startY = lp.y; moved = false
                    downAt = SystemClock.elapsedRealtime()
                    view.animate().scaleX(0.9f).scaleY(0.9f).setDuration(100).start()
                }
                MotionEvent.ACTION_MOVE -> {
                    val mx = e.rawX - downX
                    val my = e.rawY - downY
                    if (abs(mx) > dp(8) || abs(my) > dp(8)) moved = true
                    if (moved) {
                        closeMenu()
                        lp.x = startX + mx.toInt()
                        lp.y = startY + my.toInt()
                        wm.updateViewLayout(view, lp)
                    }
                }
                MotionEvent.ACTION_CANCEL -> view.animate().scaleX(1f).scaleY(1f).setDuration(300).setInterpolator(android.view.animation.OvershootInterpolator(1.2f)).start()
                MotionEvent.ACTION_UP -> if (!moved) {
                    view.animate().scaleX(1f).scaleY(1f).setDuration(380).setInterpolator(android.view.animation.OvershootInterpolator(1.2f)).start()
                    if (SystemClock.elapsedRealtime() - downAt > 600) {
                        // 길게 누르면 이 장면을 강제로 번역합니다. (글자를 못 찾은 장면용)
                        force = true
                        reset = true
                        if (paused) setPaused(false)
                        toast("이 장면을 강제로 번역해요")
                    } else toggleMenu()
                }
            }
            if (e.action == MotionEvent.ACTION_UP && moved) {
                view.animate().scaleX(1f).scaleY(1f).setDuration(300).setInterpolator(android.view.animation.OvershootInterpolator(1.2f)).start()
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
        bubbleItems.add(bubble)
        // 버튼이 말풍선에 가려지지 않게 맨 위로 올립니다.
        button?.let {
            val blp = it.layoutParams
            wm.removeView(it)
            wm.addView(it, blp)
        }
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
        val step = dp(6)
        // 원문에서 멀리 떨어진 곳에 번역이 뜨면 안 되므로, 말풍선 크기의 1/3 이내에서만 옮겨 봅니다.
        // 그 안에서 빈자리가 없으면 겹치더라도 원문 위에 그대로 둡니다.
        val maxShift = maxOf(dp(10), minOf(w, h) / 3)
        best = clamp(want)
        for (i in 1..30) {
            val d = i * step
            if (d > maxShift) break
            for ((dx, dy) in listOf(0 to d, 0 to -d, d to 0, -d to 0, d to d, -d to d, d to -d, -d to -d)) {
                val r = clamp(Rect(want).apply { offset(dx, dy) })
                val c = cost(r)
                if (c < bestCost || (c == bestCost && c > 0 && abs(dx) + abs(dy) < abs(best.left - want.left) + abs(best.top - want.top))) {
                    best = r; bestCost = c
                }
                if (c == 0L) return best
            }
        }
        // 조금 옮겨도 여전히 많이 겹치면 옮기지 않고 원래 자리를 씁니다.
        return if (bestCost * 4 > w.toLong() * h) clamp(want) else best
    }

    private fun clearOverlay() {
        bubbleViews.forEach { wm.removeView(it) }
        bubbleViews.clear()
        bubbleRects.clear()
        bubbleItems.clear()
        oldBubbles.clear()
    }

    // 토스트는 금방 사라져서, 상태를 화면 위쪽에 잠시 띄웁니다. (터치는 통과)
    private var chip: TextView? = null
    private val hideChip = Runnable {
        chip?.let { v ->
            v.animate().alpha(0f).translationY(-dp(8).toFloat()).setDuration(240)
                .withEndAction { runCatching { wm.removeView(v) } }.start()
        }
        chip = null
    }

    private fun toast(s: String) {
        mlog("TOAST $s")
        lastStatus = s
        handler.removeCallbacks(hideChip)
        val view = chip ?: TextView(this).apply {
            textSize = 12f
            setTextColor(Color.WHITE)
            background = chipBackground()
            setPadding(dp(14), dp(8), dp(14), dp(8))
            maxLines = 4
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                PixelFormat.TRANSLUCENT
            ).apply { gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL; y = dp(6) }
            wm.addView(this, lp)
            chip = this
            alpha = 0f
            translationY = -dp(10).toFloat()
            animate().alpha(1f).translationY(0f).setDuration(260).setInterpolator(android.view.animation.DecelerateInterpolator()).start()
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
        running = false
        scope.cancel()
        if (projection != null) stopCapture()
        handler.removeCallbacks(hideChip)
        chip?.let { runCatching { wm.removeView(it) } }
        chip = null
        scanner?.close()
        offline?.close()
        captureThread.quitSafely()
        super.onDestroy()
    }
}
