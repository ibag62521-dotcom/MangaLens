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

// glyph: 원문 글자 하나의 크기(px), background: 말풍선 바탕색
data class Bubble(val box: Rect, val text: String, val glyph: Int, val vertical: Boolean, val background: Int)

class ApiException(val code: Int, message: String) : Exception(message)

private const val MODEL = "gemini-3.5-flash-lite"

class MangaTranslator(private val lang: String, private val key: String) {

    suspend fun translate(bitmap: Bitmap): List<Bubble> = withContext(Dispatchers.IO) {
        val jpeg = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 85, it) }
        val source = if (lang == "ja") "Japanese" else "English"
        val prompt = """
            This is a phone screenshot of a $source manga page.
            Find every speech bubble, thought and narration box inside the manga artwork and translate it into natural, colloquial Korean.
            Read the whole page first so that tone, speaker and context are consistent. Japanese vertical text reads right to left.
            Merge all columns of one bubble into one item. Ignore furigana, browser or app UI, the status bar, Korean text,
            small sound effects, and items that are only punctuation.
            Return a JSON array. Each item: {"box_2d":[ymin,xmin,ymax,xmax] tightly around the original text, normalized to 0-1000,
            "ko":"translation", "size": height of one original character normalized to 0-1000 of the image height,
            "vertical": true or false}. Return [] if there is nothing to translate.
        """.trimIndent()

        val parts = JSONArray()
            .put(JSONObject().put("inline_data", JSONObject()
                .put("mime_type", "image/jpeg")
                .put("data", Base64.encodeToString(jpeg.toByteArray(), Base64.NO_WRAP))))
            .put(JSONObject().put("text", prompt))
        val body = JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("parts", parts)))
            .put("generationConfig", JSONObject().put("responseMimeType", "application/json"))

        val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$MODEL:generateContent")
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
        return (0 until items.length()).mapNotNull { i ->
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
