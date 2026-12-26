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
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlin.math.abs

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

    private val engine = GeminiPages { mlog(it) }
    private var offline: OfflineTranslator? = null
    private var offlinePath: String? = null
    private var finder: TextFinder? = null
    private var finderLang = ""
    private var lang = "ja"
    private var mode = "auto"
    private var mock = false
    private var callback: MediaProjection.Callback? = null
    private var reset = false // 설정이 바뀌었거나 강제 번역을 눌렀을 때
    private var force = false
    private var button: TextView? = null
    private val bubbleViews = mutableListOf<View>()
    private val bubbleRects = mutableListOf<Rect>()
    private val bubbleItems = mutableListOf<Bubble>()
    private var reader: ImageReader? = null
    @Volatile private var frame: Bitmap? = null
    private var loop: Job? = null
    private var startedAt = 0L
    private var frameCheckedAt = 0L

    // 이미 번역한 페이지는 저장해 두었다가, 다시 보면 요청 없이 바로 보여줍니다.
    private class Cached(val key: String, val width: Int, val height: Int, val sig: IntArray, val bubbles: List<Bubble>)
    private val cache = ArrayDeque<Cached>()
    private var paused = false
    // 다시 물어봤지만 만화 글자가 아니었던 줄(사이트 로고·메뉴 등). 다음 페이지에서 또 묻지 않습니다.
    private val notComic = LinkedHashSet<String>()
    private fun norm(s: String) = s.filter { it.isLetterOrDigit() }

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
        mock = prefs.getString("e2e_mock", "") == "1"
        val glossary = prefs.getString("glossary", "").orEmpty()
        engine.lang = lang
        engine.mode = mode
        engine.glossary = glossary
        // 키는 줄바꿈·공백·쉼표로 여러 개 적을 수 있습니다. 앞의 키부터 쓰고, 한도가 차면 다음 키로 넘어갑니다.
        engine.keys = prefs.getString("key", "").orEmpty().split(Regex("[\\s,;]+")).filter { it.length > 8 }.distinct()
        if (finder == null || finderLang != lang) {
            finder?.close()
            finder = TextFinder(lang).also { f -> scope.launch(Dispatchers.Default) { f.warmUp() } }
            finderLang = lang
        }
        val path = modelPath(prefs)
        if (path != offlinePath) {
            offline?.close()
            offline = path?.let { OfflineTranslator(this, it) }
            offlinePath = path
        }
        offline?.let { it.lang = lang; it.glossary = glossary }
        if (mode != "offline") offline?.unload()
        else offline?.let { local ->
            scope.launch {
                toast("오프라인 모델을 불러오는 중이에요…")
                try { local.warmUp(); toast("오프라인 모델 준비 완료") }
                catch (e: CancellationException) { throw e }
                catch (e: Throwable) { toast("오프라인 모델을 불러오지 못했어요: ${e.javaClass.simpleName} ${e.message}") }
            }
        }
        cache.clear()
        clearOverlay()
        reset = true
        if (!first) {
            val name = mapOf("auto" to "빠름", "fast" to "빠름", "quality" to "정확", "offline" to "오프라인")[mode]
            toast("설정을 적용했어요 · 모드: $name")
        }
    }

    // ---------------- 화면을 지켜보다가, 새 장면에서 멈추면 번역합니다 ----------------

    private val edgeUiWords = listOf(
        "拡大", "全画面", "移動", "ヨコ読み", "タテ読み", "コメント", "シェア",
        "次の話", "前の話", "目次", "お気に入り", "http", ".com", ".jp"
    )

    private fun isEdgeUi(l: Line, crop: Rect): Boolean {
        val margin = crop.height() / 16
        val atEdge = l.box.cy < crop.top + margin || l.box.cy > crop.bottom - margin
        return atEdge && l.box.w > l.box.h && edgeUiWords.any { l.text.contains(it, ignoreCase = true) }
    }

    private fun startLoop() {
        loop?.cancel()
        loop = scope.launch {
            var previous: IntArray? = null
            var done: IntArray? = null   // 마지막으로 번역한 화면
            var stable = 0
            var nextRequest = 0L
            var sigFrame: Bitmap? = null
            var sigCache: IntArray? = null
            var beat = 0L
            mlog("loop 시작 mode=$mode lang=$lang")
            while (isActive) {
                try {
                    delay(80)
                    if (SystemClock.elapsedRealtime() - beat > 5000) {
                        beat = SystemClock.elapsedRealtime()
                        mlog("상태: frame=${frame?.let { "${it.width}x${it.height}" }} stable=$stable done=${done != null} bubbles=${bubbleViews.size}")
                    }
                    // 첫 화면이 안 들어오면 캡처를 다시 연결합니다.
                    if (frame == null && SystemClock.elapsedRealtime() - frameCheckedAt > 1500) {
                        frameCheckedAt = SystemClock.elapsedRealtime()
                        runCatching { attachReader() }
                        if (SystemClock.elapsedRealtime() - startedAt > 4000) toast("화면을 가져오는 중이에요…")
                    }
                    if (reset) {
                        reset = false
                        done = null; stable = 0; nextRequest = 0L
                        if (!force) clearOverlay()
                    }
                    val shot = frame ?: continue
                    val now = if (shot === sigFrame && sigCache != null) sigCache!! else
                        withContext(Dispatchers.Default) { signature(shot) }.also { sigFrame = shot; sigCache = it }
                    // 화면이 꺼졌거나 거의 검은 화면이면(절전) 아무것도 하지 않고 기다립니다.
                    // 한 가지 색으로 꽉 찬 화면(로딩 중 흰 화면, 꺼진 화면)도 번역하거나 번역을 지우지 않고 기다립니다.
                    if (now.average() < 6 || blank(now)) { previous = now; continue }
                    val moving = previous?.let { changed(it, now, shot.width, shot.height) } ?: true
                    previous = now
                    // 마지막으로 번역한 화면과 12% 넘게 다르면 새 장면입니다. (스크롤이 조금씩 쌓여도 잡힙니다)
                    val ratio = done?.let { changeRatio(it, now, shot.width, shot.height) }
                    val fresh = ratio == null || ratio > 0.12f
                    if (fresh && bubbleViews.isNotEmpty() && !force) {
                        mlog("CLEAR 화면 바뀜 ${"%.2f".format(ratio ?: 1f)} 말풍선 ${bubbleViews.size}개 밝기 ${done?.average()?.toInt()}→${now.average().toInt()} frame=${System.identityHashCode(shot)}")
                        clearOverlay()
                        done = null; stable = 0; nextRequest = 0L
                    }
                    stable = if (moving) 0 else stable + 1
                    // 페이지 그림이 멈추자마자(약 0.24초 유지) 바로 번역을 시작합니다.
                    if (stable < 3 || !fresh || SystemClock.elapsedRealtime() < nextRequest) continue

                    val key = "$lang/$mode"
                    val hit = cache.firstOrNull { it.key == key && it.width == shot.width && it.height == shot.height && !changed(it.sig, now, shot.width, shot.height, 0.015f) }
                    if (hit != null && !force) {
                        hit.bubbles.forEach { runCatching { addBubble(it) } }
                        done = now
                        toast("저장해 둔 번역을 보여줬어요 · 요청 없음")
                        continue
                    }
                    val forced = force
                    force = false
                    button?.text = "…"
                    val result = try {
                        translateScene(shot, now, forced)
                    } catch (e: Stale) {
                        mlog("STALE 번역 중 화면 바뀜")
                        clearOverlay()
                        done = null
                        nextRequest = SystemClock.elapsedRealtime() + 120
                        null
                    } finally {
                        button?.text = if (paused) "▶" else "Ⅱ"
                    }
                    if (result != null) {
                        done = now
                        nextRequest = SystemClock.elapsedRealtime() + result
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    toast("내부 오류: ${e.javaClass.simpleName} ${e.message}")
                    button?.text = if (paused) "▶" else "Ⅱ"
                    delay(1500)
                }
            }
        }
    }

    /**
     * 다른 스레드에서 도는 번역 요청. 이 코루틴이 취소되면(페이지가 넘어가면) 그 요청만 바로 끊습니다.
     * 결과는 예외까지 Result로 돌려줘서, 요청 실패가 화면 전체 작업을 깨뜨리지 않게 합니다.
     */
    private suspend fun <T> blocking(block: (Call) -> T): Result<T> = coroutineScope {
        val call = Call()
        val guard = launch { try { awaitCancellation() } finally { call.cancel() } }
        try {
            withContext(Dispatchers.IO) {
                try { Result.success(block(call)) }
                catch (e: InterruptedException) { throw CancellationException("cancelled") }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { Result.failure(e) }
            }
        } finally { guard.cancel() }
    }

    private fun encode(shot: Bitmap, area: Rect, zoom: Boolean = false, split: Boolean = false): String {
        val region = Bitmap.createBitmap(shot, area.left, area.top, area.width(), area.height())
        val long = maxOf(region.width, region.height)
        // 분할 전송은 조각당 1440px(페이지 전체 약 2700px 해상도), 한 장 전송은 1800px로 맞춰 화질 손실 없이 전송 시간을 크게 줄입니다.
        val cap = if (split) 1440f else 1800f
        val scale = if (zoom) (1280f / long).coerceIn(1f, 2.5f) else minOf(1f, cap / long)
        val sent = if (scale != 1f) {
            Bitmap.createScaledBitmap(region, (region.width * scale).toInt().coerceAtLeast(1), (region.height * scale).toInt().coerceAtLeast(1), true)
        } else region
        val out = ByteArrayOutputStream(64 * 1024)
        sent.compress(Bitmap.CompressFormat.JPEG, 85, out)
        if (sent !== region) sent.recycle()
        if (region !== shot) region.recycle()
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    private fun toBubble(f: Found, shot: Bitmap): Bubble {
        val r = f.box.toRect()
        return Bubble(r, f.korean, f.glyph, f.vertical, paperColor(shot, r))
    }

    /**
     * 한 장면을 번역합니다. 돌려주는 값: 다음 번역까지 기다릴 시간(ms). 오류로 끝나도 장면은 '처리함'으로 둡니다.
     *  1) 기기 글자 인식과 Gemini 페이지 번역을 동시에 시작합니다. 번역은 도착하는 대로 하나씩 화면에 올립니다.
     *  2) 끝나면 기기가 읽은 원문 중 아직 안 덮인 줄이 있는지 보고, 있으면 그 부분만 확대해 한 번 더 번역합니다.
     */
    private suspend fun translateScene(shot: Bitmap, sig: IntArray, forced: Boolean): Long? = coroutineScope {
        val started = SystemClock.elapsedRealtime()
        val crop = cropRect(shot)
        val screen = Box(0, 0, shot.width, shot.height)
        val own = ownRects().map { it.toBox() }
        val board = Board(screen)
        // 강제 번역(길게 누름): 보이던 번역은 새 결과가 같은 자리에 올 때까지 두고, 같은 번역이면 그대로 둡니다.
        val old = if (forced) bubbleItems.toMutableList() else mutableListOf()
        if (!forced) clearOverlay()
        var firstMs = -1L
        var count = 0
        var ocrLines: List<Line> = emptyList()
        val placed = java.util.IdentityHashMap<Found, Bubble>()

        // 번역 중 페이지가 넘어가면(연속 두 화면이 18% 넘게 다름) 바로 멈춥니다.
        val watcher = launch {
            var checked: Bitmap? = null
            var changedFrames = 0
            while (true) {
                delay(220)
                val latest = frame ?: continue
                if (latest === checked || latest === shot) continue
                checked = latest
                val s = withContext(Dispatchers.Default) { signature(latest) }
                changedFrames = if (changeRatio(sig, s, shot.width, shot.height) > 0.18f) changedFrames + 1 else 0
                if (changedFrames >= 2) throw Stale()
            }
        }
        val ocr = async(Dispatchers.Default) {
            runCatching { finder?.read(shot, crop).orEmpty() }.getOrElse { mlog("OCR 실패 $it"); emptyList() }
                .filter { l -> own.none { it.overlap(l.box) * 2 > l.box.area } }
                .also { ocrLines = it; mlog("OCR ${it.size}줄 ${SystemClock.elapsedRealtime() - started}ms") }
        }
        fun lines() = ocrLines

        fun show(f: Found) {
            val keep = old.indexOfFirst { o -> o.text == f.korean && f.box.overlap(o.box.toBox()) * 2 > minOf(f.box.area, o.box.toBox().area) }
            if (keep >= 0) {
                old.removeAt(keep)
                board.shown.add(f)
                count++
                return
            }
            // 같은 자리의 옛 번역은 새 번역으로 바꿉니다.
            old.filter { o -> o.box.toBox().overlap(f.box) > 0 }.forEach { o -> bubbleItems.indexOf(o).takeIf { it >= 0 }?.let { removeBubbleAt(it) }; old.remove(o) }
            val ok = board.accept(f, lines(), own)
            if (ok == null) { mlog("SKIP '${f.korean}' ${f.box}"); return }
            board.replaced.forEach { r ->
                placed.remove(r)?.let { b -> bubbleItems.indexOf(b).takeIf { it >= 0 }?.let { removeBubbleAt(it); count-- } }
                mlog("REPLACE '${r.korean}' → '${ok.korean}'")
            }
            board.replaced.clear()
            mlog("ADD '${f.korean}' ${ok.box} v=${ok.vertical} sure=${ok.sure} (모델 ${f.box})")
            try {
                val b = toBubble(ok, shot)
                placed[ok] = b
                addBubble(b)
                count++
                if (firstMs < 0) firstMs = SystemClock.elapsedRealtime() - started
            } catch (e: Exception) { toast("표시 오류: ${e.javaClass.simpleName} ${e.message}") }
        }

        // 결과가 하나 도착할 때마다 바로 화면에 올립니다. 요청 오류는 기다렸다가 여기서 다시 던집니다.
        suspend fun stream(request: (Call, (Found) -> Unit) -> Unit) {
            val ch = Channel<Found>(Channel.UNLIMITED)
            val job = async { try { blocking { c -> request(c) { ch.trySend(it) } } } finally { ch.close() } }
            for (f in ch) show(f)
            job.await().getOrThrow()
        }

        try {
            val useOffline = mode == "offline" || (!mock && offline != null && (!engine.usable() || engine.waitMs() > 0))
            var label: String
            var recovered = 0
            var incomplete = false
            when {
                mock -> {
                    // 자동 점검(에뮬레이터) 전용: 번역 서버 없이 인식·배치·표시만 확인합니다.
                    val items = finder!!.blocks(ocr.await(), shot)
                    items.forEachIndexed { i, it -> show(Found(it.box.toBox(), it.source, "${i + 1}번 " + "가나다라마바사"[i % 7].toString().repeat(it.source.length.coerceIn(2, 12)), it.vertical, 1)) }
                    label = "점검용"
                }
                useOffline -> {
                    val local = offline ?: throw ApiException(404, "오프라인 모델이 없어요. 앱에서 먼저 받아 주세요")
                    val items = finder!!.blocks(ocr.await(), shot)
                    local.translate(items) { b -> show(Found(b.box.toBox(), "", b.text, b.vertical, 1)) }
                    label = "오프라인(Gemma 4)"
                }
                else -> {
                    val tall = crop.height() >= crop.width() * 1.3
                    stream { c, emit -> engine.pageSplit(crop.toBox(), { encode(shot, it.toRect(), split = tall) }, emit, c) }
                    label = "Gemini ${engine.lastModel.removePrefix("gemini-")}"
                    val trail = engine.lastTrail
                    // 놓친 글자: 기기가 읽었는데 번역 상자가 덮지 않은 원문 줄.
                    // 만화 밖(사이트 메뉴·제목·날짜·배너)의 글자는 모델이 일부러 뺀 것이라 다시 묻지 않습니다:
                    //  ① 번역 상자들이 있는 만화 영역 밖의 줄은 빼고  ② 전에 다시 물었는데도 번역할 게 아니었던 줄은 기억해 둡니다.
                    val all = ocr.await()
                    // 말풍선 일부 줄만 덮인 경우 상자를 넓혀 덮습니다.
                    for ((was, now) in board.absorb(all, lang)) {
                        placed.remove(was)?.let { b -> bubbleItems.indexOf(b).takeIf { it >= 0 }?.let { removeBubbleAt(it) } }
                        val b = toBubble(now, shot)
                        placed[now] = b
                        runCatching { addBubble(b) }
                        mlog("WIDEN '${now.korean}' ${was.box} → ${now.box}")
                    }
                    // (번역이 2개 이하로 적게 나왔으면 만화 영역을 가늠할 수 없으니 화면 전체를 봅니다)
                    val zone = if (board.shown.size < 3) null else
                        board.shown.map { it.box }.reduceOrNull { a, b -> a.union(b) }?.grow(shot.width / 12, shot.height / 14)
                    val missed = board.uncovered(all, lang, bubbleRects.map { it.toBox() }).filter { l ->
                        (zone == null || zone.contains(l.box.cx, l.box.cy)) && norm(l.text) !in notComic && !isEdgeUi(l, crop)
                    }
                    // 최대 두 번까지: 놓친 줄이 있는 부분을 확대해 다시 번역합니다.
                    var pending = missed
                    var round = 0
                    while (pending.isNotEmpty() && round < 2) {
                        round++
                        if (engine.waitMs() != 0L) { mlog("RECOVER 건너뜀: 모든 모델 한도"); incomplete = true; break }
                        mlog("MISSED(${round}차) ${pending.size}줄: " + pending.joinToString(" | ") { it.text })
                        val regions = Board.regions(pending, crop.toBox())
                        val before = count
                        val ok = try {
                            val hints = regions.map { r -> pending.filter { r.contains(it.box.cx, it.box.cy) }.map { it.text } }
                            stream { c, emit ->
                                val pics = regions.map { r -> java.util.concurrent.CompletableFuture.supplyAsync { Picture(encode(shot, r.toRect(), zoom = true), r) } }.map { it.join() }
                                engine.recover(pics, hints, emit, c)
                            }
                            true
                        } catch (e: ApiException) { mlog("RECOVER 실패 ${e.code} ${e.message}"); false }
                        recovered += count - before
                        mlog("RECOVER(${round}차) 영역 ${regions.size}곳 → ${count - before}개 추가")
                        if (!ok) { incomplete = true; break }
                        val sent = pending.filter { l -> regions.any { it.contains(l.box.cx, l.box.cy) } }
                        val still = board.uncovered(pending, lang, bubbleRects.map { it.toBox() })
                        // 확대해서 물었는데도 번역이 안 나온 줄은 만화 글자가 아니었던 것(로고·메뉴 등)으로 기억합니다.
                        // (요청이 실패했거나 아직 묻지 못한 줄은 기억하지 않습니다)
                        still.filter { it in sent }.forEach { notComic.add(norm(it.text)) }
                        while (notComic.size > 300) notComic.remove(notComic.first())
                        pending = still.filter { it !in sent }
                    }
                    if (pending.isNotEmpty()) incomplete = true
                    if (trail.contains("→")) label += "\n시도: $trail"
                }
            }
            // 새 결과에 없는 옛 번역은 지웁니다.
            old.forEach { o -> bubbleItems.indexOf(o).takeIf { it >= 0 }?.let { removeBubbleAt(it) } }
            // 놓친 글자를 다 처리하지 못한 페이지(한도·오류)는 저장하지 않습니다. 다음에 볼 때 다시 번역합니다.
            if (count > 0 && !incomplete) {
                cache.addFirst(Cached("$lang/$mode", shot.width, shot.height, sig, bubbleItems.toList()))
                while (cache.size > 8) cache.removeLast()
            }
            val secs = (SystemClock.elapsedRealtime() - started) / 100 / 10.0
            toast(if (count == 0) "번역할 글자가 없어요 · ${secs}초\n(버튼을 길게 누르면 다시 번역해요)" else
                "$label · 말풍선 ${count}개 · ${secs}초 (첫 말풍선 ${if (firstMs < 0) "-" else "${firstMs / 100 / 10.0}초"})" +
                    if (recovered > 0) "\n놓친 글자 ${recovered}개를 다시 찾아 번역했어요" else "")
            engine.notices.toList().takeIf { it.isNotEmpty() }?.let { engine.notices.clear(); toast(it.joinToString("\n")) }
            600L
        } catch (e: ApiException) {
            old.forEach { o -> bubbleItems.indexOf(o).takeIf { it >= 0 }?.let { removeBubbleAt(it) } }
            engine.notices.toList().takeIf { it.isNotEmpty() }?.let { engine.notices.clear(); toast(it.joinToString("\n")) }
            when (e.code) {
                429 -> {
                    val wait = engine.waitMs()
                    toast(if (wait > 3600_000L * 30) "지금 쓸 수 있는 모델이 없어요" else "무료 한도를 다 썼어요. 약 ${wait / 60000 + 1}분 뒤 자동으로 이어갑니다")
                    wait.coerceIn(15_000L, 600_000L)
                }
                401, 404 -> { toast(e.message ?: "설정을 확인해 주세요"); setPaused(true); null }
                599 -> { toast("번역 서버가 응답하지 않아요. 잠시 뒤 다시 시도할게요"); 4000L }
                else -> { toast("번역 서버 오류 ${e.code}: ${e.message}"); 15_000L }
            }
        } catch (e: java.io.IOException) {
            toast("인터넷 연결이 불안정해요. 잠시 뒤 다시 시도할게요"); 4000L
        } finally {
            watcher.cancel()
            ocr.cancel()
        }
    }

    private fun removeBubbleAt(i: Int) {
        runCatching { wm.removeView(bubbleViews[i]) }
        bubbleViews.removeAt(i)
        bubbleRects.removeAt(i)
        bubbleItems.removeAt(i)
    }

    // 말풍선이 하나 도착할 때마다 바로 화면에 올립니다. 원문 글자 영역만 덮어 그림이 최대한 보입니다.
    private fun addBubble(bubble: Bubble) {
        val view = BubbleView(this, bubble)
        val screen = wm.maximumWindowMetrics.bounds
        val box = bubble.box
        val width = view.boxWidth
        val height = view.boxHeight
        view.setOnClickListener { it.visibility = View.INVISIBLE } // 누르면 원문 보기
        val spot = place(Rect(box.centerX() - width / 2, box.centerY() - height / 2, box.centerX() + width / 2, box.centerY() + height / 2), screen.width(), screen.height())
        val lp = params(width, height).apply { x = spot.left; y = spot.top }
        wm.addView(view, lp)
        val placedRect = Rect(lp.x, lp.y, lp.x + width, lp.y + height)
        bubbleViews.add(view)
        bubbleRects.add(placedRect)
        bubbleItems.add(bubble)
        // 말풍선이 떠 있는 버튼 자리와 겹칠 때만 버튼을 맨 위로 올립니다. (매번 빼고 다시 넣으면 화면 갱신이 느려집니다)
        button?.let { btn ->
            if (buttonRect()?.let { Rect.intersects(it, placedRect) } == true) {
                val blp = btn.layoutParams
                runCatching { wm.removeView(btn); wm.addView(btn, blp) }
            }
        }
    }


    private fun clearOverlay() {
        bubbleViews.forEach { runCatching { wm.removeView(it) } }
        bubbleViews.clear()
        bubbleRects.clear()
        bubbleItems.clear()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (projection != null) { clearOverlay(); attachReader() }
    }

    override fun onDestroy() {
        running = false
        scope.cancel()
        if (projection != null) stopCapture()
        handler.removeCallbacks(hideChip)
        chip?.let { runCatching { wm.removeView(it) } }
        chip = null
        finder?.close()
        offline?.close()
        captureThread.quitSafely()
        super.onDestroy()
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
    /** 화면 거의 전체가 한 가지 밝기인지 (상태 표시줄 줄은 뺍니다) */
    private fun blank(sig: IntArray): Boolean {
        val body = sig.copyOfRange(COLS * 2, sig.size)
        val mean = body.average()
        val spread = body.count { abs(it - mean) > 18 }
        return spread * 50 < body.size // 2% 미만의 칸만 다름
    }

    private fun changeRatio(a: IntArray, b: IntArray, width: Int, height: Int): Float {
        val mx = width / COLS * 2
        val my = height / ROWS * 2
        val ignored = (bubbleRects + listOfNotNull(buttonRect(), menuRect()) +
            (if (chip != null) listOf(Rect(0, 0, 100000, dp(110))) else emptyList()))
            .map { Rect(it).apply { inset(-mx, -my) } }
        // 화면이 어두워지는 것(절전 전 화면 흐려짐)은 페이지가 바뀐 게 아닙니다: 두 화면의 평균 밝기를 맞춘 뒤 비교합니다.
        //  (밝기는 앱이 띄운 말풍선 칸을 뺀 나머지에서만 잽니다. 흰 말풍선이 평균을 바꾸면 안 됩니다)
        val cells = mutableListOf<Int>()
        for (row in 2 until ROWS) for (col in 0 until COLS) {
            val cell = Rect(col * width / COLS, row * height / ROWS, (col + 1) * width / COLS, (row + 1) * height / ROWS)
            if (ignored.none { Rect.intersects(it, cell) }) cells.add(row * COLS + col)
        }
        if (cells.isEmpty()) return 0f
        val ma = cells.sumOf { a[it] }.toDouble() / cells.size
        val mb = cells.sumOf { b[it] }.toDouble() / cells.size
        // 전체 밝기가 함께 줄어든 경우(흐려짐)만 맞춥니다. 밝기 차이가 작으면 그대로 비교합니다.
        val k = if (ma > 12 && mb > 12 && mb < ma * 0.85) ma / mb else 1.0
        val total = cells.size
        val different = cells.count { abs(a[it] - b[it] * k) > 24 }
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

    /** 앱 자신이 화면에 띄운 것(떠 있는 버튼, 안내 칩)의 자리: 이 안의 글자는 만화가 아니므로 인식·번역하지 않습니다. */
    private fun ownRects(): List<Rect> = listOfNotNull(buttonRect(), menuRect(), chip?.let { v ->
        val p = IntArray(2)
        v.getLocationOnScreen(p)
        if (v.width > 0) Rect(p[0], p[1], p[0] + v.width, p[1] + v.height).apply { inset(-dp(6), -dp(6)) } else Rect(0, 0, 100000, dp(110))
    })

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
    }}
