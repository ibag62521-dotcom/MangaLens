package com.example.mangalens

// 번역의 핵심 부분입니다. 안드로이드에 기대지 않는 순수 코틀린이라서, 같은 코드를 앱과 PC 점검 도구(tools/harness)가 함께 씁니다.
// 앱은 화면을 찍어 이미지로 넘기고, 돌아온 결과를 화면에 그리기만 합니다.

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/** 화면 좌표의 사각형 (left, top, right, bottom) */
data class Box(val l: Int, val t: Int, val r: Int, val b: Int) {
    val w get() = r - l
    val h get() = b - t
    val area get() = w.toLong().coerceAtLeast(0) * h.toLong().coerceAtLeast(0)
    val cx get() = (l + r) / 2
    val cy get() = (t + b) / 2
    fun contains(x: Int, y: Int) = x in l until r && y in t until b
    fun overlap(o: Box): Long {
        val w = minOf(r, o.r) - maxOf(l, o.l)
        val h = minOf(b, o.b) - maxOf(t, o.t)
        return if (w > 0 && h > 0) w.toLong() * h else 0L
    }
    fun union(o: Box) = Box(minOf(l, o.l), minOf(t, o.t), maxOf(r, o.r), maxOf(b, o.b))
    fun grow(dx: Int, dy: Int = dx) = Box(l - dx, t - dy, r + dx, b + dy)
    fun clip(o: Box) = Box(l.coerceIn(o.l, o.r), t.coerceIn(o.t, o.b), r.coerceIn(o.l, o.r), b.coerceIn(o.t, o.b))
    override fun toString() = "[$l,$t][$r,$b]"
}

/** 모델에 보내는 그림 한 장: JPEG(base64)과, 그 그림이 화면의 어디(area)를 찍은 것인지 */
class Picture(val jpeg: String, val area: Box)

/** 찾아서 번역한 글 덩어리 하나 (말풍선, 해설 상자, 그림 속 글씨) */
data class Found(val box: Box, val source: String, val korean: String, val vertical: Boolean, val lines: Int, val brief: Boolean = false, val sure: Boolean = false) {
    /** 원문 글자 한 개의 대략적인 크기(px). 번역 글씨 크기를 맞추는 데 씁니다. */
    val glyph get() = ((if (vertical) box.w else box.h) / lines.coerceAtLeast(1)).coerceAtLeast(8)
}

/** 기기의 글자 인식기가 찾은 줄 하나 */
data class Line(val box: Box, val text: String)

class ApiException(val code: Int, message: String) : Exception(message)

/** 모델이 응답을 도중에 멈춤(저작권 문구 인용 방지 RECITATION 등). 원문을 받아 적지 않게 해서 다시 묻습니다. */
private class Stopped(val reason: String) : Exception(reason)

// 원문 받아 적기: 평소에는 전부, 인용 방지로 멈췄을 때는 앞 몇 글자만 받습니다.
private const val S_FULL = "\"s\": the original text exactly as printed (no furigana)"
private const val S_BRIEF = "\"s\": ONLY the first 4 characters of the original text (never more)"

/** 요청 하나. 다른 스레드에서 cancel()을 부르면 그 요청만 바로 끊깁니다. (페이지가 넘어갔을 때) */
class Call {
    @Volatile var http: HttpURLConnection? = null
    val cancelled = AtomicBoolean(false)
    fun cancel() { cancelled.set(true); runCatching { http?.disconnect() } }
}

fun isKana(c: Char) = c in '\u3040'..'\u30ff' || c in '\u31f0'..'\u31ff' || c in '\uff66'..'\uff9f'
fun isKanji(c: Char) = c in '\u4e00'..'\u9fff' || c in '\u3400'..'\u4dbf'
fun isJapanese(c: Char) = isKana(c) || isKanji(c)
fun hasJapanese(s: String) = s.any(::isJapanese)
fun isHangul(c: Char) = c in '\uac00'..'\ud7a3' || c in '\u3131'..'\u318e'

/**
 * 모델 번역에 일본어가 조금 섞여 오는 경우를 정리합니다. 예: "진짜로 식겁했어~~っ", "와구리(和栗) 씨".
 * 예전에는 일본어가 한 글자라도 있으면 그 말풍선을 통째로 버려서, 번역이 다 된 말풍선이 원문 그대로 남았습니다.
 * 일본어가 대부분이면(번역이 안 된 것) null.
 */
fun cleanKorean(raw: String): String? {
    var s = raw.trim()
    // 괄호 안의 원문·후리가나 표기 "(和栗)", "[わぐり]" 는 지웁니다.
    s = s.replace(Regex("[（(\\[][^)）\\]]*[\u3040-\u30ff\u3400-\u9fff\uff66-\uff9f][^)）\\]]*[)）\\]]"), "")
    s = s.replace('〜', '~').replace('～', '~').replace('ー', '~').replace('・', '·')
        .replace('「', '\'').replace('」', '\'').replace('『', '"').replace('』', '"')
    if (!hasJapanese(s)) return s.trim()
    val jp = s.count(::isJapanese)
    val letters = s.count { it.isLetter() }
    if (jp * 3 > letters) return null
    // 강조용 작은 つ(っ)나 한자 이름 몇 글자만 남은 경우: 일본어 글자만 빼고 씁니다.
    return s.filterNot(::isJapanese).replace(Regex("[ \t]{2,}"), " ").lines().joinToString("\n") { it.trim() }.trim()
}

/**
 * Gemini로 만화 페이지를 번역합니다. 그림을 통째로 보내 글자 위치·원문·번역을 한 번에 받습니다.
 * 결과는 스트리밍으로 하나씩 도착하므로, 도착하는 대로 onFound가 불립니다(요청 스레드에서).
 * 모델·키가 한도에 걸리거나 응답이 없으면 다음 모델·키로 넘어갑니다.
 */
