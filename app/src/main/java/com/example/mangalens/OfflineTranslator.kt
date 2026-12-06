package com.example.mangalens

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import org.json.JSONArray

private data class OcrLine(val box: Rect, val text: String) {
    val vertical get() = box.height() > box.width() * 1.2f
    val glyph get() = minOf(box.width(), box.height())
}

private class Prepared(val source: String, val box: Rect, val glyph: Int, val vertical: Boolean, val background: Int)

/**
 * 인터넷 없이 기기 안에서만 번역합니다.
 * 글자 인식은 ML Kit(오프라인), 번역은 Gemma 4 E2B(LiteRT-LM)를 씁니다.
 */
class OfflineTranslator(
    private val context: Context,
    private val lang: String,
    private val modelPath: String
) {
    private val recognizer =
        if (lang == "ja") TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
        else TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private var llm: Engine? = null
    private val recent = ArrayDeque<String>()

    /** 모델을 미리 메모리에 올려 첫 번역을 빠르게 합니다. */
    suspend fun warmUp() { loadEngine() }

    private suspend fun loadEngine(): Engine = withContext(Dispatchers.IO) {
        llm ?: Engine(
            EngineConfig(modelPath = modelPath, backend = Backend.CPU(), cacheDir = context.cacheDir.path)
        ).also {
            it.initialize()
            llm = it
        }
    }

    suspend fun translate(bitmap: Bitmap, crop: Rect, onBubble: suspend (Bubble) -> Unit) {
        val region = Bitmap.createBitmap(bitmap, crop.left, crop.top, crop.width(), crop.height())
        val result = try {
            recognizer.process(InputImage.fromBitmap(region, 0)).await()
        } finally {
            region.recycle()
        }
        val lines = result.textBlocks.flatMap { it.lines }.mapNotNull { line ->
            val b = line.boundingBox ?: return@mapNotNull null
            OcrLine(Rect(b).apply { offset(crop.left, crop.top) }, line.text)
        }
        val items = group(lines).mapNotNull { members ->
            // 일본어의 후리가나(한자 옆 작은 글자)는 번역을 방해하므로 뺍니다.
            val largest = members.maxOf { it.glyph }
            val main = if (lang == "ja") members.filter { it.glyph >= largest * 0.55f } else members
            val vertical = lang == "ja" && main.count { it.vertical } * 2 > main.size
            val source = join(main, vertical)
            if (!isSource(source)) return@mapNotNull null
            val box = Rect(main[0].box)
            main.forEach { box.union(it.box) }
            val glyph = main.map { it.glyph }.sorted()[main.size / 2]
            Prepared(source, box, glyph, vertical, backgroundOf(bitmap, box))
        }.sortedWith(compareBy({ it.box.top / 200 }, { -it.box.right })) // 위에서 아래, 오른쪽에서 왼쪽
        if (items.isEmpty()) return

        val korean = translateAll(items.map { it.source })
        for ((i, item) in items.withIndex()) {
            val ko = korean.getOrNull(i)?.trim().orEmpty()
            if (ko.isEmpty()) continue
            withContext(Dispatchers.Main) {
                onBubble(Bubble(item.box, ko, item.glyph, item.vertical, item.background))
            }
        }
    }

    private suspend fun translateAll(sources: List<String>): List<String> = withContext(Dispatchers.IO) {
        val engine = loadEngine()
        val source = if (lang == "ja") "Japanese" else "English"
        val context = if (recent.isEmpty()) "" else
            "Earlier lines from this story (keep names and speech style consistent):\n" +
                recent.joinToString("\n") { "- $it" } + "\n\n"
        val prompt = "You are an expert $source-to-Korean manga localizer working for an official Korean publisher.\n" +
            "Below are numbered lines of dialogue from ONE manga page, read by OCR in reading order. " +
            "The OCR may contain small mistakes (wrong characters, stray symbols); infer the intended words from the context.\n\n" +
            "Rules:\n" +
            "- Translate the meaning and the feeling, not word by word. Write what a native Korean would really say.\n" +
            "- Use natural colloquial Korean. Pick 반말 or 존댓말 from the situation and keep it consistent for the same speaker.\n" +
            "- Keep correct Korean word spacing (띄어쓰기). Keep \"…\", \"!\" and \"?\" where the original has them.\n" +
            "- Keep every line short enough for a speech bubble. No explanations, no notes, no romanization.\n" +
            "- Output ONLY a JSON array of exactly ${sources.size} Korean strings, in the same order as the lines.\n\n" +
            "Examples:\n" +
            "1. まさかもう… => \"설마 벌써…\"\n" +
            "2. 早く着きすぎたな… => \"너무 일찍 왔네…\"\n" +
            "3. えっ… => \"어…?\"\n" +
            "4. とても嬉しかった => \"정말 기뻤어\"\n" +
            "5. ありがとう => \"고마워\"\n\n" +
            context +
            "Lines:\n" +
            sources.mapIndexed { i, s -> "${i + 1}. $s" }.joinToString("\n")
        val reply = engine
            .createConversation(ConversationConfig(samplerConfig = SamplerConfig(topK = 10, topP = 0.95, temperature = 0.2)))
            .use { it.sendMessage(prompt).toString() }

        val start = Regex("\\[\\s*\"").find(reply)?.range?.first
            ?: throw EmptyResult("오프라인 번역 결과를 읽지 못했어요: ${reply.take(80)}")
        val end = matchingBracket(reply, start)
        if (end < 0) throw EmptyResult("오프라인 번역 결과가 잘렸어요: ${reply.take(80)}")
        val array = JSONArray(reply.substring(start, end + 1))
        val result = List(sources.size) { array.optString(it).trim() }
        result.filter { it.isNotEmpty() }.forEach {
            recent.addLast(it)
            if (recent.size > 6) recent.removeFirst()
        }
        result
    }

    private fun matchingBracket(s: String, start: Int): Int {
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until s.length) {
            val c = s[i]
            if (inString) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
            } else when (c) {
                '"' -> inString = true
                '[' -> depth++
                ']' -> { depth--; if (depth == 0) return i }
            }
        }
        return -1
    }

    // 가까이 있고 크기가 비슷한 줄을 한 말풍선으로 묶어 문장이 끊기지 않게 합니다.
    private fun group(lines: List<OcrLine>): List<List<OcrLine>> {
        val groups = mutableListOf<MutableList<OcrLine>>()
        for (line in lines) {
            val near = groups.filter { g -> g.any { close(it, line) } }
            val merged = mutableListOf(line)
            near.forEach { merged.addAll(it) }
            groups.removeAll { g -> near.any { it === g } }
            groups.add(merged)
        }
        return groups
    }

    private fun close(a: OcrLine, b: OcrLine): Boolean {
        val small = minOf(a.glyph, b.glyph)
        val large = maxOf(a.glyph, b.glyph)
        val gap = (large * 0.6f).toInt()
        val grown = Rect(a.box).apply { inset(-gap, -gap) }
        return Rect.intersects(grown, b.box) && small >= large * 0.3f
    }

    // 세로쓰기는 오른쪽 줄부터, 가로쓰기는 위에서부터 이어 붙입니다.
    private fun join(lines: List<OcrLine>, vertical: Boolean): String {
        val ordered = if (vertical) lines.sortedByDescending { it.box.centerX() } else lines.sortedBy { it.box.top }
        if (lang == "ja") return ordered.joinToString("") { it.text }
        val joined = ordered.joinToString("\n") { it.text }.replace("-\n", "").replace("\n", " ")
        // 전부 대문자인 만화 글씨는 소문자 문장으로 바꿔야 번역이 잘 됩니다.
        return joined.lowercase()
            .replace(Regex("(^|[.!?]\\s+)([a-z])")) { it.groupValues[1] + it.groupValues[2].uppercase() }
            .replace(Regex("\\bi\\b"), "I")
    }

    private fun isSource(s: String) =
        if (lang == "ja") s.any { it in '぀'..'ヿ' || it in '一'..'鿿' }
        else s.count { it in 'a'..'z' || it in 'A'..'Z' } >= 2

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

    fun close() {
        recognizer.close()
        runCatching { llm?.close() }
        llm = null
    }
}
