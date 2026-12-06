package com.example.mangalens

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.SystemClock
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

// glyph: 원문 글자 하나의 크기(px), background: 말풍선 바탕색
data class Bubble(val box: Rect, val text: String, val glyph: Int, val vertical: Boolean, val background: Int)

class ApiException(val code: Int, message: String) : Exception(message)

class EmptyResult(message: String) : Exception(message)

// 빠름: 한도가 넉넉한 가벼운 모델 먼저 / 정확: 성능 좋은 모델 먼저. 한도에 걸리면 다음 모델로 넘어갑니다.
private val FAST = listOf(
    "gemini-3.5-flash-lite", "gemini-3.1-flash-lite", "gemini-3.6-flash", "gemini-3.8-flash", "gemini-3-flash-preview"
)
private val QUALITY = listOf(
    "gemini-3.8-flash", "gemini-3.6-flash", "gemini-3.5-flash-lite", "gemini-3.1-flash-lite", "gemini-3-flash-preview"
)

// 스트리밍으로 조금씩 도착하는 JSON 배열에서, 완성된 객체를 하나씩 꺼냅니다.
private class ObjectExtractor {
    private var depth = 0
    private var inString = false
    private var escaped = false
    private val current = StringBuilder()

    fun feed(chunk: String): List<String> {
        val done = mutableListOf<String>()
        for (c in chunk) {
            if (depth == 0) {
                if (c == '{') { depth = 1; current.setLength(0); current.append(c) }
                continue
            }
            current.append(c)
            if (inString) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
            } else when (c) {
                '"' -> inString = true
                '{' -> depth++
                '}' -> { depth--; if (depth == 0) done.add(current.toString()) }
            }
        }
        return done
    }
}

class MangaTranslator(private val lang: String, private val key: String, mode: String, private val glossary: String = "") {

    private val models = if (mode == "quality") QUALITY else FAST
    private val blockedUntil = HashMap<String, Long>()
    private val missing = HashSet<String>()
    private val plain = HashSet<String>() // thinkingConfig를 못 쓰는 모델
    private val recent = ArrayDeque<String>()
    var lastModel = ""
        private set

    /** 모든 모델이 한도에 걸렸을 때, 가장 빨리 풀리는 시각 */
    fun nextAvailable(): Long =
        models.filter { it !in missing }.map { blockedUntil[it] ?: 0L }.minOrNull() ?: Long.MAX_VALUE

    /** 말풍선이 하나 완성될 때마다 onBubble을 (메인 스레드에서) 부릅니다. */
    suspend fun translate(bitmap: Bitmap, crop: Rect, onBubble: suspend (Bubble) -> Unit) {
        var limited: ApiException? = null
        var empty: EmptyResult? = null
        for (model in models) {
            if (model in missing) continue
            if ((blockedUntil[model] ?: 0L) > SystemClock.elapsedRealtime()) continue
            try {
                try {
                    request(model, bitmap, crop, onBubble, model !in plain)
                } catch (e: ApiException) {
                    // 생각 수준 설정을 모르는 모델이면 설정 없이 다시 보냅니다.
                    if (e.code == 400 && model !in plain && e.message.orEmpty().contains("thinking", true)) {
                        plain.add(model)
                        request(model, bitmap, crop, onBubble, false)
                    } else throw e
                }
                lastModel = model
                return
            } catch (e: ApiException) {
                when {
                    e.code == 429 -> {
                        val daily = e.message.orEmpty().contains("day", ignoreCase = true)
                        blockedUntil[model] = SystemClock.elapsedRealtime() + if (daily) untilPacificMidnight() else 65_000L
                        limited = e
                    }
                    e.code == 404 || (e.code == 400 && !e.message.orEmpty().contains("key", true)) -> {
                        missing.add(model)
                        limited = e
                    }
                    e.code in 500..599 -> {
                        blockedUntil[model] = SystemClock.elapsedRealtime() + 30_000L
                        limited = e
                    }
                    else -> throw e
                }
            } catch (e: EmptyResult) {
                // 이 모델이 쓸모없는 답을 줬으니 잠시 쉬고 다음 모델로 넘어갑니다.
                blockedUntil[model] = SystemClock.elapsedRealtime() + 60_000L
                empty = e
            }
        }
        if (empty != null && limited == null) throw empty
        throw if (limited != null) ApiException(429, "모든 무료 모델의 한도를 사용했어요")
        else ApiException(429, "사용할 수 있는 모델이 없어요")
    }

    // 하루 한도는 미국 태평양 시간 자정에 초기화됩니다. (한국 시간으로 겨울 오후 5시, 여름 오후 4시)
    private fun untilPacificMidnight(): Long {
        val zone = java.time.ZoneId.of("America/Los_Angeles")
        val now = java.time.ZonedDateTime.now(zone)
        val reset = now.toLocalDate().plusDays(1).atStartOfDay(zone)
        return java.time.Duration.between(now, reset).toMillis() + 60_000L
    }

