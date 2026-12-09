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


/** 진단 기록 (adb logcat -s MangaLens). 화면에는 보이지 않습니다. */
fun mlog(s: String) { android.util.Log.i("MangaLens", s.take(900)) }