class GeminiPages(private val log: (String) -> Unit = {}) {
    var lang = "ja"
    var glossary = ""
    var keys: List<String> = emptyList()
        set(value) { if (value != field) bad.clear(); field = value }
    /** "fast"/"auto": 빠르고 정확한 최소 추론 우선, "quality": 문맥 추론 보강 */
    var mode = "auto"

    var lastModel = ""
        private set
    var lastTrail = ""
        private set

    private val blocked = HashMap<String, Long>()  // 모델#키 → 다시 써 볼 수 있는 시각
    private val missing = HashSet<String>()        // 이 키로 없는 모델
    private val bad = HashSet<Int>()               // 잘못된 키 번호
    // minimal을 지원하지 않고 low부터 지원하는 모델 (400 왕복과 기본 고추론 타임아웃을 미리 막습니다)
    private val lowThinking = HashSet(listOf("gemini-4-hydrogen", "gemini-3.8-flash", "gemini-4-neon", "gemini-4-carbon"))
    private val noThinking = HashSet<String>()     // 생각 설정을 받지 않는 모델
    private val noMedia = HashSet<String>()        // 해상도 설정을 받지 않는 모델
    private val noSchema = HashSet<String>()       // 응답 형식 지정을 받지 않는 모델
    private val names = LinkedHashMap<String, String>() // 앞 페이지에서 배운 인물 이름
    private val recent = ArrayDeque<String>()
    private var preferredModel = ""                // 직전에 빠르게 성공한 모델
    val notices = ArrayDeque<String>()

    private fun models(): List<String> {
        val base = when (mode) {
            "quality" -> listOf("gemini-helium", "gemini-4-hydrogen", "gemini-3.8-flash", "gemini-3.6-flash", "gemini-3-flash-preview", "gemini-3.5-flash-lite")
            else -> listOf("gemini-helium", "gemini-3.5-flash-lite", "gemini-4-hydrogen", "gemini-3.8-flash", "gemini-3.6-flash", "gemini-3-flash-preview")
        }
        // 기본 1순위 모델이 막혀 있을 때, 직전에 성공한 모델이 있으면 혼잡한 후보들을 건너뛰고 먼저 씁니다.
        return if (preferredModel in base && preferredModel != base.first())
            listOf(base.first(), preferredModel) + base.filter { it != base.first() && it != preferredModel }
        else base
    }

    private fun thinkingLevelFor(model: String): String? {
        if (model in noThinking) return null
        if (model in lowThinking) return "low"
        if (mode == "quality" && model == "gemini-helium") return "low"
        return "minimal"
    }

    private fun now() = System.nanoTime() / 1_000_000

    fun usable(): Boolean = keys.indices.any { it !in bad }
    /** 모든 모델·키가 막혔을 때 가장 빨리 풀리는 시각(ms, now() 기준). 쓸 수 있는 게 있으면 0 */
    fun waitMs(): Long {
        val t = now()
        val times = keys.indices.filter { it !in bad }.flatMap { k -> models().filter { it !in missing }.map { blocked["$it#$k"] ?: 0L } }
        if (times.isEmpty()) return Long.MAX_VALUE
        return (times.min() - t).coerceAtLeast(0)
    }

    /** 페이지 전체 번역 (그림 한 장) */
    fun page(pic: Picture, onFound: (Found) -> Unit, call: Call = Call()) = run(listOf(pic), pagePrompt(1), onFound, call)

    /**
     * 세로로 긴 화면은 위·아래 두 장(조금씩 겹치게)으로 나눠 한 요청에 보냅니다.
     * 모델은 그림 한 장을 정해진 크기로 줄여서 보기 때문에, 나눠 보내면 작은 글씨가 두 배 크게 보여 놓치는 글자가 줄어듭니다.
     * 두 조각 압축을 동시에 돌려 전송 전 준비 시간을 줄입니다.
     */
    fun pageSplit(area: Box, cut: (Box) -> String, onFound: (Found) -> Unit, call: Call = Call()) {
        if (area.h < area.w * 1.3) return page(Picture(cut(area), area), onFound, call)
        val overlap = area.h / 12
        val mid = area.t + area.h / 2
        val top = Box(area.l, area.t, area.r, mid + overlap / 2)
        val bottom = Box(area.l, mid - overlap / 2, area.r, area.b)
        val topFuture = java.util.concurrent.CompletableFuture.supplyAsync { Picture(cut(top), top) }
        val bottomPic = Picture(cut(bottom), bottom)
        run(listOf(topFuture.join(), bottomPic), pagePrompt(2), onFound, call)
    }

    /** 놓친 글자가 있는 부분만 확대해 다시 번역 (여러 조각을 한 번에) */
    fun recover(pics: List<Picture>, hints: List<List<String>>, onFound: (Found) -> Unit, call: Call = Call()) = run(pics, recoverPrompt(pics.size, hints), onFound, call)

