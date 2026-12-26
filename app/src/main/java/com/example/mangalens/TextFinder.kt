package com.example.mangalens

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.tasks.await

/** 오프라인 번역에 넘기는 글 덩어리 (가까운 줄을 묶은 것) */
class OcrItem(val source: String, val furigana: String, val box: Rect, val glyph: Int, val vertical: Boolean, val background: Int)

fun Rect.toBox() = Box(left, top, right, bottom)
fun Box.toRect() = Rect(l, t, r, b)

/**
 * 기기 안의 글자 인식(ML Kit). 번역은 Gemini가 그림을 보고 직접 하고, 이 결과는 두 가지에만 씁니다.
 *  ① 번역이 덮지 못한 원문 줄 찾기(놓친 글자 다시 번역)  ② 번역 상자를 원문 크기에 맞게 넓히기
 * 그리고 인터넷이 안 될 때 오프라인 번역의 입력으로 씁니다.
 */
class TextFinder(private val lang: String) {
    private val recognizer =
        if (lang == "ja") TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
        else TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    /** 화면(crop 부분)의 글자 줄들. 좌표는 화면 기준입니다. */
    suspend fun read(bitmap: Bitmap, crop: Rect): List<Line> {
        val region = if (crop.left == 0 && crop.top == 0 && crop.width() == bitmap.width && crop.height() == bitmap.height) bitmap
            else Bitmap.createBitmap(bitmap, crop.left, crop.top, crop.width(), crop.height())
        val long = maxOf(region.width, region.height)
        // 초고해상도(QHD+ 등) 화면은 긴 변 2200px로 맞춰 인식률을 유지하면서 기기 OCR 속도를 높입니다.
        val scale = if (long > 2200) 2200f / long else 1f
        val input = if (scale < 1f) {
            Bitmap.createScaledBitmap(region, (region.width * scale).toInt().coerceAtLeast(1), (region.height * scale).toInt().coerceAtLeast(1), true)
        } else region
        try {
            val result = recognizer.process(InputImage.fromBitmap(input, 0)).await()
            return result.textBlocks.flatMap { it.lines }.mapNotNull { l ->
                val r = l.boundingBox ?: return@mapNotNull null
                Line(
                    Box(
                        (r.left / scale).toInt() + crop.left,
                        (r.top / scale).toInt() + crop.top,
                        (r.right / scale).toInt() + crop.left,
                        (r.bottom / scale).toInt() + crop.top
                    ),
                    l.text
                )
            }
        } finally {
            if (input !== region && input !== bitmap) input.recycle()
            if (region !== bitmap) region.recycle()
        }
    }

    /** 가까운 줄끼리 묶어 말풍선 단위로 만듭니다. (오프라인 번역·점검용) */
    fun blocks(lines: List<Line>, bitmap: Bitmap): List<OcrItem> {
        val real = lines.filter { l ->
            val foreign = if (lang == "ja") hasJapanese(l.text) else l.text.count { c -> c.isLetter() } >= 2
            foreign && !(l.text.count(::isHangul) >= 2 && !hasJapanese(l.text))
        }
        val groups = mutableListOf<MutableList<Line>>()
        for (l in real) {
            val g = minOf(l.box.w, l.box.h)
            val near = groups.filter { grp -> grp.any { o -> o.box.grow(maxOf(g, minOf(o.box.w, o.box.h))).overlap(l.box) > 0 } }
            val merged = mutableListOf(l)
            near.forEach { merged.addAll(it) }
            groups.removeAll { grp -> near.any { it === grp } }
            groups.add(merged)
        }
        return groups.map { grp ->
            val vertical = lang == "ja" && grp.count { it.box.h > it.box.w * 1.2 } * 2 > grp.size
            // 세로쓰기는 오른쪽 줄부터, 가로쓰기는 위 줄부터 읽습니다.
            val ordered = if (vertical) grp.sortedByDescending { it.box.r } else grp.sortedBy { it.box.t }
            // 한자 줄 옆에 붙은 작은 가나 줄(후리가나)은 본문에 섞어 중복 번역되지 않도록 따로 뺍니다.
            val kanjiLines = if (lang == "ja") ordered.filter { it.text.any(::isKanji) } else emptyList()
            val mainThick = if (kanjiLines.isNotEmpty()) kanjiLines.map { minOf(it.box.w, it.box.h) }.sorted()[kanjiLines.size / 2] else 0
            val (ruby, main0) = if (kanjiLines.isNotEmpty() && ordered.size > 1) {
                ordered.partition { it.text.none(::isKanji) && it.text.any(::isKana) && minOf(it.box.w, it.box.h) * 10 <= mainThick * 8 }
            } else emptyList<Line>() to ordered
            val main = main0.ifEmpty { ordered }
            val box = grp.fold(grp[0].box) { a, l -> a.union(l.box) }
            val glyph = main.map { minOf(it.box.w, it.box.h) }.sorted()[main.size / 2]
            val rect = box.grow(glyph / 4).toRect().apply { intersect(0, 0, bitmap.width, bitmap.height) }
            val sep = if (lang == "ja") "" else " "
            OcrItem(main.joinToString(sep) { it.text }, ruby.joinToString(sep) { it.text }, rect, glyph, vertical, paperColor(bitmap, rect))
        }.sortedWith(compareBy({ it.box.top / 200 }, { -it.box.right }))
    }

    suspend fun warmUp() {
        runCatching {
            val blank = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
            recognizer.process(InputImage.fromBitmap(blank, 0)).await()
            blank.recycle()
        }
    }

    fun close() = recognizer.close()
}
