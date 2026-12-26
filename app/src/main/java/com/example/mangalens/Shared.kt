package com.example.mangalens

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
        "- Translate the meaning and feeling in natural colloquial Korean. Keep 반말/존댓말 strictly consistent per speaker: NEVER mix 반말 and 존댓말 inside one bubble or across consecutive bubbles of one split sentence.\n" +
        "- Translate EVERY content word (verbs, objects, modifiers); never drop or truncate words (仲良し => 친한 사이, 不審者 => 수상한 사람, 面白すぎ => 너무 웃겨/재밌어). Keep negations, double negatives, and cut-off negations exact: " +
        "〜ないやつじゃない = \"〜 안 할 애가 아니잖아\", …いや 仲良しではな― = \"…아니 친한 사이는 아니—\".\n" +
        "- Translate kanji words by MEANING, never by Korean hanja reading: 人 → 사람 (NOT 인), あの人 → 그 사람, 子 → 아이 (NOT 자), " +
        "大人 → 어른, 一人 → 혼자, 他人 → 남/모르는 사람, 普段/平素 → 평소. Only names are transliterated.\n" +
        "- A sentence running across several lines must read as one Korean sentence split across them in order.\n" +
        "- Pure Korean only (no kana/kanji). Express trailing っ/ッ naturally (は〜〜っ… => \"하~~…\"), not mechanical \"읏\". Correct Korean spacing (띄어쓰기). Keep \"…\", \"!\" and \"?\". Short enough for a speech bubble. No notes.\n" +
        "- Output ONLY a JSON array of exactly ${items.size} Korean strings in the same order.\n\n" +
        "Examples: まさかもう… => \"설마 벌써…\" / 早く着きすぎたな… => \"너무 일찍 왔네…\" / えっ… => \"어…?\"\n\n" +
        glossaryText + context + "Lines:\n" + lines.joinToString("\n")
}

// glyph: 원문 글자 하나의 크기(px), background: 말풍선 바탕색
data class Bubble(val box: android.graphics.Rect, val text: String, val glyph: Int, val vertical: Boolean, val background: Int)

class EmptyResult(message: String) : Exception(message)

/** 진단 기록 (adb logcat -s MangaLens). 화면에는 보이지 않습니다. */
fun mlog(s: String) { android.util.Log.i("MangaLens", s.take(900)) }

/**
 * 번역 상자를 칠할 '종이 색'을 고릅니다. 상자 안쪽을 고르게 훑어, 글자(어두운 점)를 뺀 가장 흔한 밝기의 색을 씁니다.
 * 예전에는 상자 바깥 테두리를 재서, 말풍선·해설 상자 밖의 그림이나 스크린톤이 섞여 회색 상자가 되곤 했습니다.
 */
fun paperColor(bitmap: android.graphics.Bitmap, box: android.graphics.Rect): Int {
    val count = IntArray(16)
    val r = LongArray(16); val g = LongArray(16); val b = LongArray(16)
    val steps = 12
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