    private fun run(pics: List<Picture>, prompt: String, onFound: (Found) -> Unit, call: Call) {
        if (keys.isEmpty()) throw ApiException(401, "Gemini API 키를 앱에 입력해 주세요")
        val trail = mutableListOf<String>()
        // 키 하나의 모델을 순서대로 쓰고, 다 막히면 다음 키로 넘어갑니다. 막힌 모델은 풀릴 때까지 건너뜁니다.
        val slots = keys.indices.filter { it !in bad }.flatMap { k -> models().map { it to k } }
        var net = false
        var tried = 0
        for ((model, k) in slots) {
            if (call.cancelled.get()) throw InterruptedException()
            if (model in missing || k in bad) continue
            val id = "$model#$k"
            if ((blocked[id] ?: 0L) > now()) continue
            val short = model.removePrefix("gemini-") + if (keys.size > 1) " 키${k + 1}" else ""
            val t0 = now()
            tried++
            var got = 0
            try {
                try {
                    request(model, keys[k], pics, prompt, call, false) { got++; onFound(it) }
                } catch (e: Stopped) {
                    // 모델이 원문을 길게 받아 적다가 인용 방지로 멈춘 경우: 원문은 앞 몇 글자만 적게 하고 다시 묻습니다.
                    log("멈춤 $short ${e.reason} → 원문 없이 다시")
                    request(model, keys[k], pics, prompt.replace(S_FULL, S_BRIEF), call, true) { got++; onFound(it) }
                }
                lastModel = model
                preferredModel = model
                trail.add("$short ✓")
                lastTrail = trail.joinToString(" → ")
                log("시도: $lastTrail")
                return
            } catch (e: ApiException) {
                log("실패 $short ${e.code} ${e.message}")
                trail.add("$short ${when (e.code) { 429 -> "한도"; 404 -> "없음"; in 500..599 -> "혼잡"; else -> "${e.code}" }}")
                val msg = e.message.orEmpty()
                when {
                    e.code == 429 -> blocked[id] = now() + if (msg.contains("day", true) || msg.contains("daily", true) || msg.contains("limit: 0", true)) untilPacificMidnight() else 61_000L
                    e.code == 401 || e.code == 403 || (e.code == 400 && msg.contains("API key", true)) -> {
                        bad.add(k); notices.add("API 키 ${k + 1}번을 확인해 주세요 ($msg)")
                    }
                    e.code == 404 || e.code == 400 -> missing.add(model)
                    else -> blocked[id] = now() + 120_000L
                }
            } catch (e: java.io.IOException) {
                if (call.cancelled.get()) throw InterruptedException()
                log("네트워크 $short ${e.javaClass.simpleName} ${e.message}")
                if (got > 0) { // 일부라도 받았으면 거기까지 씁니다.
                    lastModel = model; trail.add("$short 일부"); lastTrail = trail.joinToString(" → "); return
                }
                trail.add("$short 응답없음(${(now() - t0) / 1000}초)")
                blocked[id] = now() + 90_000L
                net = true
            }
        }
        lastTrail = trail.joinToString(" → ")
        if (!usable()) throw ApiException(401, "쓸 수 있는 API 키가 없어요")
        if (net) throw ApiException(599, "응답이 없어요 (인터넷 또는 서버 혼잡)")
        throw ApiException(429, if (tried == 0) "지금 쓸 수 있는 모델이 없어요 (한도)" else "모든 모델의 한도를 썼어요")
    }

    private fun untilPacificMidnight(): Long {
        val zone = java.time.ZoneId.of("America/Los_Angeles")
        val t = java.time.ZonedDateTime.now(zone)
        return java.time.Duration.between(t, t.toLocalDate().plusDays(1).atStartOfDay(zone)).toMillis() + 60_000L
    }

