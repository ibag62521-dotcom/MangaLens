package com.example.mangalens

import android.graphics.Rect
import org.json.JSONArray

// 스트리밍으로 도착하는 JSON 문자열 배열에서, 완성된 문자열을 하나씩 꺼냅니다.
class StringArrayExtractor {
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

/** 글자 인식(OCR)으로 찾은 줄들을 번호 붙여 보내고, 번역 문자열 배열을 받는 프롬프트 */
fun translationPrompt(
    lang: String,
    items: List<OcrItem>,
    glossary: String,
    recent: List<String>,
    hasImage: Boolean
): String {
    val source = if (lang == "ja") "Japanese" else "English"
    val glossaryText = if (glossary.isBlank()) "" else
        "Glossary (use EXACTLY these Korean names and terms):\n$glossary\n\n"
    val context = if (recent.isEmpty()) "" else
        "Earlier lines (keep names and speech style consistent):\n" + recent.joinToString("\n") { "- $it" } + "\n\n"
    val lines = items.mapIndexed { i, item ->
        val hint = if (item.furigana.isBlank()) "" else "   [furigana: ${item.furigana}]"
        "${i + 1}. ${item.source}$hint"
    }
    val imageNote = if (hasImage)
        "The attached image is the full manga page. The OCR lines may be wrong or incomplete: check every line against the image " +
            "and fix misread characters (the image is the truth). If a line is not dialogue (sound effect, page number, app or browser UI, noise), " +
            "output an empty string \"\" for it.\n"
    else "The OCR can contain small mistakes; infer the intended words from context. If a line is clearly noise, output \"\" for it.\n"
    return "You are an expert $source-to-Korean manga localizer for an official Korean publisher.\n" +
        "Below are numbered lines from ONE manga page, read by OCR in reading order. $imageNote" +
        "[furigana] is the reading of kanji in that line. Read ALL of it in order and never drop a syllable " +
        "(e.g. 薫子 [かおるこ] => 카오루코, NOT 카오코; 昴 [すばる] => 스바루). Write personal names the way official Korean releases do.\n\n" +
        "Rules:\n" +
        "- Translate the meaning and feeling, not word by word, in natural colloquial Korean. Keep 반말/존댓말 consistent per speaker.\n" +
        "- Translate EVERY content word (verbs, objects, adverbs); dropping a verb is an error. Double negatives keep their meaning: " +
        "〜ないやつじゃない = \"〜 안 할 사람이 아니다\" (e.g. あそこで謝りに行かないやつじゃないもの => \"거기서 사과하러 안 갈 애가 아니잖아\").\n" +
        "- Translate kanji words by MEANING, never by Korean hanja reading: 人 → 사람 (NOT 인), あの人 → 그 사람, 子 → 아이 (NOT 자), " +
        "大人 → 어른, 一人 → 혼자. Only names are transliterated.\n" +
        "- A sentence running across several lines must read as one Korean sentence split across them in order.\n" +
        "- Correct Korean word spacing (띄어쓰기). Keep \"…\", \"!\" and \"?\". Short enough for a speech bubble. No notes.\n" +
        "- Output ONLY a JSON array of exactly ${items.size} Korean strings in the same order.\n\n" +
        "Examples: まさかもう… => \"설마 벌써…\" / 早く着きすぎたな… => \"너무 일찍 왔네…\" / えっ… => \"어…?\"\n\n" +
        glossaryText + context + "Lines:\n" + lines.joinToString("\n")
}

/** 온라인(그림 포함) 번역용: 번호와 교정한 원문을 함께 받아, 줄이 밀리거나 글자 인식 오류가 번역에 섞이는 것을 막습니다. */
fun checkedPrompt(lang: String, items: List<OcrItem>, glossary: String, recent: List<String>): String {
    val base = translationPrompt(lang, items, glossary, recent, hasImage = true)
    val head = base.substringBefore("Lines:\n")
    val lines = base.substringAfter("Lines:\n")
    return head.replace(
        Regex("- Output ONLY a JSON array of exactly \\d+ Korean strings in the same order\\."),
        "- Output ONLY a JSON array of objects, one per numbered line, in order: " +
            "{\"i\": line number, \"s\": the original text AS YOU READ IT IN THE IMAGE (corrected), \"t\": Korean translation}.\n" +
            "- First read the line in the image and fix OCR mistakes in \"s\", then translate that corrected text into \"t\". " +
            "Optionally add \"k\": personal names in that line as \"原文=한글;原文=한글\". Never leave Japanese or English in \"t\". Never merge, split or reorder lines; use \"t\": \"\" for noise."
    ) + "Lines:\n" + lines
}

fun hasSourceScript(s: String) = s.any { it in '\u3040'..'\u30ff' || it in '\u4e00'..'\u9fff' }


private fun normalizedSource(text: String): String =
    java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFKC)
        .filter { it.isLetterOrDigit() }.lowercase()