    private fun prompt(): String {
        val source = if (lang == "ja") "Japanese" else "English"
        val context = if (recent.isEmpty()) "" else
            "\nEarlier lines from this story (keep names, terms and speech style consistent):\n" +
                recent.joinToString("\n") { "- $it" }
        val names = if (glossary.isBlank()) "" else
            "\nGlossary - always use EXACTLY these Korean names and terms:\n$glossary\n"
        return """
            You are a professional manga localizer. Translate this $source manga page (a phone screenshot) into Korean,
            in the natural style of official Korean manga releases.

            What to translate: every speech bubble, thought bubble and narration box that is part of the artwork.
            What to ignore: furigana (tiny kana beside kanji), the status bar, browser/app menus and buttons, page numbers,
            Korean text, and sound effects that carry no meaning.

            Quality rules:
            - Read the whole page first. Decide who is speaking to whom (age, gender, closeness) and use a consistent speech level.
              Casual friends or inner thoughts use 반말; strangers, elders and polite characters use 존댓말.
            - Translate the intent, not the words. Drop subjects and fillers that Korean would not say. Keep the emotion
              of "…", "!" and "?", and of endings such as なぁ, よ, ね, だろ.
            - Keep it short and punchy so it fits a small bubble. Never explain or add notes.
            - Examples: まさかもう… → 설마 벌써…   /   早く着きすぎたな… → 너무 일찍 왔네…   /   えっ… → 어…?
            - Japanese vertical text reads top to bottom, columns from right to left; merge all columns of one bubble into one item.
            - Always use correct Korean word spacing (띄어쓰기), including in vertical bubbles. Never run words together.
            - Output the items in reading order as you scan the page: top to bottom, and right to left within the same row.
              Start writing the first bubble as soon as you find it.
            - Use furigana to read kanji names correctly. Write each personal name the way official Korean releases do
              (e.g. 昴 with すばる => 스바루) and keep it identical on every page.
            - Do not invent text. Do not output the same bubble twice.
            $names$context

            Output only a JSON array. Each item has exactly these keys:
            "b": [ymin,xmin,ymax,xmax] tightly around the original text of that bubble, normalized to 0-1000
            "t": the Korean translation
            "n": how many text lines (or columns, if vertical) the original has
            "v": 1 if the original text is vertical, else 0
            Output [] if there is nothing to translate.
        """.trimIndent()
    }

    private suspend fun request(model: String, bitmap: Bitmap, crop: Rect, onBubble: suspend (Bubble) -> Unit, fast: Boolean) =
        withContext(Dispatchers.IO) {
            // 상태 표시줄·내비게이션 바를 잘라내고, 긴 변 1152px로 줄여 전송·처리 시간을 줄입니다.
            // 좌표는 0~1000 비율로 받아 다시 원래 화면 좌표로 되돌립니다.
            val region = Bitmap.createBitmap(bitmap, crop.left, crop.top, crop.width(), crop.height())
            val ratio = 1152f / maxOf(region.width, region.height)
            val sent = if (ratio < 1f) Bitmap.createScaledBitmap(
                region, (region.width * ratio).toInt(), (region.height * ratio).toInt(), true
            ) else region
            val jpeg = ByteArrayOutputStream().also { sent.compress(Bitmap.CompressFormat.JPEG, 78, it) }
            if (sent !== region) sent.recycle()
            region.recycle()

            val parts = JSONArray()
                .put(JSONObject().put("inline_data", JSONObject()
                    .put("mime_type", "image/jpeg")
                    .put("data", Base64.encodeToString(jpeg.toByteArray(), Base64.NO_WRAP))))
                .put(JSONObject().put("text", prompt()))
            val body = JSONObject()
                .put("contents", JSONArray().put(JSONObject().put("parts", parts)))
                .put("generationConfig", JSONObject().put("responseMimeType", "application/json").apply {
                    // 번역에는 깊은 추론이 필요 없으니 생각 시간을 최소로 해서 빠르게 받습니다.
                    if (fast) put("thinkingConfig", JSONObject().put("thinkingLevel", "minimal"))
                })

            val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:streamGenerateContent?alt=sse")
            val http = url.openConnection() as HttpURLConnection
            try {
                http.requestMethod = "POST"
                http.connectTimeout = 10000
                http.readTimeout = 30000
                http.doOutput = true
                http.setRequestProperty("Content-Type", "application/json")
                http.setRequestProperty("x-goog-api-key", key)
                http.outputStream.use { it.write(body.toString().toByteArray()) }
                if (http.responseCode != 200) {
                    val error = http.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                    val message = runCatching { JSONObject(error).getJSONObject("error").getString("message") }
                        .getOrDefault("")
                    throw ApiException(http.responseCode, message)
                }
                val extractor = ObjectExtractor()
                val emitted = mutableListOf<Bubble>()
                val raw = StringBuilder()
                var reason = ""
                val reader = http.inputStream.bufferedReader()
                while (true) {
                    val line = reader.readLine() ?: break
                    if (!line.startsWith("data:")) continue
                    val chunk = runCatching { JSONObject(line.substring(5).trim()) }.getOrNull() ?: continue
                    chunk.optJSONObject("promptFeedback")?.optString("blockReason")?.takeIf { it.isNotEmpty() }
                        ?.let { reason = it }
                    val candidate = chunk.optJSONArray("candidates")?.optJSONObject(0)
                    candidate?.optString("finishReason")?.takeIf { it.isNotEmpty() && it != "STOP" }?.let { reason = it }
                    val pieces = candidate?.optJSONObject("content")?.optJSONArray("parts") ?: continue
                    val text = (0 until pieces.length()).joinToString("") { pieces.getJSONObject(it).optString("text") }
                    if (raw.length < 3000) raw.append(text)
                    for (raw in extractor.feed(text)) {
                        val bubble = parse(raw, bitmap, crop) ?: continue
                        if (emitted.any { overlapsMostly(it, bubble) }) continue
                        emitted.add(bubble)
                        recent.addLast(bubble.text)
                        if (recent.size > 8) recent.removeFirst()
                        withContext(Dispatchers.Main) { onBubble(bubble) }
                    }
                }
                // 아무것도 못 얻었는데 빈 배열도 아니면 이유를 알려 줍니다.
                if (emitted.isEmpty()) {
                    val body = raw.toString().trim()
                    if (body.isEmpty()) throw EmptyResult("응답이 비었어요 ($model${if (reason.isEmpty()) "" else ", $reason"})")
                    if (!Regex("\\[\\s*]").containsMatchIn(body))
                        throw EmptyResult("응답을 읽지 못했어요 ($model): ${body.take(100)}")
                }
            } finally {
                http.disconnect()
            }
        }

