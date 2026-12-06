package com.example.mangalens

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import android.os.SystemClock

// glyph: 원문 글자 하나의 크기(px), background: 말풍선 바탕색
data class Bubble(val box: Rect, val text: String, val glyph: Int, val vertical: Boolean, val background: Int)

class ApiException(val code: Int, message: String) : Exception(message)

// 앞에서부터 시도하고, 한도에 걸리면 다음 모델로 넘어갑니다.
private val MODELS = listOf(
    "gemini-3.5-flash-lite",
    "gemini-3.1-flash-lite",
    "gemini-3.6-flash",
    "gemini-3.8-flash",
    "gemini-3-flash-preview"
)

class MangaTranslator(private val lang: String, private val key: String) {

    // 모델별로 다시 쓸 수 있는 시각(ms)과 영구 제외 여부
    private val blockedUntil = HashMap<String, Long>()
    private val missing = HashSet<String>()
    private val recent = ArrayDeque<String>()
    var lastModel = ""
        private set

    /** 모든 모델이 한도에 걸렸을 때, 가장 빨리 풀리는 시각 */
    fun nextAvailable(): Long {
        val times = MODELS.filter { it !in missing }.map { blockedUntil[it] ?: 0L }
        return times.minOrNull() ?: Long.MAX_VALUE
    }

    suspend fun translate(bitmap: Bitmap): List<Bubble> {
        var limited: ApiException? = null
        for (model in MODELS) {
            if (model in missing) continue
            if ((blockedUntil[model] ?: 0L) > SystemClock.elapsedRealtime()) continue
            try {
                val result = request(model, bitmap)
                lastModel = model
                return result
            } catch (e: ApiException) {
                when {
                    e.code == 429 -> {
                        // 하루 한도면 오래, 분당 한도면 잠깐 쉬게 합니다.
                        val daily = e.message.orEmpty().contains("day", ignoreCase = true)
                        blockedUntil[model] = SystemClock.elapsedRealtime() + if (daily) 6 * 3600_000L else 65_000L
                        limited = e
                    }
                    e.code == 404 || (e.code == 400 && !e.message.orEmpty().contains("key", true)) -> {
                        missing.add(model) // 이 키로는 쓸 수 없는 모델
                        limited = e
                    }
                    e.code in 500..599 -> {
                        blockedUntil[model] = SystemClock.elapsedRealtime() + 30_000L
                        limited = e
                    }
                    else -> throw e // 키 오류 등은 모델을 바꿔도 소용없음
                }
            }
        }
        throw limited?.let { ApiException(429, "모든 무료 모델의 한도를 사용했어요") } ?: ApiException(429, "사용할 수 있는 모델이 없어요")
    }

    private suspend fun request(model: String, bitmap: Bitmap): List<Bubble> = withContext(Dispatchers.IO) {
        // 긴 변 1280px로 줄여 전송·처리 시간을 줄입니다. 좌표는 0~1000 비율이라 영향 없습니다.
        val ratio = 1280f / maxOf(bitmap.width, bitmap.height)
        val sent = if (ratio < 1f) Bitmap.createScaledBitmap(
            bitmap, (bitmap.width * ratio).toInt(), (bitmap.height * ratio).toInt(), true
        ) else bitmap
        val jpeg = ByteArrayOutputStream().also { sent.compress(Bitmap.CompressFormat.JPEG, 80, it) }
        if (sent !== bitmap) sent.recycle()
        val source = if (lang == "ja") "Japanese" else "English"
        val context = if (recent.isEmpty()) "" else
            "\nEarlier lines from this story (keep names, speech style and terms consistent):\n" +
                recent.joinToString("\n") { "- $it" }
        val prompt = """
            You are a professional manga localizer translating $source into Korean for a webtoon-style reading app.
            The image is a phone screenshot of a $source manga page.
            Translate every speech bubble, thought bubble and narration box that is part of the manga artwork.

            Rules:
            - Read the whole page first. Work out who speaks to whom (age, gender, closeness) and keep that speech level
              (반말/존댓말) consistent. Write what a native Korean would actually say, not a word-by-word translation.
            - Japanese vertical text reads top to bottom, columns from right to left. Merge all columns and lines of one bubble into one item.
            - Ignore furigana (the tiny kana beside kanji), the status bar, browser or app menus, buttons, page numbers and Korean text.
            - Translate sound effects only when they carry meaning; otherwise skip them. Keep "..." and "!" feelings natural.
            - Keep each translation short enough to fit the bubble; use the same line length as the original where possible.
            - Do not invent text and do not translate the same bubble twice.
            $context

            Return only a JSON array. Each item:
            {"box_2d":[ymin,xmin,ymax,xmax] tightly around the original text of that bubble, normalized 0-1000,
             "ko":"translation", "size": height of one original character normalized 0-1000 of the image height,
             "vertical": true if the original text is vertical}
            Return [] if there is nothing to translate.
        """.trimIndent()

        val parts = JSONArray()
            .put(JSONObject().put("inline_data", JSONObject()
                .put("mime_type", "image/jpeg")
                .put("data", Base64.encodeToString(jpeg.toByteArray(), Base64.NO_WRAP))))
            .put(JSONObject().put("text", prompt))
        val body = JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("parts", parts)))
            .put("generationConfig", JSONObject().put("responseMimeType", "application/json"))

        val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
        val http = url.openConnection() as HttpURLConnection
        val response = try {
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
            http.inputStream.bufferedReader().use { it.readText() }
        } finally {
            http.disconnect()
        }
        parse(response, bitmap)
    }

    private fun parse(response: String, bitmap: Bitmap): List<Bubble> {
        val parts = JSONObject(response).getJSONArray("candidates").getJSONObject(0)
            .getJSONObject("content").getJSONArray("parts")
        val text = (0 until parts.length()).joinToString("") { parts.getJSONObject(it).optString("text") }
        val items = JSONArray(text.substring(text.indexOf('['), text.lastIndexOf(']') + 1))
        val w = bitmap.width
        val h = bitmap.height
        val bubbles = (0 until items.length()).mapNotNull { i ->
            val item = items.optJSONObject(i) ?: return@mapNotNull null
            val b = item.optJSONArray("box_2d") ?: return@mapNotNull null
            val ko = item.optString("ko").trim()
            val box = Rect(
                (b.optInt(1) * w / 1000).coerceIn(0, w), (b.optInt(0) * h / 1000).coerceIn(0, h),
                (b.optInt(3) * w / 1000).coerceIn(0, w), (b.optInt(2) * h / 1000).coerceIn(0, h)
            )
            if (ko.isEmpty() || box.isEmpty) return@mapNotNull null
            val glyph = (item.optDouble("size", 18.0) * h / 1000).toInt().coerceIn(12, h / 15)
            Bubble(box, ko, glyph, item.optBoolean("vertical"), backgroundOf(bitmap, box))
        }
        // 같은 말풍선이 두 번 나오면 하나만 남깁니다.
        val unique = mutableListOf<Bubble>()
        for (bubble in bubbles) {
            val dup = unique.any { other ->
                val inter = Rect(other.box)
                inter.intersect(bubble.box) &&
                    inter.width().toLong() * inter.height() >
                    0.5 * minOf(other.box.width().toLong() * other.box.height(), bubble.box.width().toLong() * bubble.box.height())
            }
            if (!dup) unique.add(bubble)
        }
        unique.forEach { recent.addLast(it.text); if (recent.size > 12) recent.removeFirst() }
        return unique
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
