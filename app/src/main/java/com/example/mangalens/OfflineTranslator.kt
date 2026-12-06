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

private class Prepared(
    val source: String,
    val furigana: String,
    val box: Rect,
    val glyph: Int,
    val vertical: Boolean,
    val background: Int
)

// 스트리밍으로 도착하는 JSON 문자열 배열에서, 완성된 문자열을 하나씩 꺼냅니다.
private class StringArrayExtractor {
    private var started = false
    private var inString = false
    private var escaped = false
    private val current = StringBuilder()

    fun feed(text: String): List<String> {
        val out = mutableListOf<String>()
        for (c in text) {
            if (!started) {
                if (c == '[') started = true
                continue
            }
            if (!inString) {
                if (c == '"') { inString = true; current.setLength(0) }
                continue
            }
            if (escaped) { current.append('\\').append(c); escaped = false; continue }
            when (c) {
                '\\' -> escaped = true
                '"' -> {
                    inString = false
                    val raw = current.toString()
                    out.add(runCatching { JSONArray("[\"$raw\"]").getString(0) }.getOrDefault(raw))
                }
                else -> current.append(c)
            }
        }
        return out
    }
}

/**
 * 인터넷 없이 기기 안에서만 번역합니다.
 * 글자 인식은 ML Kit(오프라인), 번역은 Gemma 4(LiteRT-LM)를 씁니다.
 */