    private fun request(model: String, key: String, pics: List<Picture>, prompt: String, call: Call, brief: Boolean, emit: (Found) -> Unit) {
        val parts = JSONArray()
        pics.forEachIndexed { i, p ->
            if (pics.size > 1) parts.put(JSONObject().put("text", "Image ${i + 1}:"))
            parts.put(JSONObject().put("inline_data", JSONObject().put("mime_type", "image/jpeg").put("data", p.jpeg)))
        }
        parts.put(JSONObject().put("text", prompt))
        val config = JSONObject().put("responseMimeType", "application/json")
        if (model.startsWith("gemini-3")) config.put("temperature", 0.2)
        // 응답 형식을 고정합니다. (가벼운 모델이 가끔 깨진 JSON을 보내 페이지 전체를 놓치는 일을 막습니다)
        if (model !in noSchema) config.put("responseSchema", schema(pics.size > 1))
        thinkingLevelFor(model)?.let { config.put("thinkingConfig", JSONObject().put("thinkingLevel", it)) }
        if (model !in noMedia) config.put("mediaResolution", "MEDIA_RESOLUTION_HIGH")
        val body = JSONObject().put("contents", JSONArray().put(JSONObject().put("parts", parts))).put("generationConfig", config)

        val http = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:streamGenerateContent?alt=sse").openConnection() as HttpURLConnection
        call.http = http
        val first = AtomicBoolean(false)
        var finishedCleanly = false
        // 첫 응답이 10초 안에 안 오면 끊고 다음 모델로 넘어갑니다. (혼잡한 모델에서 오래 멈추지 않습니다)
        val watchdog = Thread {
            try { Thread.sleep(10_000); if (!first.get()) { log("$model 첫 응답 10초 넘음"); runCatching { http.disconnect() } } } catch (_: InterruptedException) {}
        }.apply { isDaemon = true; start() }
        try {
            if (call.cancelled.get()) throw InterruptedException()
            http.requestMethod = "POST"
            http.connectTimeout = 5000
            http.readTimeout = 16000
            http.doOutput = true
            http.setRequestProperty("Content-Type", "application/json")
            http.setRequestProperty("x-goog-api-key", key)
            val payload = body.toString().toByteArray()
            http.setFixedLengthStreamingMode(payload.size)
            http.outputStream.use { it.write(payload) }
            val code = http.responseCode
            if (code != 200) {
                val err = http.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                val msg = runCatching { JSONObject(err).getJSONObject("error").optString("message") }.getOrDefault(err.take(200))
                // minimal을 받지 않는 모델은 먼저 low로 낮춰 재시도하고(기본 고추론 지연 방지), 그것도 안 되면 뺍니다.
                if (code == 400 && msg.contains("thinking", true)) {
                    if (model !in lowThinking) { lowThinking.add(model); return request(model, key, pics, prompt, call, brief, emit) }
                    if (model !in noThinking) { noThinking.add(model); return request(model, key, pics, prompt, call, brief, emit) }
                }
                if (code == 400 && (msg.contains("media", true) || msg.contains("resolution", true)) && model !in noMedia) { noMedia.add(model); return request(model, key, pics, prompt, call, brief, emit) }
                if (code == 400 && msg.contains("schema", true) && model !in noSchema) { noSchema.add(model); return request(model, key, pics, prompt, call, brief, emit) }
                throw ApiException(code, msg)
            }
            val objects = ObjectStream()
            val raw = StringBuilder()
            var count = 0
            var stop = ""
            var lastLine = ""
            http.inputStream.bufferedReader().use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    if (!line.startsWith("data:")) continue
                    first.set(true)
                    lastLine = line.take(400)
                    val chunk = runCatching { JSONObject(line.substring(5).trim()) }.getOrNull() ?: continue
                    // 서버가 답하는 도중에 오류(503 혼잡 등)를 보내면: 받은 것은 그대로 두고 다음 모델로 나머지를 채웁니다.
                    chunk.optJSONObject("error")?.let { e ->
                        log("응답 도중 오류 $model ${e.optInt("code")} (받은 것 ${count}개)")
                        throw ApiException(e.optInt("code", 503).let { c -> if (c == 0) 503 else c }, e.optString("message"))
                    }
                    chunk.optJSONObject("promptFeedback")?.optString("blockReason")?.takeIf { it.isNotEmpty() }?.let { stop = it }
                    val cand = chunk.optJSONArray("candidates")?.optJSONObject(0)
                    cand?.optString("finishReason")?.takeIf { it.isNotEmpty() && it != "STOP" && it != "MAX_TOKENS" }?.let { stop = it }
                    val partsOut = cand?.optJSONObject("content")?.optJSONArray("parts") ?: continue
                    val text = buildString {
                        for (i in 0 until partsOut.length()) {
                            val part = partsOut.getJSONObject(i)
                            if (!part.optBoolean("thought", false)) append(part.optString("text"))
                        }
                    }
                    if (text.isEmpty()) continue
                    if (raw.length < 4000) raw.append(text)
                    for (obj in objects.feed(text)) {
                        log("RAW $model $obj")
                        val f = parse(obj, pics, brief) ?: continue
                        count++
                        remember(f.korean)
                        emit(f)
                    }
                }
            }
            finishedCleanly = true
            // 끊긴 요청은(페이지가 넘어감) 받다 만 결과를 성공으로 치지 않습니다.
            if (call.cancelled.get()) throw InterruptedException()
            // 응답이 배열을 다 닫지 못하고 끝났으면(도중에 멈춤) 멈춘 것으로 봅니다.
            if (stop.isEmpty() && raw.length < 4000 && !raw.trimEnd().endsWith("]")) stop = "끝맺지 못함"
            if (stop.isNotEmpty()) { log("응답 멈춤 $model $stop (받은 것 ${count}개) 마지막: $lastLine"); if (!brief) throw Stopped(stop) }
            if (count == 0 && !Regex("\\[\\s*]").containsMatchIn(raw)) log("결과 없음 $model: ${raw.take(300)}")
        } finally {
            watchdog.interrupt()
            call.http = null
            // 정상으로 다 읽은 연결은 닫지 않고 풀에 돌려줘서 다음 페이지의 TLS 연결 시간을 아낍니다.
            if (!finishedCleanly || call.cancelled.get()) runCatching { http.disconnect() }
        }
    }

    private fun schema(multi: Boolean): JSONObject {
        fun t(type: String) = JSONObject().put("type", type)
        val props = JSONObject()
            .put("box_2d", t("ARRAY").put("items", t("INTEGER")))
            .put("s", t("STRING")).put("t", t("STRING"))
            .put("v", t("INTEGER")).put("n", t("INTEGER")).put("k", t("STRING"))
        val order = JSONArray()
        if (multi) { props.put("img", t("INTEGER")); order.put("img") }
        listOf("box_2d", "s", "t", "v", "n", "k").forEach { order.put(it) }
        val required = JSONArray().put("box_2d").put("s").put("t").apply { if (multi) put("img") }
        return t("ARRAY").put("items", t("OBJECT").put("properties", props).put("required", required).put("propertyOrdering", order))
    }

    private val notNames = setOf(
        "私", "俺", "僕", "君", "あなた", "あんた", "お前", "自分", "皆", "みんな", "彼", "彼女",
        "先生", "先輩", "後輩", "母さん", "父さん", "お母さん", "お父さん", "お兄ちゃん", "お姉ちゃん",
        "おにーちゃん", "おねーちゃん", "人", "子", "大人", "一人", "二人", "他人", "今日", "明日", "昨日",
        "えっ", "なっ", "はっ", "あっ", "うっ", "おっ", "ええ"
    )

    private fun parse(raw: String, pics: List<Picture>, brief: Boolean): Found? {
        val o = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        o.optString("k").takeIf { it.isNotBlank() }?.let { learn(it) }
        val src = o.optString("s").trim()
        // 화면에 이미 한국어로 적힌 글자(번역 상자·한국어 안내 등)는 다시 덮지 않습니다.
        val foreign = if (lang == "ja") hasJapanese(src) else src.any { it in 'A'..'Z' || it in 'a'..'z' }
        if (src.count(::isHangul) >= 2 && !foreign) return null
        val ko = (if (lang == "ja") cleanKorean(o.optString("t")) else o.optString("t").trim()) ?: run {
            log("버림(번역 안 됨) '${o.optString("t")}'"); return null
        }
        if (ko.isEmpty()) return null
        val b = o.optJSONArray("box_2d") ?: o.optJSONArray("b") ?: return null
        val pic = pics.getOrNull((o.optInt("img", 1) - 1).coerceAtLeast(0)) ?: pics[0]
        val a = pic.area
        fun x(v: Int) = a.l + (v.coerceIn(0, 1000) * a.w / 1000)
        fun y(v: Int) = a.t + (v.coerceIn(0, 1000) * a.h / 1000)
        fun one(q: JSONArray): Box? = if (q.length() < 4) null else Box(x(q.optInt(1)), y(q.optInt(0)), x(q.optInt(3)), y(q.optInt(2)))
        // 모델이 줄(세로 줄)마다 상자를 따로 주기도 합니다: [[y,x,y,x],[y,x,y,x]] → 모두 합친 상자
        val parts = if (b.optJSONArray(0) != null) (0 until b.length()).mapNotNull { b.optJSONArray(it)?.let(::one) } else listOfNotNull(one(b))
        if (parts.isEmpty()) return null
        val box = parts.reduce { u, p -> u.union(p) }
        if (box.w < 6 || box.h < 6) return null
        val vertical = lang == "ja" && (o.optInt("v", 0) == 1 || box.h > box.w * 1.5)
        return Found(box, src, ko, vertical, o.optInt("n", parts.size).coerceIn(1, 14), brief)
    }

    private fun learn(k: String) = k.split(';').forEach { pair ->
        val p = pair.split('=', limit = 2)
        if (p.size == 2) {
            val s = p[0].trim()
            val ko = (cleanKorean(p[1]) ?: p[1].trim()).trim()
            val validSrc = if (lang == "ja") hasJapanese(s) else s.any { it in 'A'..'Z' || it in 'a'..'z' }
            if (s.length in 1..12 && ko.length in 1..12 && validSrc && s.none(::isHangul) && s !in notNames &&
                ko.any(::isHangul) && !hasJapanese(ko) && !glossary.contains(s)
            ) {
                names.remove(s); names[s] = ko
                while (names.size > 40) names.remove(names.keys.first())
            }
        }
    }

    private fun remember(t: String) { recent.addLast(t); while (recent.size > 8) recent.removeFirst() }

    private fun extras(): String {
        val gl = (glossary.lines().map { it.trim() }.filter { it.contains('=') } + names.map { "${it.key}=${it.value}" }).distinct()
        return (if (gl.isEmpty()) "" else "\nGlossary (always use exactly these Korean names/terms):\n" + gl.joinToString("\n") + "\n") +
            (if (recent.isEmpty()) "" else "\nLines from the previous page (keep names and speech style consistent):\n" + recent.joinToString("\n") { "- $it" } + "\n")
    }

    private val source get() = if (lang == "ja") "Japanese" else "English"

    private fun rules() = """
        Translation rules:
        - Natural, idiomatic Korean as in official Korean manga releases. Infer who speaks to whom from the panel and keep
          반말/존댓말 strictly consistent: NEVER mix 반말 and 존댓말 inside one bubble or across bubbles of one split sentence
          by the same speaker (e.g. "시간 괜찮으시면" must pair with "드시고 가실래요?", never "먹고 가지 않을래?").
        - Verify handwritten/stylized kana and kanji against the scene and facial expressions before translating (e.g. きれー=예뻐
          not されー, 不審者=수상한 사람, 面白すぎ=너무 웃겨/재밌어 not 너무 웃잖아, 仲良し=친한 사이/사이좋음 never cut to 사이).
        - Translate every verb, object, modifier, question and tense accurately; never drop or invent meaning. Keep "…", "!", "?" and ~.
        - Preserve negations, double negatives, and interrupted/cut-off negations accurately:
          謝りに行かないやつじゃない → "사과하러 안 갈 애가 아니잖아"; …いや 仲良しではな― → "…아니 친한 사이는 아니—" (never flip to positive).
        - Never use Korean hanja sound readings for ordinary words: 人→사람 (not 인), 子→아이, 大人→어른, 一人→혼자, 他人→남/모르는 사람,
          普段/平素→평소 (平素より何倍も怖い → "평소보다 몇 배는 더 무서워", avoid awkward translationese like "평소보다 이상으로").
        - Transliterate only personal/place names, reading every syllable from kanji + furigana (薫子 かおるこ → 카오루코, 凛太郎 → 린타로).
        - A sentence split over several bubbles must read as one seamless Korean sentence split across those bubbles in order.
        - Interjections (えっ, なっ, はっ) are exclamations (어?, 뭐?!, 헉), never names.
        - Correct Korean spacing (띄어쓰기), concise enough to fit the bubble. No notes or explanations.
        - "t" must be pure Korean (no kana or kanji). Express trailing っ/ッ naturally (sigh は〜〜っ… → "하~~…", shout → "!"), not mechanical "읏".
    """.trimIndent()

    private fun output(multi: Boolean) = """
        Output ONLY a JSON array, one object per text block, in reading order. Keys:
        ${if (multi) "\"img\": the image number this block is in,\n        " else ""}"box_2d": [ymin, xmin, ymax, xmax] bounding box of the block's original lettering${if (multi) " in that image" else ""}, normalized to 0-1000, tight around the letters
        $S_FULL
        "t": the Korean translation
        "v": 1 if the original is written vertically, else 0
        "n": number of lines (columns if vertical) of the original
        "k": omit unless a personal name appears; when present, "原文=한글;原文=한글"
        Output [] if there is no text to translate.
    """.trimIndent()

    private fun pagePrompt(n: Int) = """
        You are a professional manga translator. ${if (n > 1) "Image 1 and Image 2 are the TOP and BOTTOM halves of one phone screenshot (they overlap a little). Treat them as one page; a block in the overlap must be output only once, in the image where it is fully visible." else "This is a phone screenshot of a $source manga or webtoon reader."}
        Find EVERY piece of $source text that belongs to the comic artwork and translate it into Korean.

        Include: speech bubbles, thought bubbles, narration boxes, text written directly on the art (monologue, shouts, large
        stylized words), signs, notes, title lettering, and sound effects that are clearly readable words. Small text and text in
        narrow or oddly shaped bubbles count too. Go panel by panel, top to bottom and right to left, and check every corner.
        One block = one bubble or one separate piece of lettering. Vertical columns of one bubble form one block.
        If two bubbles touch, they are still two blocks.

        Ignore: furigana/ruby (tiny kana beside kanji — use it only to read the kanji, NEVER output furigana as its own block),
        any text already in Korean (Hangul), page numbers, the phone status bar, and the reader website/app itself — its toolbars
        and buttons (拡大, 全画面, 移動, ヨコ読み, コメント, シェア), the episode title and date shown outside the comic, ads and
        app-install banners. Text drawn inside a cover or promo image is artwork.

        ${rules()}
        ${extras()}
        ${output(n > 1)}
    """.trimIndent()

    private fun recoverPrompt(n: Int, hints: List<List<String>>) = """
        You are a professional manga translator. ${if (n > 1) "These $n images are zoomed parts" else "This image is a zoomed part"} of a $source manga page.
        Translate every piece of $source comic text visible in ${if (n > 1) "each image" else "the image"} into Korean: bubbles, narration,
        lettering on the art, readable sound effects. Text cut off at the image edge: translate only if you can read it fully.
        Ignore furigana (never output furigana as a separate block) and any text already in Korean. Also ignore everything that
        is not part of the comic artwork: the reader website or app (toolbars, buttons, menus, page counters, episode titles,
        dates, comments), app-install or store banners (Google Play, company names), logos and ads. If the only text in an image
        is such UI, output nothing for that image.

        The phone's OCR found this text in ${if (n > 1) "these images" else "the image"} that is not translated yet (OCR may misread characters;
        the image is the truth). Make sure each of these is translated, unless it is furigana, Korean, or UI as described above:
        ${hints.mapIndexed { i, h -> (if (n > 1) "Image ${i + 1}: " else "") + h.joinToString(" / ") }.joinToString("\n        ")}

        ${rules()}
        ${extras()}
        ${output(n > 1)}
    """.trimIndent()
}