/** 원문에서 OCR 줄을 찾습니다. 긴 줄은 제한된 인식 오류를 허용합니다. */
fun sourceMatches(read: String, ocr: String, allowRecognitionErrors: Boolean = false): Boolean {
    val text = normalizedSource(read)
    val line = normalizedSource(ocr)
    if (line.isEmpty() || text.isEmpty()) return false
    if (line in text) return true
    // 짧은 감탄사나 의성어는 한 글자만 달라도 다른 말로 봅니다.
    if (!allowRecognitionErrors) return false
    val tolerance = line.length / 5
    if (tolerance == 0 || line.length - text.length > tolerance) return false
    // 시작 위치가 다른 문자열을 허용하되, 글자의 순서까지 확인합니다.
    var previous = IntArray(text.length + 1)
    var current = IntArray(text.length + 1)
    for ((index, char) in line.withIndex()) {
        current[0] = index + 1
        for (j in 1..text.length) {
            current[j] = minOf(current[j - 1] + 1, previous[j] + 1,
                previous[j - 1] + if (char == text[j - 1]) 0 else 1)
        }
        val swap = previous
        previous = current
        current = swap
    }
    return previous.min() <= tolerance
}

fun overlapArea(a: Rect, b: Rect): Long {
    val overlap = Rect(a)
    return if (overlap.intersect(b)) overlap.width().toLong() * overlap.height() else 0L
}

/** 진단 기록 (adb logcat -s MangaLens). 화면에는 보이지 않습니다. */
fun mlog(s: String) { android.util.Log.i("MangaLens", s.take(900)) }

/**
 * 번역 상자를 칠할 '종이 색'을 고릅니다. 상자 안쪽을 고르게 훑어, 글자(어두운 점)를 뺀 가장 흔한 밝기의 색을 씁니다.
 * 예전에는 상자 바깥 테두리를 재서, 말풍선·해설 상자 밖의 그림이나 스크린톤이 섞여 회색 상자가 되곤 했습니다.
 */
fun paperColor(bitmap: android.graphics.Bitmap, box: android.graphics.Rect): Int {
    val count = IntArray(16)
    val r = LongArray(16); val g = LongArray(16); val b = LongArray(16)
    val steps = 24
    for (iy in 0..steps) for (ix in 0..steps) {
        val x = (box.left + box.width() * ix / steps).coerceIn(0, bitmap.width - 1)
        val y = (box.top + box.height() * iy / steps).coerceIn(0, bitmap.height - 1)
        val p = bitmap.getPixel(x, y)
        val lum = (android.graphics.Color.red(p) * 3 + android.graphics.Color.green(p) * 6 + android.graphics.Color.blue(p)) / 10
        val bin = (lum / 16).coerceIn(0, 15)
        count[bin]++; r[bin] += android.graphics.Color.red(p).toLong(); g[bin] += android.graphics.Color.green(p).toLong(); b[bin] += android.graphics.Color.blue(p).toLong()
    }
    // 밝은 쪽(글자 잉크가 아닌 쪽)에서 가장 흔한 밝기를 고르고, 밝은 칸이 거의 없을 때(검은 바탕)만 전체에서 고릅니다.
    val light = (5..15).maxBy { count[it] }
    val bin = if (count[light] * 5 >= count.sum()) light else (0..15).maxBy { count[it] }
    val n = count[bin].coerceAtLeast(1)
    return android.graphics.Color.rgb((r[bin] / n).toInt(), (g[bin] / n).toInt(), (b[bin] / n).toInt())
}
