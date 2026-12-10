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

    /** quick = 화면 전체만 한 번 빠르게 읽기(번역 요청을 일찍 시작하려고). 아니면 조각 확대 읽기까지 모두 합니다. */
    suspend fun scan(bitmap: Bitmap, crop: Rect, quick: Boolean = false): List<OcrItem> {
        val region = Bitmap.createBitmap(bitmap, crop.left, crop.top, crop.width(), crop.height())
        val raw = try {
            // 작은 글자(후리가나·작은 대사·그림 속 글씨): 화면을 칸 사이 흰 여백에서 위아래로 나눠 2배로 키워 읽습니다.
            val small = if (quick) emptyList() else readTiles(region)
            // 큰 글자(강조 대사·제목): 화면 전체를 원래 크기로 한 번 더 읽습니다. 크게 키운 조각에서는 놓치기 쉬운 큰 글씨를 잡습니다.
            val large = recognize(region, 1f, 0)
            // 아주 큰 글씨(제목, 「それで十分」 같은 강조 대사, 손글씨 외침)는 글자 인식기가 오히려 못 찾습니다.
            // 화면을 절반으로 줄여 한 번 더 읽으면 보통 크기가 되어 잡힙니다.
            val huge = recognize(region, 0.5f, 0)
            merge(small, large + huge.filter { it.glyph >= 40 })
        } finally {
            if (region !== bitmap) region.recycle()
        }
        val lines = raw.map { OcrLine(Rect(it.box).apply { offset(crop.left, crop.top) }, it.text) }
        return group(lines).mapNotNull { members ->
            // 후리가나(한자 옆 작은 글자)는 본문에서 빼고, 이름 읽는 법 힌트로만 씁니다.
            // (예전에는 '가장 큰 글자의 55%보다 작은 줄'을 모두 후리가나로 보고 지워서, 큰 강조 글자 옆의 보통 대사가 사라졌습니다)
            val small = members.filter { isFurigana(it, members) }
            val main = members - small.toSet()
            if (main.isEmpty()) return@mapNotNull null
            val vertical = lang == "ja" && main.count { it.vertical } * 2 > main.size
            val source = join(main, vertical)
            if (!isSource(source)) return@mapNotNull null
            val furigana = join(small, vertical, " ")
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

    private fun kanaOnly(s: String) = s.isNotEmpty() && s.all { it in '\u3040'..'\u30ff' || it == 'ー' }

    /** 후리가나: 가나로만 된 작은 줄이, 더 큰 본문 줄 바로 옆(세로쓰기) 또는 바로 위(가로쓰기)에 본문 범위 안으로 붙어 있는 것 */
    private fun isFurigana(t: OcrLine, all: List<OcrLine>): Boolean {
        if (lang != "ja" || !kanaOnly(t.text)) return false
        return all.any { b ->
            if (b === t || t.glyph >= b.glyph * 0.65f) return@any false
            if (b.vertical) {
                val gap = maxOf(t.box.left - b.box.right, b.box.left - t.box.right)
                val along = minOf(t.box.bottom, b.box.bottom) - maxOf(t.box.top, b.box.top)
                gap <= b.glyph * 0.6f && along >= t.box.height() * 0.7f
            } else {
                val gap = maxOf(t.box.top - b.box.bottom, b.box.top - t.box.bottom)
                val along = minOf(t.box.right, b.box.right) - maxOf(t.box.left, b.box.left)
                gap <= b.glyph * 0.6f && along >= t.box.width() * 0.7f
            }
        }
    }

    /** 한 장의 그림을 배율 scale로 키워 읽고, 원래 좌표(세로로 dy만큼 내려간 위치)로 되돌립니다. */
    private suspend fun recognize(src: Bitmap, scale: Float, dy: Int, dx: Int = 0): List<OcrLine> {
        val input = if (kotlin.math.abs(scale - 1f) > 0.01f) Bitmap.createScaledBitmap(src, (src.width * scale).toInt(), (src.height * scale).toInt(), true) else src
        try {
            val result = recognizer.process(InputImage.fromBitmap(input, 0)).await()
            val k = if (input === src) 1f else scale
            return result.textBlocks.flatMap { it.lines }.mapNotNull { line ->
                val b = line.boundingBox ?: return@mapNotNull null
                if (line.text.isBlank()) return@mapNotNull null
                OcrLine(Rect((b.left / k).toInt() + dx, (b.top / k).toInt() + dy, (b.right / k).toInt() + dx, (b.bottom / k).toInt() + dy), line.text)
            }
        } finally {
            if (input !== src) input.recycle()
        }
    }

    /** 화면을 위아래로 몇 조각 내되, 글자가 잘리지 않도록 칸 사이의 흰 여백(잉크가 가장 적은 가로줄)에서 자릅니다. */
    private fun cutRows(region: Bitmap, n: Int): List<Int> {
        val w = 135
        val h = (region.height * w.toFloat() / region.width).toInt().coerceAtLeast(n * 3)
        val thumb = Bitmap.createScaledBitmap(region, w, h, true)
        val px = IntArray(w * h)
        thumb.getPixels(px, 0, w, 0, 0, w, h)
        thumb.recycle()
        val ink = IntArray(h) { y ->
            var c = 0
            for (x in 0 until w) {
                val p = px[y * w + x]
                if ((Color.red(p) * 3 + Color.green(p) * 6 + Color.blue(p)) / 10 < 150) c++
            }
            c
        }
        val f = region.height.toFloat() / h
        val cuts = mutableListOf(0)
        for (i in 1 until n) {
            val ideal = i * h / n
            val window = h / (n * 3)
            var best = ideal
            var bestInk = Int.MAX_VALUE
            for (y in (ideal - window).coerceAtLeast(1)..(ideal + window).coerceAtMost(h - 2)) {
                val v = ink[y - 1] + ink[y] + ink[y + 1]
                if (v < bestInk || (v == bestInk && kotlin.math.abs(y - ideal) < kotlin.math.abs(best - ideal))) { best = y; bestInk = v }
            }
            cuts.add((best * f).toInt())
        }
        cuts.add(region.height)
        return cuts
    }

    private suspend fun readTiles(region: Bitmap): List<OcrLine> {
        val n = when {
            region.height > region.width * 2.6f -> 4
            region.height > region.width * 1.4f -> 3
            else -> 2
        }
        val cuts = cutRows(region, n)
        val pad = maxOf(24, region.width / 10) // 세로 대사가 잘리지 않도록 충분히 겹쳐 읽습니다
        val out = mutableListOf<OcrLine>()
        for (i in 0 until n) {
            val top = (cuts[i] - pad).coerceAtLeast(0)
            val bottom = (cuts[i + 1] + pad).coerceAtMost(region.height)
            if (bottom - top < 16) continue
            val tile = Bitmap.createBitmap(region, 0, top, region.width, bottom - top)
            try {
                out += recognize(tile, minOf(2f, 2200f / tile.width), top)
                // 좁은 세로쓰기, 작은 대사: 좌우를 겹쳐 자르고 더 크게 확대합니다.
                if (lang == "ja" && tile.width >= 160) {
                    val mid = tile.width / 2
                    val overlap = maxOf(24, tile.width / 8)
                    for ((left, right) in listOf(0 to minOf(tile.width, mid + overlap), maxOf(0, mid - overlap) to tile.width)) {
                        val part = Bitmap.createBitmap(tile, left, 0, right - left, tile.height)
                        try {
                            val scale = minOf(3f, 2200f / maxOf(part.width, part.height))
                            out += recognize(part, scale, top, left)
                        } finally {
                            if (part !== tile) part.recycle()
                        }
                    }
                }
            } finally {
                if (tile !== region) tile.recycle()
            }
        }
        return out
    }

    private fun area(r: Rect) = r.width().toLong() * r.height()
    private fun overlap(a: Rect, b: Rect): Long {
        val r = Rect(a)
        return if (r.intersect(b)) area(r) else 0L
    }

    // 같은 줄(세로면 같은 열, 가로면 같은 행)에 놓인 두 조각인지
    private fun collinear(a: OcrLine, b: OcrLine): Boolean {
        val g = maxOf(a.glyph, b.glyph)
        return if (a.vertical || b.vertical)
            kotlin.math.abs(a.box.centerX() - b.box.centerX()) <= g * 0.5f && a.box.top < b.box.bottom && b.box.top < a.box.bottom
        else
            kotlin.math.abs(a.box.centerY() - b.box.centerY()) <= g * 0.5f && a.box.left < b.box.right && b.box.left < a.box.right
    }

    // 자른 자리에 걸쳐 두 조각으로 읽힌 줄을 하나로 잇습니다. 겹쳐 읽힌 글자는 한 번만 남깁니다.
    private fun stitch(a: OcrLine, b: OcrLine): OcrLine {
        val vertical = a.vertical || b.vertical
        val (first, second) = if (vertical) (if (a.box.top <= b.box.top) a to b else b to a)
            else (if (a.box.left <= b.box.left) a to b else b to a)
        val overlapPx = if (vertical) first.box.bottom - second.box.top else first.box.right - second.box.left
        val guess = (overlapPx / maxOf(1f, minOf(first.glyph, second.glyph).toFloat())).toInt().coerceIn(0, second.text.length)
        val exact = (minOf(first.text.length, second.text.length) downTo 1).firstOrNull { first.text.endsWith(second.text.take(it)) }
        val k = if (exact != null && exact >= guess - 1) exact else guess
        return OcrLine(Rect(first.box).apply { union(second.box) }, first.text + second.text.drop(k))
    }

    /** 조각 읽기 결과를 기준으로, 겹쳐 두 번 읽힌 줄은 하나로, 잘린 줄은 이어 붙이고, 전체 읽기에서만 잡힌 큰 글자를 더합니다. */
    private fun merge(tiles: List<OcrLine>, whole: List<OcrLine>): List<OcrLine> {
        val kept = mutableListOf<OcrLine>()
        fun staggered(k: OcrLine, l: OcrLine): Boolean {
            val g = maxOf(k.glyph, l.glyph) / 2
            return if (k.vertical || l.vertical)
                (k.box.top < l.box.top - g && k.box.bottom < l.box.bottom - g) || (l.box.top < k.box.top - g && l.box.bottom < k.box.bottom - g)
            else
                (k.box.left < l.box.left - g && k.box.right < l.box.right - g) || (l.box.left < k.box.left - g && l.box.right < k.box.right - g)
        }
        for (l in tiles.sortedByDescending { it.text.length }) {
            // 잘린 자리에 걸친 같은 줄의 다른 조각이면 이어 붙이고, 같은 줄을 두 번 읽은 것이면(60% 이상 겹침) 긴 쪽만 남깁니다.
            val piece = kept.indexOfFirst { k -> collinear(k, l) && staggered(k, l) }
            when {
                piece >= 0 -> kept[piece] = stitch(kept[piece], l)
                kept.any { k -> collinear(k, l) && overlap(k.box, l.box) * 10 >= minOf(area(k.box), area(l.box)) * 7 } -> {}
                else -> kept += l
            }
        }
        for (w in whole) {
            if (kept.none { k -> collinear(k, w) && overlap(k.box, w.box) * 10 >= minOf(area(k.box), area(w.box)) * 7 }) kept += w
        }
        return kept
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
        // 한 말풍선 안의 이웃한 줄: 줄 사이에 후리가나가 끼면 간격이 글자 1개 폭까지 벌어집니다. 줄 방향으로 서로 겹칠 때만 묶습니다.
        if (small >= large * 0.5f) {
            if (a.vertical && b.vertical) {
                val gap = maxOf(a.box.left - b.box.right, b.box.left - a.box.right)
                val along = minOf(a.box.bottom, b.box.bottom) - maxOf(a.box.top, b.box.top)
                if (gap <= large * 1.0f && along >= minOf(a.box.height(), b.box.height()) * 0.3f) return true
            } else if (!a.vertical && !b.vertical) {
                val gap = maxOf(a.box.top - b.box.bottom, b.box.top - a.box.bottom)
                val along = minOf(a.box.right, b.box.right) - maxOf(a.box.left, b.box.left)
                if (gap <= large * 0.9f && along >= minOf(a.box.width(), b.box.width()) * 0.3f) return true
            }
        }
        val gap = (large * 0.6f).toInt()
        val grown = Rect(a.box).apply { inset(-gap, -gap) }
        if (!Rect.intersects(grown, b.box)) return false
        if (small >= large * 0.3) return true
        // 아주 작은 후리가나(가나만으로 된 작은 줄)도 본문 바로 옆에 붙어 있으면 같은 말풍선으로 묶습니다.
        // (따로 떨어지면 별개의 대사로 잘못 보내져 번역이 엉뚱해집니다)
        val (tiny, big) = if (a.glyph < b.glyph) a to b else b to a
        val kana = tiny.text.isNotEmpty() && tiny.text.all { it in '\u3040'..'\u30ff' || it == 'ー' }
        val tight = Rect(big.box).apply { inset(-(big.glyph * 0.4f).toInt(), -(big.glyph * 0.4f).toInt()) }
        return lang == "ja" && kana && Rect.intersects(tight, tiny.box)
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

    private fun backgroundOf(bitmap: Bitmap, box: Rect): Int = paperColor(bitmap, box)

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
