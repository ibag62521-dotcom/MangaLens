package com.example.mangalens

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.tasks.await
import java.util.concurrent.ConcurrentHashMap

// glyph: 원문 글자 하나의 크기(px), background: 말풍선 바탕색
data class Bubble(val box: Rect, val text: String, val glyph: Int, val vertical: Boolean, val background: Int)

private data class Line(val box: Rect, val text: String) {
    val vertical get() = box.height() > box.width() * 1.2f
    val glyph get() = minOf(box.width(), box.height())
}

private const val SCALE = 1.5f

class MangaTranslator(private val lang: String) {
    private val recognizer =
        if (lang == "ja") TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
        else TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    private val translator = Translation.getClient(
        TranslatorOptions.Builder()
            .setSourceLanguage(if (lang == "ja") TranslateLanguage.JAPANESE else TranslateLanguage.ENGLISH)
            .setTargetLanguage(TranslateLanguage.KOREAN)
            .build()
    )

    suspend fun prepare() { translator.downloadModelIfNeeded().await() }

    private val cache = ConcurrentHashMap<String, String>()

    suspend fun translate(bitmap: Bitmap): List<Bubble> {
        // 작은 글자를 잘 읽도록 확대해서 인식한 뒤 좌표를 되돌립니다.
        val big = Bitmap.createScaledBitmap(
            bitmap, (bitmap.width * SCALE).toInt(), (bitmap.height * SCALE).toInt(), true
        )
        val result = recognizer.process(InputImage.fromBitmap(big, 0)).await()
        big.recycle()

        val lines = result.textBlocks.flatMap { it.lines }.mapNotNull { line ->
            val b = line.boundingBox ?: return@mapNotNull null
            val box = Rect(
                (b.left / SCALE).toInt(), (b.top / SCALE).toInt(),
                (b.right / SCALE).toInt(), (b.bottom / SCALE).toInt()
            )
            // 상태 표시줄(시계, 배터리)은 건너뜁니다.
            if (box.bottom < bitmap.height * 0.035f) null else Line(box, line.text)
        }

        val prepared = group(lines).mapNotNull { members ->
            // 일본어의 후리가나(한자 옆 작은 글자)는 번역을 방해하므로 뺍니다.
            val largest = members.maxOf { it.glyph }
            val main = if (lang == "ja") members.filter { it.glyph >= largest * 0.55f } else members
            val vertical = lang == "ja" && main.count { it.vertical } * 2 > main.size
            val source = join(main, vertical)
            if (!isSource(source)) return@mapNotNull null
            val box = Rect(main[0].box)
            main.forEach { box.union(it.box) }
            val glyph = main.map { it.glyph }.sorted()[main.size / 2]
            source to Bubble(box, "", glyph, vertical, backgroundOf(bitmap, box))
        }

        // 여러 말풍선을 동시에 번역하고, 한 번 번역한 문장은 다시 쓰지 않고 저장해 둡니다.
        return coroutineScope {
            prepared.map { (source, bubble) ->
                async {
                    val text = cache[source]
                        ?: translator.translate(source).await().also { cache[source] = it }
                    bubble.copy(text = text)
                }
            }.awaitAll()
        }
    }

    // 가까이 있고 크기가 비슷한 줄을 한 말풍선으로 묶어 문장이 끊기지 않게 합니다.
    private fun group(lines: List<Line>): List<List<Line>> {
        val groups = mutableListOf<MutableList<Line>>()
        for (line in lines) {
            val near = groups.filter { g -> g.any { close(it, line) } }
            val merged = mutableListOf(line)
            near.forEach { merged.addAll(it) }
            groups.removeAll { g -> near.any { it === g } }
            groups.add(merged)
        }
        return groups
    }

    private fun close(a: Line, b: Line): Boolean {
        val small = minOf(a.glyph, b.glyph)
        val large = maxOf(a.glyph, b.glyph)
        val gap = (large * 0.6f).toInt()
        val grown = Rect(a.box).apply { inset(-gap, -gap) }
        // 후리가나는 크기가 작아도 바로 옆에 있으면 함께 묶습니다.
        return Rect.intersects(grown, b.box) && small >= large * 0.3f
    }

    // 세로쓰기는 오른쪽 줄부터, 가로쓰기는 위에서부터 이어 붙입니다.
    private fun join(lines: List<Line>, vertical: Boolean): String {
        val ordered = if (vertical) lines.sortedByDescending { it.box.centerX() }
        else lines.sortedBy { it.box.top }
        if (lang == "ja") return ordered.joinToString("") { it.text }
        val joined = ordered.joinToString("\n") { it.text }.replace("-\n", "").replace("\n", " ")
        // 전부 대문자인 만화 글씨는 소문자 문장으로 바꿔야 번역이 잘 됩니다.
        return joined.lowercase()
            .replace(Regex("(^|[.!?]\\s+)([a-z])")) { it.groupValues[1] + it.groupValues[2].uppercase() }
            .replace(Regex("\\bi\\b"), "I")
    }

    private fun isSource(s: String) =
        if (lang == "ja") s.any { it in '\u3040'..'\u30ff' || it in '\u4e00'..'\u9fff' }
        else s.count { it in 'a'..'z' || it in 'A'..'Z' } >= 2

    // 글자 영역 테두리에서 가장 밝기가 중간인 색을 바탕색으로 사용합니다.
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
        translator.close()
    }
}