class OfflineTranslator(
    private val context: Context,
    private val lang: String,
    private val modelPath: String,
    private val glossary: String
) {
    private val recognizer =
        if (lang == "ja") TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
        else TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private var llm: Engine? = null
    private val recent = ArrayDeque<String>()
    private val prefs = context.getSharedPreferences("offline", Context.MODE_PRIVATE)

    /** 모델을 미리 메모리에 올려 첫 번역을 빠르게 합니다. */
    suspend fun warmUp() { loadEngine() }

    // GPU가 훨씬 빠르지만 일부 기기에서 죽을 수 있어요. 시작 전에 표시를 남기고, 표시가 남은 채 앱이 죽었다면 다음부터 CPU만 씁니다.
    private suspend fun loadEngine(): Engine = withContext(Dispatchers.IO) {
        llm ?: run {
            if (prefs.getBoolean("gpu_pending", false)) {
                prefs.edit().putBoolean("gpu", false).remove("gpu_pending").commit()
            }
            var engine: Engine? = null
            if (prefs.getBoolean("gpu", true)) {
                prefs.edit().putBoolean("gpu_pending", true).commit()
                engine = try {
                    Engine(EngineConfig(modelPath = modelPath, backend = Backend.GPU(), cacheDir = context.cacheDir.path))
                        .also { it.initialize() }
                } catch (e: Throwable) {
                    prefs.edit().putBoolean("gpu", false).remove("gpu_pending").commit()
                    null
                }
            }
            val ready = engine ?: Engine(
                EngineConfig(modelPath = modelPath, backend = Backend.CPU(), cacheDir = context.cacheDir.path)
            ).also { it.initialize() }
            llm = ready
            ready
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
            // 후리가나(한자 옆 작은 글자)는 본문에서 빼고, 이름 읽는 법 힌트로만 씁니다.
            val largest = members.maxOf { it.glyph }
            val small = if (lang == "ja") members.filter { it.glyph < largest * 0.55f } else emptyList()
            val main = members - small.toSet()
            val vertical = lang == "ja" && main.count { it.vertical } * 2 > main.size
            val source = join(main, vertical)
            if (!isSource(source)) return@mapNotNull null
            val furigana = join(small.filter { l -> l.text.all { it in '぀'..'ヿ' || it == 'ー' } }, vertical)
            val glyph = main.map { it.glyph }.sorted()[main.size / 2]
            // 후리가나까지 포함한 글자 영역 전체를 덮어야 원문이 삐져나오지 않습니다.
            val box = Rect(members[0].box)
            members.forEach { box.union(it.box) }
            val pad = (glyph * 0.3f).toInt()
            box.inset(-pad, -pad)
            box.intersect(0, 0, bitmap.width, bitmap.height)
            Prepared(source, furigana, box, glyph, vertical, backgroundOf(bitmap, box))
        }.sortedWith(compareBy({ it.box.top / 200 }, { -it.box.right })) // 위에서 아래, 오른쪽에서 왼쪽
        if (items.isEmpty()) return

        // 번역이 한 줄씩 완성될 때마다 바로 화면에 올립니다.
        translateAll(items) { i, ko ->
            val item = items.getOrNull(i) ?: return@translateAll
            withContext(Dispatchers.Main) {
                onBubble(Bubble(item.box, ko, item.glyph, item.vertical, item.background))
            }
        }
    }

    private suspend fun translateAll(items: List<Prepared>, onEach: suspend (Int, String) -> Unit) =
        withContext(Dispatchers.IO) {
            val engine = loadEngine()
            val source = if (lang == "ja") "Japanese" else "English"
            val glossaryText = if (glossary.isBlank()) "" else
                "Glossary (use EXACTLY these Korean names and terms):\n$glossary\n\n"
            val context = if (recent.isEmpty()) "" else
                "Earlier lines (keep names and speech style consistent):\n" + recent.joinToString("\n") { "- $it" } + "\n\n"
            val lines = items.mapIndexed { i, item ->
                val hint = if (item.furigana.isBlank()) "" else "   [furigana: ${item.furigana}]"
                "${i + 1}. ${item.source}$hint"
            }
            val prompt = "You are an expert $source-to-Korean manga localizer for an official Korean publisher.\n" +
                "Below are numbered lines from ONE manga page, read by OCR in reading order. The OCR can contain small mistakes; " +
                "infer the intended words from context. [furigana] is the reading of kanji in that line - use it to read " +
                "personal names correctly, and write names the way Korean official releases do (e.g. 昴 [すばる] => 스바루).\n\n" +
                "Rules:\n" +
                "- Translate the meaning and feeling, not word by word, in natural colloquial Korean. Keep 반말/존댓말 consistent per speaker.\n" +
                "- Correct Korean word spacing (띄어쓰기). Keep \"…\", \"!\" and \"?\". Short enough for a speech bubble. No notes.\n" +
                "- Output ONLY a JSON array of exactly ${items.size} Korean strings in the same order.\n\n" +
                "Examples: まさかもう… => \"설마 벌써…\" / 早く着きすぎたな… => \"너무 일찍 왔네…\" / えっ… => \"어…?\"\n\n" +
                glossaryText + context + "Lines:\n" + lines.joinToString("\n")

            val extractor = StringArrayExtractor()
            var index = 0
            var received = 0
            engine
                .createConversation(ConversationConfig(samplerConfig = SamplerConfig(topK = 10, topP = 0.95, temperature = 0.2)))
                .use { conversation ->
                    conversation.sendMessageAsync(prompt).collect { chunk ->
                        for (ko in extractor.feed(chunk.toString())) {
                            received++
                            val text = ko.trim()
                            if (text.isNotEmpty()) {
                                recent.addLast(text)
                                if (recent.size > 4) recent.removeFirst()
                                onEach(index, text)
                            }
                            index++
                        }
                    }
                }
            prefs.edit().remove("gpu_pending").apply() // 한 번 끝까지 돌았으니 이 기기에서 GPU가 안전합니다.
            if (received == 0) throw EmptyResult("오프라인 번역 결과를 읽지 못했어요")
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
        // 후리가나는 크기가 작아도 바로 옆에 있으면 함께 묶습니다.
        return Rect.intersects(grown, b.box) && small >= large * 0.3f
    }

    // 세로쓰기는 오른쪽 줄부터, 가로쓰기는 위에서부터 이어 붙입니다.
    private fun join(lines: List<OcrLine>, vertical: Boolean): String {
        val ordered = if (vertical) lines.sortedByDescending { it.box.centerX() } else lines.sortedBy { it.box.top }
        if (lang == "ja") return ordered.joinToString("") { it.text }
        val joined = ordered.joinToString("\n") { it.text }.replace("-\n", "").replace("\n", " ")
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