/** 스트리밍으로 조금씩 오는 JSON 배열에서 완성된 {객체}를 하나씩 꺼냅니다. */
class ObjectStream {
    private var depth = 0
    private var inString = false
    private var escaped = false
    private val cur = StringBuilder()
    fun feed(chunk: String): List<String> {
        val out = mutableListOf<String>()
        for (c in chunk) {
            if (depth == 0) { if (c == '{') { depth = 1; cur.setLength(0); cur.append(c) }; continue }
            cur.append(c)
            if (inString) when { escaped -> escaped = false; c == '\\' -> escaped = true; c == '"' -> inString = false }
            else when (c) { '"' -> inString = true; '{' -> depth++; '}' -> { depth--; if (depth == 0) out.add(cur.toString()) } }
        }
        return out
    }
}

/**
 * 받은 결과를 화면에 올릴지 정합니다. 앱과 점검 도구가 같은 규칙을 씁니다.
 *  - 이미 올린 상자와 크게 겹치면(작은 쪽의 40% 넘게) 버립니다. 겹쳐 쌓인 상자는 읽을 수 없습니다.
 *  - 화면의 20%를 넘게 덮는 상자는 버립니다.
 *  - 기기가 읽은 원문 줄(lines)이 상자 가장자리에 걸치면 상자를 넓혀 원문이 삐져나오지 않게 합니다.
 */
