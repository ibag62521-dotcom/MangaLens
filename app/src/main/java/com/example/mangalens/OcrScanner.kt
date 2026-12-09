package com.example.mangalens

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.tasks.await

private data class OcrLine(val box: Rect, val text: String) {
    val vertical get() = box.height() > box.width() * 1.2f
    val glyph get() = minOf(box.width(), box.height())
}

/** 말풍선 하나로 묶은 글자 인식 결과 */
class OcrItem(
    val source: String,
    val furigana: String,
    val box: Rect,
    val glyph: Int,
    val vertical: Boolean,
    val background: Int
)

/** 기기 안에서 글자를 찾아(오프라인) 말풍선 단위로 묶습니다. 장면이 얼마나 복잡한지 가늠하는 데도 씁니다. */
class OcrScanner(private val lang: String) {
    private val recognizer =
        if (lang == "ja") TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
        else TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    suspend fun scan(bitmap: Bitmap, crop: Rect): List<OcrItem> {
        val region = Bitmap.createBitmap(bitmap, crop.left, crop.top, crop.width(), crop.height())
        // 후리가나 같은 작은 글자는 키워서 읽어야 정확합니다. 화면이 작으면 1.5배로 키워 인식합니다.
        // 해상도가 높은 폰에서는 글자 인식이 오래 걸리므로, 키운 뒤의 긴 변이 3300px을 넘지 않게 배율을 줄입니다.
        val scale = minOf(1.5f, 3300f / maxOf(region.width, region.height)).let { if (it < 1.05f) 1f else it }
        val input = if (scale > 1f) Bitmap.createScaledBitmap(
            region, (region.width * scale).toInt(), (region.height * scale).toInt(), true
        ) else region
        val result = try {
            recognizer.process(InputImage.fromBitmap(input, 0)).await()
        } finally {
            if (input !== region) input.recycle()
            region.recycle()
        }
        val lines = result.textBlocks.flatMap { it.lines }.mapNotNull { line ->
            val b = line.boundingBox ?: return@mapNotNull null
            val box = Rect((b.left / scale).toInt(), (b.top / scale).toInt(), (b.right / scale).toInt(), (b.bottom / scale).toInt())
            OcrLine(box.apply { offset(crop.left, crop.top) }, line.text)
        }
        return group(lines).mapNotNull { members ->
            // 후리가나(한자 옆 작은 글자)는 본문에서 빼고, 이름 읽는 법 힌트로만 씁니다.
            val largest = members.maxOf { it.glyph }
            val small = if (lang == "ja") members.filter { it.glyph < largest * 0.55f } else emptyList()
            val main = members - small.toSet()
            if (main.isEmpty()) return@mapNotNull null
            val vertical = lang == "ja" && main.count { it.vertical } * 2 > main.size
            val source = join(main, vertical)
            if (!isSource(source)) return@mapNotNull null
            val furigana = join(small.filter { l -> l.text.all { it in '぀'..'ヿ' || it == 'ー' } }, vertical, " ")
            val glyph = main.map { it.glyph }.sorted()[main.size / 2]
            // 후리가나까지 포함한 글자 영역 전체를 덮어야 원문이 삐져나오지 않습니다.
            val box = Rect(members[0].box)
            members.forEach { box.union(it.box) }
            val pad = (glyph * 0.3f).toInt()
            box.inset(-pad, -pad)
            box.intersect(0, 0, bitmap.width, bitmap.height)
            OcrItem(source, furigana, box, glyph, vertical, backgroundOf(bitmap, box))
        }.sortedWith(compareBy({ it.box.top / maxOf(120, it.glyph * 4) }, { -it.box.right })) // 위에서 아래, 같은 높이에선 오른쪽에서 왼쪽
    }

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
        if (!Rect.intersects(grown, b.box)) return false
        if (small >= large * 0.3) return true
        // 아주 작은 후리가나(가나만으로 된 작은 줄)도 본문 바로 옆에 붙어 있으면 같은 말풍선으로 묶습니다.
        // (따로 떨어지면 별개의 대사로 잘못 보내져 번역이 엉뚱해집니다)
        val (tiny, big) = if (a.glyph < b.glyph) a to b else b to a
        val kana = tiny.text.isNotEmpty() && tiny.text.all { it in '\u3040'..'\u30ff' || it == 'ー' }
        val tight = Rect(big.box).apply { inset(-(big.glyph * 0.4f).toInt(), -(big.glyph * 0.4f).toInt()) }
        return lang == "ja" && kana && Rect.intersects(tight, tiny.box)f
    }

    // 세로쓰기는 오른쪽 줄부터, 같은 줄 안에서는 위에서 아래로 읽습니다. (후리가나 조각들도 같은 순서)
    private fun readingOrder(lines: List<OcrLine>, vertical: Boolean): List<OcrLine> {
        if (!vertical) return lines.sortedWith(compareBy({ it.box.top / maxOf(1, it.glyph) }, { it.box.left }))
        val result = mutableListOf<OcrLine>()
        val rest = lines.sortedByDescending { it.box.centerX() }.toMutableList()
        while (rest.isNotEmpty()) {
            val first = rest.first()
            val column = rest.filter { kotlin.math.abs(it.box.centerX() - first.box.centerX()) <= first.glyph * 0.6f }
            rest.removeAll(column.toSet())
            result.addAll(column.sortedBy { it.box.top })
        }
        return result
    }

    private fun join(lines: List<OcrLine>, vertical: Boolean, separator: String = ""): String {
        val ordered = readingOrder(lines, vertical)
        if (lang == "ja") return ordered.joinToString(separator) { it.text }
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

    /** 글자 인식 모델은 처음 쓸 때 불러오느라 느립니다. 미리 한 번 돌려 둡니다. */
    suspend fun warmUp() {
        runCatching {
            val blank = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
            recognizer.process(InputImage.fromBitmap(blank, 0)).await()
            blank.recycle()
        }
    }

    fun close() = recognizer.close()

    companion object {
        /** 가까이 붙어 있는 글자 영역끼리 묶습니다. 서로 다른 말풍선을 하나로 합치지 않기 위해 씁니다. */
        fun clusters(items: List<OcrItem>, gapFactor: Float = 1.2f): List<List<OcrItem>> {
            val groups = mutableListOf<MutableList<OcrItem>>()
            for (item in items) {
                val near = groups.filter { g ->
                    g.any { o ->
                        val gap = (maxOf(item.glyph, o.glyph) * gapFactor).toInt()
                        Rect.intersects(Rect(o.box).apply { inset(-gap, -gap) }, item.box)
                    }
                }
                val merged = mutableListOf(item)
                near.forEach { merged.addAll(it) }
                groups.removeAll { g -> near.any { it === g } }
                groups.add(merged)
            }
            return groups
        }

        /** 글자가 적고 단순한 장면은 가벼운 모델로, 많거나 세로쓰기가 섞인 장면은 성능 좋은 모델로 보냅니다. */
        fun tierFor(items: List<OcrItem>, lang: String): Tier {
            val chars = items.sumOf { it.source.length }
            val vertical = items.count { it.vertical }
            // 가벼운 모델은 오역이 잦아서, 정말 짧은 장면(말풍선 2개 이하, 짧은 대사)에만 씁니다.
            val simple = items.size <= 2 && chars <= (if (lang == "ja") 24 else 60) && !(vertical > 0 && chars > 16)
            return if (simple) Tier.LIGHT else Tier.STRONG
        }
    }
}