    private fun overlapsMostly(a: Bubble, b: Bubble): Boolean {
        val inter = Rect(a.box)
        if (!inter.intersect(b.box)) return false
        val area = inter.width().toLong() * inter.height()
        val smaller = minOf(a.box.width().toLong() * a.box.height(), b.box.width().toLong() * b.box.height())
        return area > 0.5 * smaller
    }

    private fun parse(raw: String, bitmap: Bitmap, crop: Rect): Bubble? {
        val item = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        val b = item.optJSONArray("b") ?: item.optJSONArray("box_2d") ?: return null
        val ko = item.optString("t").ifEmpty { item.optString("ko") }.trim()
        val w = crop.width()
        val h = crop.height()
        val box = Rect(
            crop.left + (b.optInt(1) * w / 1000).coerceIn(0, w), crop.top + (b.optInt(0) * h / 1000).coerceIn(0, h),
            crop.left + (b.optInt(3) * w / 1000).coerceIn(0, w), crop.top + (b.optInt(2) * h / 1000).coerceIn(0, h)
        )
        if (ko.isEmpty() || box.width() < 8 || box.height() < 8) return null
        // 일본어에서 모델이 세로쓰기 표시를 빠뜨려도, 폭보다 훨씬 길쭉한 영역은 세로쓰기로 봅니다.
        val vertical = lang == "ja" && (item.optInt("v", 0) == 1 || box.height() > box.width() * 1.4f)
        val lines = item.optInt("n", 1).coerceIn(1, 12)
        // 글자 한 칸 크기 = (세로쓰기면 가로폭, 아니면 세로높이) ÷ 줄 수
        val glyph = ((if (vertical) box.width() else box.height()) / lines).coerceIn(10, bitmap.height / 10)
        return Bubble(box, ko, glyph, vertical, backgroundOf(bitmap, box))
    }

    // 글자 영역 테두리에서 밝기가 중간인 색을 바탕색으로 사용합니다.
    private fun backgroundOf(bitmap: Bitmap, box: Rect): Int {
        val colors = mutableListOf<Int>()
        val pad = 4
        for (i in 0..8) {
            val x = box.left + box.width() * i / 8
            val y = box.top + box.height() * i / 8
            listOf(x to box.top - pad, x to box.bottom + pad, box.left - pad to y, box.right + pad to y)
                .forEach { (px, py) ->
                    colors.add(bitmap.getPixel(px.coerceIn(0, bitmap.width - 1), py.coerceIn(0, bitmap.height - 1)))
                }
        }
        colors.sortBy { Color.luminance(it) }
        return colors[colors.size / 2]
    }
}