class Board(private val screen: Box) {
    val shown = mutableListOf<Found>()

    private fun isKanaOnly(s: String) = s.any(::isKana) && s.none(::isKanji)

    fun accept(f0: Found, lines: List<Line>, avoid: List<Box> = emptyList()): Found? {
        var f = f0.copy(box = f0.box.clip(screen))
        if (f.box.area > screen.area / 5) return null
        if (avoid.any { it.overlap(f.box) * 2 > f.box.area }) return null
        f = snap(f, lines)
        val key = chars(f.source)
        val ko = chars(f.korean)

        // 한자 본문 옆의 후리가나를 별도 말풍선으로 또 보낸 경우(예: 'おおつきくん' + '大槻君' → '오오츠키 군' 두 번):
        // 한자 쪽 하나만 남기고 상자를 합쳐 후리가나까지 깔끔하게 덮습니다.
        if (ko.length >= 2) {
            val rubyPeer = shown.firstOrNull { o ->
                val k2 = chars(o.korean)
                val sameKo = k2 == ko || (minOf(ko.length, k2.length) >= 3 && score(f.korean, o.korean) >= 0.85 && score(o.korean, f.korean) >= 0.85)
                val near = o.box.grow(maxOf(o.glyph, f.glyph) * 2).overlap(f.box) > 0
                sameKo && near && ((isKanaOnly(f.source) && o.source.any(::isKanji)) || (f.source.any(::isKanji) && isKanaOnly(o.source)))
            }
            if (rubyPeer != null) {
                if (isKanaOnly(f.source)) return null // 이미 한자 본문이 올라가 있으면 후리가나 중복은 버립니다.
                val merged = f.box.union(rubyPeer.box).clip(screen)
                if (merged.area <= f.box.area * 3) f = f.copy(box = merged)
                shown.remove(rubyPeer)
                replaced.add(rubyPeer)
                shown.add(f)
                return f
            }
        }

        // 같은 원문이 이미 올라가 있으면(위·아래 그림이 겹치는 부분에서 두 번 온 것) 하나만 둡니다.
        // 겹치는 상자도 하나만 둡니다. 둘 중 원문 자리가 확인된(sure) 쪽을 남깁니다. 자리가 틀린 상자가 진짜 말풍선 자리를 빼앗지 않게 합니다.
        val same = (if (key.length >= 2) shown.firstOrNull { chars(it.source) == key && (it.box.overlap(f.box) > 0 || !(it.sure && f.sure)) } else null)
            ?: (if (ko.length >= 2) shown.firstOrNull { o -> chars(o.korean) == ko && o.box.grow(maxOf(o.glyph, f.glyph)).overlap(f.box) > 0 } else null)
            ?: if (!f.sure && ko.length >= 6) shown.firstOrNull { o ->
                val k2 = chars(o.korean)
                k2.length >= 6 && (score(f.korean, o.korean) >= 0.75 && ko.length <= k2.length * 1.3 || k2.length >= ko.length && k2.contains(ko.take(6)))
            } else null
        val clash = same ?: shown.firstOrNull { minOf(it.box.area, f.box.area) > 0 && it.box.overlap(f.box) * 10 > minOf(it.box.area, f.box.area) * 4 }
        if (clash != null) {
            if (!(f.sure && !clash.sure)) return null
            shown.remove(clash)
            replaced.add(clash)
        }
        shown.add(f)
        return f
    }

    /**
     * 번역 상자가 말풍선의 줄 일부만 덮어 원문 줄이 삐져나온 경우: 그 줄이 상자 바로 옆에 있고 그 번역의 원문에 들어 있는
     * 글자라면(같은 말풍선), 상자를 그 줄까지 넓힙니다. (이미 번역된 말풍선이라 다시 물어도 모델이 답하지 않습니다)
     * 돌려주는 값: (원래 결과, 넓힌 결과) 목록
     */
    fun absorb(lines: List<Line>, lang: String): List<Pair<Found, Found>> {
        val out = mutableListOf<Pair<Found, Found>>()
        for (l in uncovered(lines, lang)) {
            val len = chars(l.text).length
            val minScore = if (len <= 3) 0.5 else 0.6
            val host = shown.filter { f ->
                val reach = maxOf(f.glyph, minOf(l.box.w, l.box.h)) * 2
                f.box.grow(reach).contains(l.box.cx, l.box.cy) && len >= 2 && score(l.text, f.source) >= minScore
            }.minByOrNull { f -> kotlin.math.abs(f.box.cx - l.box.cx) + kotlin.math.abs(f.box.cy - l.box.cy) } ?: continue
            val grown = host.box.union(l.box.grow(3)).clip(screen)
            if (grown.area > host.box.area * 2.5) continue
            // 넓힌 상자가 다른 번역 상자를 덮게 되면 넓히지 않습니다.
            if (shown.any { it !== host && it.box.overlap(grown) * 3 > it.box.area }) continue
            val wider = host.copy(box = grown, lines = host.lines + 1)
            shown[shown.indexOf(host)] = wider
            val orig = out.firstOrNull { it.second === host }?.first ?: host
            out.removeAll { it.second === host }
            out.add(orig to wider)
        }
        return out
    }

    /** accept()가 더 확실한 결과로 바꾸느라 화면에서 내려야 하는 것들 */
    val replaced = mutableListOf<Found>()

    private fun hasSource(s: String) = hasJapanese(s) || s.count { it.isLetter() } >= 2

    private fun chars(s: String) = s.filter { it.isLetterOrDigit() }

    /** 줄의 글자 중 원문(source)에도 있는 글자의 비율 */
    private fun score(line: String, source: String): Double {
        val a = chars(line)
        if (a.isEmpty()) return 0.0
        val pool = chars(source).groupingBy { it }.eachCount().toMutableMap()
        var hit = 0
        for (c in a) { val n = pool[c] ?: 0; if (n > 0) { hit++; pool[c] = n - 1 } }
        return hit.toDouble() / a.length
    }

    /**
     * 모델이 준 위치는 수십 px 어긋나기도 합니다. 기기가 읽은 원문 줄 가운데 이 번역의 원문과 글자가 맞는 줄을 근처에서 찾아,
     * 그 줄들이 원문의 절반 이상을 이루면 상자를 그 줄들의 자리로 옮깁니다. (원문을 정확히 덮습니다)
     * 맞는 줄이 적으면, 상자 가장자리에 걸친 원문 줄까지 덮도록 조금 넓히기만 합니다.
     */
    fun snap(f: Found, lines: List<Line>): Found {
        if (lines.isEmpty()) return f
        val free = lines.filter { l -> hasSource(l.text) && shown.none { it.box.contains(l.box.cx, l.box.cy) } }
        val src = chars(f.source)
        if (f.brief && src.length >= 2) {
            // 원문 앞 몇 글자만 있는 경우: 그 글자로 시작하는 줄을 찾아, 그 줄과 모델 상자 안의 줄들을 덮습니다.
            val near = f.box.grow(maxOf(f.box.w, f.box.h) + 40)
            val head = free.filter { near.contains(it.box.cx, it.box.cy) && score(f.source, it.text) >= 0.75 }
                .minByOrNull { l -> abs(l.box.cx - f.box.cx) + abs(l.box.cy - f.box.cy) }
            if (head != null) {
                val shift = Box(f.box.l + (head.box.cx - f.box.cx) / 2, f.box.t + (head.box.cy - f.box.cy) / 2, f.box.r + (head.box.cx - f.box.cx) / 2, f.box.b + (head.box.cy - f.box.cy) / 2)
                val group = free.filter { it === head || shift.contains(it.box.cx, it.box.cy) }
                val u = group.fold(head.box) { a, l -> a.union(l.box) }
                if (u.area <= maxOf(f.box.area * 3, 1L)) return f.copy(box = u.grow(4).clip(screen), sure = true)
            }
        } else if (src.length >= 2) {
            // 모델 위치가 말풍선 하나 크기만큼 어긋나는 일도 있어서, 원문이 충분히 길면(4자 이상) 넓게 찾습니다.
            val near = if (src.length >= 4) f.box.grow(maxOf(f.box.w, f.box.h) + 60) else f.box.grow(maxOf(f.box.w, f.box.h) / 2 + 20)
            val match = free.filter { near.contains(it.box.cx, it.box.cy) && chars(it.text).length >= 1 && score(it.text, f.source) >= 0.6 }
            val got = match.sumOf { chars(it.text).length }
            if (match.isNotEmpty() && got * 2 >= src.length) {
                var u = match.fold(match[0].box) { a, l -> a.union(l.box) }
                // 기기 OCR이 말풍선 줄 일부를 놓쳤는데 모델 상자는 이미 같은 말풍선 위에 있으면, 놓친 줄이 잘리지 않게 합칩니다.
                if (got * 5 < src.length * 4 && f.box.overlap(u) * 2 >= minOf(f.box.area, u.area)) {
                    val combined = u.union(f.box)
                    if (combined.area <= maxOf(f.box.area * 2, u.area * 2)) u = combined
                }
                // 맞는 줄이 서로 멀리 흩어져 있으면(다른 말풍선의 같은 글자) 믿지 않습니다.
                if (u.area <= maxOf(f.box.area * 3, 1L) && u.area > 0) {
                    val g = match.map { minOf(it.box.w, it.box.h) }.sorted()[match.size / 2]
                    val vertical = f.vertical || match.count { it.box.h > it.box.w * 1.3 } * 2 > match.size
                    return f.copy(box = u.grow(maxOf(3, g / 5)).clip(screen), vertical = vertical, sure = true,
                        lines = maxOf(match.size, if (u.area > match.fold(match[0].box) { a, l -> a.union(l.box) }.area) f.lines else 1).coerceAtLeast(1))
                }
            }
        }
        val reach = f.box.grow(maxOf(f.box.w, f.box.h) / 8)
        val inside = free.filter { reach.contains(it.box.cx, it.box.cy) }
        if (inside.isNotEmpty()) {
            val u = inside.fold(f.box) { acc, l -> acc.union(l.box) }
            if (u.area <= f.box.area * 2.2) return f.copy(box = u.grow(2).clip(screen))
        }
        return f
    }

    /** 기기가 읽었지만 아직 번역 상자가 덮지 않은 원문 줄들 (후리가나·미세 노이즈·절반 넘게 덮인 줄은 제외해 헛된 재요청을 막습니다) */
    fun uncovered(lines: List<Line>, lang: String, extraCovered: List<Box> = emptyList()): List<Line> {
        val pads = shown.map { it.box.grow(5) } + extraCovered
        val actuals = shown.map { it.box.grow(3) } + extraCovered
        return lines.filter { l ->
            if (minOf(l.box.w, l.box.h) < 9) return@filter false
            val real = if (lang == "ja") l.text.count(::isJapanese) >= 2 else l.text.count { it.isLetter() } >= 3
            if (!real) return@filter false
            val covered = pads.any { it.contains(l.box.cx, l.box.cy) } ||
                (l.box.area > 0 && actuals.any { it.overlap(l.box) * 100 >= l.box.area * 55 })
            if (covered) return@filter false
            // 이미 번역된 한자 말풍선 바로 옆(세로쓰기 오른쪽·가로쓰기 위쪽)에 작게(본문 글자 폭의 60% 이하) 붙은 후리가나 줄은 놓친 대사가 아닙니다.
            val isRuby = lang == "ja" && isKanaOnly(l.text) && shown.any { f ->
                if (!f.source.any(::isKanji) || minOf(l.box.w, l.box.h) * 10 > f.glyph * 6) false
                else if (f.vertical) {
                    val vOverlap = minOf(f.box.b, l.box.b) - maxOf(f.box.t, l.box.t)
                    l.box.cx >= f.box.l && l.box.l <= f.box.r + f.glyph * 3 / 4 && vOverlap * 3 >= l.box.h * 2
                } else {
                    val hOverlap = minOf(f.box.r, l.box.r) - maxOf(f.box.l, l.box.l)
                    l.box.cy <= f.box.b && l.box.b >= f.box.t - f.glyph * 3 / 4 && hOverlap * 3 >= l.box.w * 2
                }
            }
            !isRuby
        }
    }

    companion object {
        /** 놓친 줄들을 가까운 것끼리 묶어, 확대해서 다시 볼 영역(최대 3개)을 만듭니다. */
        fun regions(missed: List<Line>, screen: Box, maxRegions: Int = 4): List<Box> {
            if (missed.isEmpty()) return emptyList()
            val minSide = minOf(screen.w, screen.h) * 2 / 5
            var boxes = missed.map { l ->
                val g = minOf(l.box.w, l.box.h).coerceAtLeast(12)
                var b = l.box.grow(g * 3)
                // 너무 작으면 모델이 주변 맥락을 못 보므로 최소 크기를 둡니다.
                if (b.w < minSide) b = b.grow((minSide - b.w) / 2, 0)
                if (b.h < minSide) b = b.grow(0, (minSide - b.h) / 2)
                b.clip(screen)
            }
            // 겹치는 영역은 합칩니다. 단 합친 영역이 화면의 3분의 1을 넘으면 합치지 않습니다. (너무 크면 확대 효과가 없습니다)
            var merged = true
            while (merged) {
                merged = false
                loop@ for (i in boxes.indices) for (j in i + 1 until boxes.size) if (boxes[i].overlap(boxes[j]) > 0) {
                    val u = boxes[i].union(boxes[j])
                    if (u.area * 3 > screen.area) continue
                    boxes = boxes.filterIndexed { k, _ -> k != i && k != j } + u
                    merged = true
                    break@loop
                }
            }
            // 놓친 줄이 많이 든 영역부터 고릅니다.
            return boxes.sortedByDescending { b -> missed.count { b.contains(it.box.cx, it.box.cy) } }.take(maxRegions).sortedBy { it.t }
        }
    }
}
