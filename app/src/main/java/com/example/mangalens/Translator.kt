package com.example.mangalens

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.SystemClock
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

// glyph: 원문 글자 하나의 크기(px), background: 말풍선 바탕색
data class Bubble(val box: Rect, val text: String, val glyph: Int, val vertical: Boolean, val background: Int)

class ApiException(val code: Int, message: String) : Exception(message)

class EmptyResult(message: String) : Exception(message)

/** 장면이 단순하면 LIGHT(한도가 넉넉한 모델 먼저), 복잡하면 STRONG(성능 좋은 모델 먼저) */
enum class Tier { LIGHT, STRONG }

private class Candidate(val provider: String, val model: String) {
    val id get() = "$provider:$model"
}

// 같은 모델이라도 키마다 한도가 따로 있어서, (모델, 키 번호) 한 쌍을 하나로 셉니다.
private class Slot(val c: Candidate, val k: Int) {
    val id get() = "${c.id}#$k"
}

// 그림을 읽을 수 있고 무료 사용량이 있는 모델들. 모델 이름이 바뀌었거나 이 키로 못 쓰면 알아서 건너뜁니다.
private val CANDIDATES = listOf(
    Candidate("gemini", "gemini-3.5-flash-lite"),
    Candidate("gemini", "gemini-3.1-flash-lite"),
    Candidate("gemini", "gemini-3.6-flash"),
    Candidate("gemini", "gemini-3.8-flash"),
    Candidate("gemini", "gemini-3-flash-preview"),
    Candidate("groq", "qwen/qwen3.8-27b"),
    Candidate("mistral", "mistral-small-latest"),
    Candidate("openrouter", "openrouter/free"),
    Candidate("openrouter", "qwen/qwen2.5-vl-72b-instruct:free")
)

private val LIGHT_ORDER = listOf(
    "gemini:gemini-3.5-flash-lite", "gemini:gemini-3.1-flash-lite", "gemini:gemini-3.6-flash", "gemini:gemini-3.8-flash",
    "gemini:gemini-3-flash-preview", "groq:qwen/qwen3.8-27b", "mistral:mistral-small-latest",
    "openrouter:qwen/qwen2.5-vl-72b-instruct:free", "openrouter:openrouter/free"
)
private val STRONG_ORDER = listOf(
    "gemini:gemini-3.8-flash", "gemini:gemini-3.6-flash", "groq:qwen/qwen3.8-27b",
    "mistral:mistral-small-latest", "gemini:gemini-3-flash-preview", "gemini:gemini-3.5-flash-lite",
    "gemini:gemini-3.1-flash-lite", "openrouter:qwen/qwen2.5-vl-72b-instruct:free", "openrouter:openrouter/free"
)

private val PROVIDER_NAMES = mapOf(
    "gemini" to "Gemini", "groq" to "Groq", "mistral" to "Mistral", "openrouter" to "OpenRouter"
)

private fun endpoint(provider: String) = when (provider) {
    "groq" -> "https://api.groq.com/openai/v1/chat/completions"
    "mistral" -> "https://api.mistral.ai/v1/chat/completions"
    "openrouter" -> "https://openrouter.ai/api/v1/chat/completions"
    else -> ""
}

// 스트리밍으로 조금씩 도착하는 JSON 배열에서, 완성된 객체를 하나씩 꺼냅니다.
class ObjectExtractor {
    private var depth = 0
    private var inString = false
    private var escaped = false
    private val current = StringBuilder()

    fun feed(chunk: String): List<String> {
        val done = mutableListOf<String>()
        for (c in chunk) {
            if (depth == 0) {
                if (c == '{') { depth = 1; current.setLength(0); current.append(c) }
                continue
            }
            current.append(c)
            if (inString) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
            } else when (c) {
                '"' -> inString = true
                '{' -> depth++
                '}' -> { depth--; if (depth == 0) done.add(current.toString()) }
            }
        }
        return done
    }
}

/**
 * 온라인 번역. Gemini는 그림을 보고 말풍선 위치까지 직접 찾고,
 * 그 밖의 서비스(Groq·Mistral·OpenRouter)는 기기에서 찾은 위치(OCR)에 번역만 받아 옵니다.
 * 한도가 차거나 쓸 수 없는 모델은 알아서 건너뛰고 다음 모델로 넘어갑니다.
 */
class MangaTranslator {
    private var lang = "ja"
    private var keys: Map<String, List<String>> = emptyMap()
    private var glossary = ""

    private val blockedUntil = HashMap<String, Long>()
    private val missing = HashSet<String>()
    private val badKey = HashSet<String>()
    private val plain = HashSet<String>() // thinkingConfig를 못 쓰는 Gemini 모델
    private val recent = ArrayDeque<String>()
    @Volatile private var tier = Tier.LIGHT
    @Volatile private var onlyHints = false // 빠뜨린 글자만 다시 번역하는 보충 요청
    @Volatile private var hints: List<OcrItem>? = null // 기기가 먼저 읽은 글자(번호 붙여 모델에 참고로 전달)
    @Volatile private var encoded: Triple<Bitmap, Rect, String>? = null
    private val learned = LinkedHashMap<String, String>() // 앞 페이지에서 알아낸 인물 이름 (원문=한글)
    private val notices = ArrayDeque<String>()
    var lastModel = ""
    var lastTrail = "" // 이번 요청에서 시도한 모델과 결과 (예: 3.8-flash 429 → 3.5-flash-lite ✓)
    private var lastSlot: String? = null // 방금 성공한 (모델, 키)
        private set

    fun update(lang: String, keys: Map<String, List<String>>, glossary: String) {
        if (keys != this.keys) badKey.clear() // 키를 바꿨으면 다시 시도합니다.
        if (lang != this.lang) learned.clear()
        this.lang = lang
        this.keys = keys
        this.glossary = glossary
    }

    /** 쓸 수 없는 모델 목록을 저장해 두었다가, 다음에 켤 때 다시 시도하느라 시간을 쓰지 않게 합니다. */
    fun saveState(): String = (missing.map { "m:$it" } + plain.map { "p:$it" }).joinToString("\n")
    fun loadState(s: String) = s.lines().forEach {
        when {
            it.startsWith("m:") -> missing.add(it.substring(2))
            it.startsWith("p:") -> plain.add(it.substring(2))
        }
    }

    fun takeNotices(): List<String> {
        val all = notices.toList()
        notices.clear()
        return all
    }

    private fun keyCount(provider: String) = keys[provider]?.size ?: 0

    private fun usable(c: Candidate, k: Int) =
        !keys[c.provider]?.getOrNull(k).isNullOrBlank() && c.id !in missing && "${c.provider}#$k" !in badKey

    private fun allSlots() = CANDIDATES.flatMap { c -> (0 until keyCount(c.provider)).map { Slot(c, it) } }
        .filter { usable(it.c, it.k) }

    /** 지금 시도해 볼 수 있는 모델·키가 하나라도 있는지(키가 있고 막히지 않았는지) */
    fun hasUsable() = allSlots().isNotEmpty()
    fun hasVisionUsable() = allSlots().any { it.c.provider == "gemini" && usable(it.c, it.k) && (blockedUntil[it.id] ?: 0L) <= SystemClock.elapsedRealtime() }

    /** 모든 모델·키가 한도에 걸렸을 때, 가장 빨리 풀리는 시각 */
    fun nextAvailable(): Long =
        allSlots().minOfOrNull { blockedUntil[it.id] ?: 0L } ?: Long.MAX_VALUE

    /** 자동 점검(에뮬레이터) 전용: 번역 서버 없이 글자 인식·배치·표시 과정만 확인합니다. 앱 화면에서는 켤 수 없습니다. */
    var mock = false

    suspend fun translate(bitmap: Bitmap, crop: Rect, itemsOf: suspend () -> List<OcrItem>, tier: Tier, onBubble: suspend (Bubble) -> Unit, hybridOnly: Boolean = false, maxTries: Int = 99, hints: List<OcrItem>? = null, visionOnly: Boolean = false) {
        if (mock) {
            val syll = "가나다라마바사아자차카타파하거너더러머버서어저처커터퍼허"
            itemsOf().forEachIndexed { i, it ->
                val n = (it.source.count { c -> c.isLetterOrDigit() } * 0.9).toInt().coerceAtLeast(2)
                // 말풍선마다 다른 글자 하나를 반복해 서로 비슷해 보이지 않게 합니다. (중복 판정이 테스트 글자에 속지 않도록)
                val text = "${i + 1}번 " + syll[i % syll.length].toString().repeat(n)
                withContext(Dispatchers.Main) { onBubble(Bubble(it.box, text, it.glyph, it.vertical, it.background)) }
            }
            lastModel = "점검용"
            lastTrail = ""
            return
        }
        this.hints = hints?.takeIf { it.isNotEmpty() }
        this.onlyHints = hybridOnly
        this.tier = tier
        val order = (if (tier == Tier.LIGHT) LIGHT_ORDER else STRONG_ORDER).mapNotNull { id -> CANDIDATES.firstOrNull { it.id == id } }
        var tried = false
        var attempts = 0
        var netError = false
        var emittedAny = false
        val tracked: suspend (Bubble) -> Unit = { b -> emittedAny = true; onBubble(b) }
        var empty: EmptyResult? = null
        val trail = mutableListOf<String>()
        fun tag(s: Slot): String {
            val name = s.c.model.substringAfterLast('/').removePrefix("gemini-")
            val p = if (s.c.provider == "gemini") "" else "${PROVIDER_NAMES[s.c.provider]} "
            return p + name + if (keyCount(s.c.provider) > 1) " 키${s.k + 1}" else ""
        }
        // 제미나이는 키 하나의 모든 모델을 먼저 쓰고, 한도가 차면 다음 키로 넘어갑니다. 다른 서비스는 제미나이 키가 모두 막힌 뒤에 씁니다.
        val geminiOrder = order.filter { it.provider == "gemini" }
        val slots = buildList {
            for (k in 0 until keyCount("gemini")) geminiOrder.forEach { add(Slot(it, k)) }
            order.filter { it.provider != "gemini" }.forEach { c -> for (k in 0 until keyCount(c.provider)) add(Slot(c, k)) }
        }
        // 빠진 글자 보충은 방금 성공한 모델·키부터 시도합니다. (이미 연결돼 있고 쓸 수 있다는 게 확인된 곳)
        // 방금 성공한 모델·키부터 씁니다. 매 페이지마다 혼잡한 상위 모델을 먼저 두드리느라 시간을 버리지 않게 합니다.
        val ordered = slots.sortedBy { if (it.id == lastSlot) 0 else 1 }
        for (s in ordered) {
            val c = s.c
            if (visionOnly && c.provider != "gemini") continue
            if (!usable(c, s.k)) continue
            if ((blockedUntil[s.id] ?: 0L) > SystemClock.elapsedRealtime()) continue
            val key = keys[c.provider]?.getOrNull(s.k).orEmpty()
            val items = if (c.provider == "gemini") emptyList() else itemsOf()
            if (c.provider != "gemini" && items.isEmpty()) continue
            if (attempts >= maxTries) break
            attempts++
            tried = true
            val t0 = SystemClock.elapsedRealtime()
            fun took() = "${(SystemClock.elapsedRealtime() - t0) / 100 / 10.0}초"
            try {
                if (c.provider == "gemini") {
                    try {
                        geminiRequest(c, key, bitmap, crop, tracked, c.id !in plain)
                    } catch (e: ApiException) {
                        // 생각 수준 설정을 모르는 모델이면 설정 없이 다시 보냅니다.
                        if (e.code == 400 && c.id !in plain && e.message.orEmpty().contains("thinking", true)) {
                            plain.add(c.id)
                            geminiRequest(c, key, bitmap, crop, tracked, false)
                        } else throw e
                    }
                } else {
                    hybridRequest(c, key, bitmap, crop, items, tracked)
                }
                lastModel = "${PROVIDER_NAMES[c.provider]} ${c.model.substringAfterLast('/')}"
                lastSlot = s.id
                trail.add("${tag(s)} ✓")
                lastTrail = trail.joinToString(" → ")
                mlog("시도: $lastTrail")
                return
            } catch (e: ApiException) {
                mlog("실패 ${tag(s)} ${e.code} ${e.message}")
                trail.add("${tag(s)} ${when (e.code) { 429 -> "한도"; 503, 500, 502, 504 -> "서버혼잡"; 404 -> "없음"; else -> "${e.code}" }}(${took()})")
                classify(s, e)
            } catch (e: EmptyResult) {
                mlog("빈결과 ${tag(s)} ${e.message}")
                trail.add("${tag(s)} 빈결과(${took()})")
                blockedUntil[s.id] = SystemClock.elapsedRealtime() + 60_000L
                empty = e
            } catch (e: java.io.IOException) {
                currentCoroutineContext().ensureActive() // 페이지가 넘어가 취소된 경우는 오류가 아닙니다
                mlog("네트워크 ${tag(s)} ${e.javaClass.simpleName} ${e.message}")
                // 응답이 늦거나 인터넷이 끊긴 경우: 이미 일부를 보여줬다면 거기까지로 하고, 아니면 다음 모델·키로 넘어갑니다.
                if (emittedAny) {
                    lastModel = "${PROVIDER_NAMES[c.provider]} ${c.model.substringAfterLast('/')}"
                    trail.add("${tag(s)} 일부만(${took()})")
                    lastTrail = trail.joinToString(" → ")
                    return
                }
                trail.add("${tag(s)} 응답없음(${took()})")
                blockedUntil[s.id] = SystemClock.elapsedRealtime() + 180_000L
                netError = true
            }
        }
        lastTrail = trail.joinToString(" → ")
        if (netError) throw ApiException(599, "인터넷 연결이 불안정해요")
        if (!hasUsable()) throw ApiException(401, "사용할 수 있는 API 키가 없어요")
        if (!tried && empty == null) throw ApiException(429, "지금 시도할 수 있는 모델이 없어요")
        if (empty != null && nextAvailable() <= SystemClock.elapsedRealtime()) throw empty
        throw ApiException(429, "모든 무료 모델의 한도를 사용했어요")
    }

    private fun classify(s: Slot, e: ApiException) {
        val c = s.c
        val message = e.message.orEmpty()
        val name = PROVIDER_NAMES[c.provider] ?: c.provider
        when {
            e.code == 429 -> {
                val daily = message.contains("day", true) || message.contains("daily", true)
                blockedUntil[s.id] = SystemClock.elapsedRealtime() +
                    if (daily) (if (c.provider == "gemini") untilPacificMidnight() else 6 * 3600_000L) else 65_000L
            }
            e.code == 401 || (e.code == 403 && (c.provider != "gemini" || message.contains("key", true))) ||
                (e.code == 400 && c.provider == "gemini" && message.contains("key", true)) -> {
                badKey.add("${c.provider}#${s.k}")
                notices.add("$name 키 ${s.k + 1}번을 확인해 주세요 ($message)")
            }
            e.code == 400 || e.code == 403 || e.code == 404 || e.code == 422 -> missing.add(c.id) // 이 키로는 못 쓰는 모델
            // 서버 혼잡(503 등)은 보통 몇 분 이어지므로 3분 동안 이 모델을 건너뜁니다.
            e.code in 500..599 -> blockedUntil[s.id] = SystemClock.elapsedRealtime() + 180_000L
            else -> blockedUntil[s.id] = SystemClock.elapsedRealtime() + 60_000L
        }
    }

    // 하루 한도는 미국 태평양 시간 자정에 초기화됩니다. (한국 시간으로 겨울 오후 5시, 여름 오후 4시)
    private fun untilPacificMidnight(): Long {
        val zone = java.time.ZoneId.of("America/Los_Angeles")
        val now = java.time.ZonedDateTime.now(zone)
        val reset = now.toLocalDate().plusDays(1).atStartOfDay(zone)
        return java.time.Duration.between(now, reset).toMillis() + 60_000L
    }

    private fun fullGlossary(): String {
        val auto = learned.entries.joinToString("\n") { "${it.key}=${it.value}" }
        return listOf(glossary.trim(), auto).filter { it.isNotEmpty() }.joinToString("\n")
    }

    // 모델이 알려 준 인물 이름("薫子=카오루코;昴=스바루")을 기억해 다음 페이지에서도 같은 이름을 쓰게 합니다.
    private fun learn(k: String) {
        k.split(';', '\n').forEach { pair ->
            val p = pair.split('=', limit = 2)
            if (p.size == 2) {
                val src = p[0].trim()
                val ko = p[1].trim()
                val ok = if (lang == "ja") src.length in 1..12 && hasSourceScript(src) else src.length in 2..16
                if (ok && ko.length in 1..16 && !glossary.contains(src)) {
                    learned.remove(src)
                    learned[src] = ko
                    while (learned.size > 40) learned.remove(learned.keys.first())
                }
            }
        }
    }

    private fun remember(text: String) {
        recent.addLast(text)
        if (recent.size > 8) recent.removeFirst()
    }

    // 상태 표시줄·내비게이션 바를 잘라내고 긴 변 1152px로 줄여 JPEG로 만듭니다.
    // 서버 연결을 미리 열어 두면 첫 요청의 연결 시간이 줄어듭니다. (실패해도 무시)
    suspend fun warmUp() = withContext(Dispatchers.IO) {
        runCatching {
            val http = URL("https://generativelanguage.googleapis.com/").openConnection() as HttpURLConnection
            http.requestMethod = "HEAD"
            http.connectTimeout = 4000
            http.readTimeout = 4000
            http.responseCode
            http.disconnect()
        }
    }

    /** 글자 인식이 도는 동안 이미지를 미리 압축해 둡니다. */
    suspend fun preEncode(bitmap: Bitmap, crop: Rect) = withContext(Dispatchers.Default) {
        runCatching { encode(bitmap, crop) }
        Unit
    }

    private fun encode(bitmap: Bitmap, crop: Rect): String {
        encoded?.let { if (it.first === bitmap && it.second == crop) return it.third }
        val result = encodeNow(bitmap, crop)
        encoded = Triple(bitmap, Rect(crop), result)
        return result
    }

    private fun encodeNow(bitmap: Bitmap, crop: Rect): String {
        val region = Bitmap.createBitmap(bitmap, crop.left, crop.top, crop.width(), crop.height())
        val ratio = 2200f / maxOf(region.width, region.height)
        val sent = if (ratio < 1f) Bitmap.createScaledBitmap(
            region, (region.width * ratio).toInt(), (region.height * ratio).toInt(), true
        ) else region
        val jpeg = ByteArrayOutputStream().also { sent.compress(Bitmap.CompressFormat.JPEG, 94, it) }
        if (sent !== region) sent.recycle()
        if (region !== bitmap) region.recycle()
        return Base64.encodeToString(jpeg.toByteArray(), Base64.NO_WRAP)
    }

    private fun errorMessage(raw: String): String = runCatching {
        val json = JSONObject(raw)
        val err = json.opt("error")
        when (err) {
            is JSONObject -> err.optString("message")
            is String -> err
            else -> json.optString("message")
        }
    }.getOrDefault("")

    // ---------------- Gemini: 그림을 보고 말풍선 위치까지 직접 찾습니다 ----------------

    private fun geminiPrompt(): String {
        val source = if (lang == "ja") "Japanese" else "English"
        val context = if (recent.isEmpty()) "" else
            "\nEarlier lines from this story (keep names, speech style and terms consistent):\n" +
                recent.joinToString("\n") { "- $it" }
        val ocr = hints?.let { list ->
            "\nOn-device OCR already read these text lines of the page (numbered; may contain misreads, the image is the truth; [..] is furigana):\n" +
                list.mapIndexed { i, it -> "${i + 1}. ${it.source}${if (it.furigana.isBlank()) "" else " [${it.furigana}]"}" }.joinToString("\n") +
                "\nThese lines are listed from the TOP of the screen to the bottom. Output your items in this same order " +
                "(the bubble containing line 1 first), so the top of the screen is translated first.\n" +
                "Check \"i\" carefully: the numbers must point to the lines that are really inside that bubble (same words can appear in different bubbles).\n"
        }.orEmpty()
        val only = if (onlyHints && hints != null)
            "\nIMPORTANT: translate ONLY the bubbles that contain the numbered OCR lines above. Ignore every other bubble on the page.\n" else ""
        val names = if (fullGlossary().isBlank()) "" else
            "\nGlossary - always use EXACTLY these Korean names and terms:\n${fullGlossary()}\n"
        return """
            You are a professional manga localizer. Translate this $source manga page (a phone screenshot) into Korean,
            in the natural style of official Korean manga releases.

            What to translate: every speech bubble, thought bubble and narration box that is part of the artwork.
            Do not skip any text: large or stylized lettering, text with furigana beside it, tiny text, a single word,
            and text partly overlapping the artwork must all be translated. Also translate readable sound effects, signs, handwritten notes, and small labels inside the artwork. Do not guess text clipped at the image edge; keep fully visible dialogue. Before answering, scan the page once more
            (all panels, every corner) and make sure no bubble is missing.
            What to ignore: furigana (tiny kana beside kanji), the status bar, browser/app menus and buttons, page numbers,
            Korean text, and meaningless decorative marks without readable text.
            The screenshot is often a web or app manga viewer: translate ONLY text drawn inside the manga artwork itself.
            Skip everything around it: the website's own episode title and date under the page, toolbars (拡大, 全画面, 移動, ヨコ読み),
            share/comment/like buttons, app-install banners, ads and menus. Text on a cover or promo image counts as artwork.

            Quality rules:
            - Read the whole page first. Decide who is speaking to whom (age, gender, closeness) and use a consistent speech level.
              Casual friends or inner thoughts use 반말; strangers, elders and polite characters use 존댓말.
            - Translate the intent, not the words. Drop subjects and fillers that Korean would not say. Keep the emotion
              of "…", "!" and "?", and of endings such as なぁ, よ, ね, だろ.
            - Keep it short and punchy so it fits a small bubble. Never explain or add notes.
            - Examples: まさかもう… → 설마 벌써…   /   早く着きすぎたな… → 너무 일찍 왔네…   /   えっ… → 어…?
            - Japanese vertical text reads top to bottom, columns from right to left; merge all columns of one bubble into one item.
            - Always use correct Korean word spacing (띄어쓰기), including in vertical bubbles. Never run words together.
            - Output the items in reading order as you scan the page: top to bottom, and right to left within the same row.
              Start writing the first bubble as soon as you find it.
            - Personal names: furigana is printed per kanji, so read ALL of it in order and never drop a syllable
              (e.g. 薫子 with かおる above 薫 and こ above 子 => かおるこ => 카오루코, NOT 카오코; 昴 with すばる => 스바루).
              Write names the way official Korean releases do and keep them identical on every page.
            - Different kanji = a different person. Use a known name only when the kanji are exactly the same
              (颯太郎 = 소타로 is NOT 凛太郎 = 린타로). Read each new name from its own kanji/furigana.
            - Accuracy first: translate exactly what is written. Do not add, drop or soften anything. Keep negations, questions,
              tense and who-does-what-to-whom correct; when the subject is omitted, infer it from the surrounding bubbles and the picture.
            - Translate EVERY content word: verbs (謝る, 行く…), objects and adverbs must all appear in Korean. Dropping a verb is an error.
            - Never write a kanji word with its Korean hanja reading when it is an ordinary word: translate the MEANING.
              人 → 사람 (NOT 인), この人/あの人 → 이 사람/그 사람, 子 → 아이/애 (NOT 자), 方 → 쪽/분, 奴 → 녀석, 前 → 앞/전,
              大人 → 어른 (NOT 대인), 一人 → 혼자/한 명. Only proper nouns (names) are transliterated.
            - Double negatives keep their meaning: 〜ないやつじゃない = "〜 안 할 사람이 아니다" (= they WOULD do it).
              e.g. あそこで謝りに行かないやつじゃないもの => "거기서 사과하러 안 갈 애가 아니잖아" (NOT "저기에 가지 않는걸").
            - When one sentence runs across bubbles (だってあんたは / あそこで…じゃないもの), translate it as ONE Korean sentence
              split across the bubbles in order: "왜냐면 넌" / "거기서 사과하러 안 갈 애가 아니니까".
            - Honorifics: さん → ~씨, くん → ~군, ちゃん → ~짱/~양 style as official Korean releases do, 先輩 → 선배, 先生 → 선생님. Keep each character's
              names, nicknames and ways of addressing others consistent.
            - Idioms, set phrases and wordplay: use the natural Korean equivalent instead of a literal translation.
            - Before answering, re-check every item against the image once: wrong words, missing parts, and Japanese left untranslated are errors.
            - Do not invent text. Do not output the same bubble twice.
            $ocr$only$names$context

            - Short interjections such as なっ, えっ, はっ, ちょっ are exclamations (뭐?!, 어…, 헉, 잠깐), never names.
            - One item per speech bubble. If a sentence continues into the next bubble, still output a separate item for each bubble
              (split the Korean at a natural point) and never list OCR lines from two different bubbles in one "i".
            - Stylized lettering drawn directly on the artwork with no bubble (inner monologue, narration, large calligraphic words such as
              なんて狡い or 人間なの？) must be translated too. Translate readable sound effects as well; skip only unreadable decorative marks.
            - Do not duplicate a region. Identical text in two different locations must be output twice, once per location.

            Output only a JSON array. Each item has these keys:
            "i": only if OCR lines are listed above: array of the OCR line numbers that make up this bubble (use the image to decide which lines belong together), or [] if none match
            "b": [ymin,xmin,ymax,xmax] tightly around the original text of that bubble, normalized to 0-1000 
            "s": the original text of this bubble exactly as printed, read from the image (fix OCR misreads, no furigana). Write it BEFORE "t".
            "t": the Korean translation of "s"
            "k": (optional) personal names that appear in this bubble, as "原文=한글" separated by ";" (e.g. "薫子=카오루코")
            "n": how many text lines (or columns, if vertical) the original has
            "v": 1 if the original text is vertical, else 0
            Output [] if there is nothing to translate.
        """.trimIndent()
    }

    private suspend fun geminiRequest(c: Candidate, apiKey: String, bitmap: Bitmap, crop: Rect, onBubble: suspend (Bubble) -> Unit, fast: Boolean) =
        withContext(Dispatchers.IO) {
            val image = encode(bitmap, crop)
            val parts = JSONArray()
                .put(JSONObject().put("inline_data", JSONObject().put("mime_type", "image/jpeg").put("data", image)))
                .put(JSONObject().put("text", geminiPrompt()))
            val body = JSONObject()
                .put("contents", JSONArray().put(JSONObject().put("parts", parts)))
                .put("generationConfig", JSONObject().put("responseMimeType", "application/json").put("temperature", 0.2).put("topP", 0.9).apply {
                    // 번역에는 깊은 추론이 필요 없으니 생각 시간을 최소로 해서 빠르게 받습니다.
                    // 생각 단계가 길면 첫 말풍선이 늦게 옵니다(실측에서 12초 넘게 무응답). 원문을 먼저 옮겨 적고 번역하게 했으므로 최소로 둡니다.
                    if (fast) put("thinkingConfig", JSONObject().put("thinkingLevel", "minimal"))
                })

            val url = URL("https://generativelanguage.googleapis.com/v1beta/models/${c.model}:streamGenerateContent?alt=sse")
            val http = url.openConnection() as HttpURLConnection
            // 취소되면(페이지가 넘어가면) 응답을 기다리며 막혀 있는 연결을 바로 끊습니다.
            val killer = launch(Dispatchers.Default) { try { awaitCancellation() } finally { runCatching { http.disconnect() } } }
            // 첫 글자가 16초 안에 오지 않으면 끊고 다음 모델로 넘어갑니다. 실측에서 혼잡한 모델이 35초 동안 아무것도
            // 보내지 않아 그 페이지가 통째로 번역되지 않았습니다. 일단 받기 시작하면 끝까지 기다립니다.
            val firstData = java.util.concurrent.atomic.AtomicBoolean(false)
            val watchdog = launch(Dispatchers.Default) {
                delay(16_000)
                if (!firstData.get()) { mlog("네트워크 ${c.model} 첫 응답 16초 넘음 → 다음 모델"); runCatching { http.disconnect() } }
            }
            try {
                http.requestMethod = "POST"
                http.connectTimeout = 6000
                // 응답이 없는 모델을 오래 기다리지 않고 다음 모델로 넘어갑니다. (이미 받은 말풍선은 유지)
                // 첫 응답까지 오래 걸리는 모델(서버 혼잡)은 기다리지 않고 다음 모델로 넘어갑니다. 실측에서 20초를 기다려도 응답이 없는 경우가 많았습니다.
                http.readTimeout = 35000
                http.doOutput = true
                http.setRequestProperty("Content-Type", "application/json")
                http.setRequestProperty("x-goog-api-key", apiKey)
                http.outputStream.use { it.write(body.toString().toByteArray()) }
                if (http.responseCode != 200) {
                    val error = http.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                    throw ApiException(http.responseCode, errorMessage(error))
                }
                val extractor = ObjectExtractor()
                val emitted = mutableListOf<Bubble>()
                val raw = StringBuilder()
                var reason = ""
                val reader = http.inputStream.bufferedReader()
                while (true) {
                    val line = reader.readLine() ?: break
                    if (!line.startsWith("data:")) continue
                    firstData.set(true)
                    val chunk = runCatching { JSONObject(line.substring(5).trim()) }.getOrNull() ?: continue
                    chunk.optJSONObject("promptFeedback")?.optString("blockReason")?.takeIf { it.isNotEmpty() }
                        ?.let { reason = it }
                    val candidate = chunk.optJSONArray("candidates")?.optJSONObject(0)
                    candidate?.optString("finishReason")?.takeIf { it.isNotEmpty() && it != "STOP" }?.let { reason = it }
                    val pieces = candidate?.optJSONObject("content")?.optJSONArray("parts") ?: continue
                    val text = (0 until pieces.length()).joinToString("") { pieces.getJSONObject(it).optString("text") }
                    if (raw.length < 3000) raw.append(text)
                    for (obj in extractor.feed(text)) {
                        mlog("RAW ${c.model} $obj")
                        for (bubble in parseMany(obj, bitmap, crop)) {
                            if (emitted.any { overlapsMostly(it, bubble) && it.text.trim() == bubble.text.trim() }) continue
                            // 일본어가 남아 있는 번역은 보여주지 않습니다. (빠진 곳으로 잡혀 보충 번역이 다시 합니다)
                            if (lang == "ja" && hasSourceScript(bubble.text)) continue
                            emitted.add(bubble)
                            remember(bubble.text)
                            withContext(Dispatchers.Main) { onBubble(bubble) }
                        }
                    }
                }
                if (emitted.isEmpty()) {
                    val body2 = raw.toString().trim()
                    if (body2.isEmpty()) throw EmptyResult("응답이 비었어요 (${c.model}${if (reason.isEmpty()) "" else ", $reason"})")
                    if (!Regex("\\[\\s*]").containsMatchIn(body2))
                        throw EmptyResult("응답을 읽지 못했어요 (${c.model}): ${body2.take(100)}")
                }
            } finally {
                watchdog.cancel()
                killer.cancel()
                http.disconnect()
            }
        }

    private fun overlapsMostly(a: Bubble, b: Bubble): Boolean {
        val inter = Rect(a.box)
        if (!inter.intersect(b.box)) return false
        val area = inter.width().toLong() * inter.height()
        val smaller = minOf(a.box.width().toLong() * a.box.height(), b.box.width().toLong() * b.box.height())
        return area > 0.5 * smaller
    }

    private fun parseMany(raw: String, bitmap: Bitmap, crop: Rect): List<Bubble> {
        val item = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyList()
        val ko = item.optString("t").ifEmpty { item.optString("ko") }.trim()
        // 원문에 비해 번역이 지나치게 짧으면 내용을 빠뜨린 오역일 가능성이 높아 버립니다. (보충 번역이 다시 합니다)
        if (ko.isBlank() || (lang == "ja" && hasSourceScript(ko))) return emptyList()
        val ids = item.optJSONArray("i")
        val known = hints
        if (ko.isNotEmpty() && ids != null && known != null) {
            var picked = (0 until ids.length()).mapNotNull { known.getOrNull(ids.optInt(it) - 1) }.distinct()
            // 모델이 그림에서 다시 읽은 원문("s")과 번호가 가리키는 글자가 다르면, 원문이 맞는 글자 쪽으로 바로잡습니다.
            item.optString("s").takeIf { it.isNotBlank() }?.let { picked = remap(picked, it, known) }
            if (picked.isNotEmpty()) {
                // 모델이 말풍선 번호를 잘못 짚는 경우(같은 단어가 두 말풍선에 있을 때 등)가 있습니다.
                // 번호가 가리키는 글자 위치와 모델이 실제로 본 위치가 서로 멀면, 모델이 본 위치를 믿습니다.
                parse(raw, bitmap, crop)?.let { seen ->
                    val u = Rect(picked[0].box)
                    picked.forEach { u.union(it.box) }
                    val grown = Rect(u).apply { inset(-u.width() / 2, -u.height() / 2) }
                    if (!Rect.intersects(grown, seen.box)) return listOf(seen)
                }
                val viaIds = bubblesFrom(picked, ko)
                val model = parse(raw, bitmap, crop)
                // 글자 인식이 일부만 읽었다면(예: 큰 장식 글자에서 후리가나만 읽힘) 모델이 알려 준 상자를 씁니다.
                if (model != null && viaIds.size == 1) {
                    val a = viaIds[0].box.width().toLong() * viaIds[0].box.height()
                    val m = model.box.width().toLong() * model.box.height()
                    // 모델 상자가 화면의 10%를 넘게 크면 컷 전체를 덮는 경우가 많아서, 글자 인식 영역을 그대로 씁니다.
                    if (a * 8 < m && m < 0.10 * crop.width() * crop.height()) return listOf(model)
                }
                return viaIds
            }
        }
        return listOfNotNull(parse(raw, bitmap, crop))
    }

    /** 일본어 원문 대비 한국어 번역이 45%도 안 되면 내용이 빠졌다고 봅니다. (한국어는 보통 원문과 길이가 비슷하거나 더 깁니다) */
    private fun tooShort(src: String, ko: String): Boolean {
        if (lang != "ja") return false
        val s = src.count { it.isLetterOrDigit() }
        val k = ko.count { it.isLetterOrDigit() }
        return s >= 8 && k == 0
    }

    private fun charScore(item: OcrItem, s: String): Double {
        val a = item.source.filter { it.isLetterOrDigit() }
        if (a.isEmpty()) return 0.0
        val pool = s.filter { it.isLetterOrDigit() }.groupingBy { it }.eachCount().toMutableMap()
        var hit = 0
        for (c in a) {
            val n = pool[c] ?: 0
            if (n > 0) { hit++; pool[c] = n - 1 }
        }
        return hit.toDouble() / a.length
    }

    private fun remap(picked: List<OcrItem>, s: String, known: List<OcrItem>): List<OcrItem> {
        if (s.count { it.isLetterOrDigit() } < 2) return picked
        if (picked.isNotEmpty() && picked.map { charScore(it, s) }.average() >= 0.5) return picked
        val scored = known.filter { it.source.count { c -> c.isLetterOrDigit() } >= 2 && charScore(it, s) >= 0.6 }
        if (scored.isEmpty()) return picked
        val best = scored.maxBy { charScore(it, s) * it.source.length }
        return OcrScanner.clusters(scored, 1.2f).first { best in it }
    }

    // 모델이 서로 떨어진 말풍선들을 한 문장으로 묶었으면, 말풍선마다 글자 수에 맞춰 번역을 나눠 각자 제자리에 붙입니다.
    // (한 말풍선이 큰 흰 상자로 커지는 문제를 막습니다)
    private fun bubblesFrom(picked: List<OcrItem>, ko: String): List<Bubble> {
        fun make(items: List<OcrItem>, text: String): Bubble {
            val union = Rect(items[0].box)
            items.forEach { union.union(it.box) }
            val glyphs = items.map { it.glyph }.sorted()
            val tall = lang == "ja" && union.height() > union.width() * 1.6f
            return Bubble(union, text, glyphs[glyphs.size / 2], tall || items.count { it.vertical } * 2 > items.size, items[0].background)
        }
        // 글자 인식이 이미 말풍선 단위로 묶어 두므로, 글자 1.5개 폭 넘게 떨어진 덩어리는 다른 말풍선으로 봅니다.
        // (실측: 모델이 이웃한 두 말풍선을 한 항목으로 번역하면 예전에는 두 말풍선을 큰 상자 하나로 덮었습니다)
        val clusters = OcrScanner.clusters(picked, 1.5f).sortedBy { c -> c.minOf { picked.indexOf(it) } }
        if (clusters.size == 1) return listOf(make(picked, ko))
        // 문장이 말풍선 수만큼 있으면 문장 단위로 나눕니다. 아니면 어절 단위로 글자 수에 비례해 나눕니다.
        val sentences = ko.split(Regex("(?<=[.?!…~♪]) +")).filter { it.isNotBlank() }
        val words = if (sentences.size >= clusters.size) sentences else ko.split(" ").filter { it.isNotEmpty() }
        if (words.size < clusters.size) return listOf(make(clusters.maxBy { c -> c.sumOf { it.source.length } }, ko))
        val weights = clusters.map { c -> c.sumOf { it.source.length }.coerceAtLeast(1) }
        val total = weights.sum()
        val result = mutableListOf<Bubble>()
        var used = 0
        clusters.forEachIndexed { i, c ->
            val left = clusters.size - i - 1
            val take = if (left == 0) words.size - used
            else (words.size * weights[i] / total).coerceIn(1, words.size - used - left)
            result.add(make(c, words.subList(used, used + take).joinToString(" ")))
            used += take
        }
        return result
    }

    private fun parse(raw: String, bitmap: Bitmap, crop: Rect): Bubble? {
        val item = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        val b0 = item.optJSONArray("b") ?: item.optJSONArray("box_2d")
        val ko = item.optString("t").ifEmpty { item.optString("ko") }.trim()
        item.optString("k").takeIf { it.isNotBlank() }?.let { learn(it) }
        // 모델이 알려 준 글자 번호로, 기기가 읽은 정확한 위치를 씁니다. (모델이 말하는 좌표는 어긋날 때가 있어요)
        val ids = item.optJSONArray("i")
        val known = hints
        if (ko.isNotEmpty() && ids != null && known != null) {
            val picked = (0 until ids.length()).mapNotNull { known.getOrNull(ids.optInt(it) - 1) }.distinct()
        }
        val b = b0 ?: return null
        val w = crop.width()
        val h = crop.height()
        val box = Rect(
            crop.left + (b.optInt(1) * w / 1000).coerceIn(0, w), crop.top + (b.optInt(0) * h / 1000).coerceIn(0, h),
            crop.left + (b.optInt(3) * w / 1000).coerceIn(0, w), crop.top + (b.optInt(2) * h / 1000).coerceIn(0, h)
        )
        if (ko.isEmpty() || box.width() < 8 || box.height() < 8) return null
        // 일본어에서 모델이 세로쓰기 표시를 빠뜨려도, 폭보다 훨씬 길쭉한 영역은 세로쓰기로 봅니다.
        val vertical = lang == "ja" && (item.optInt("v", 0) == 1 || box.height() > box.width() * 1.4f)
        val lines = item.optInt("n", 1).coerceIn(1, 12)
        val glyph = ((if (vertical) box.width() else box.height()) / lines).coerceIn(10, bitmap.width / 14)
        return Bubble(box, ko, glyph, vertical, backgroundOf(bitmap, box))
    }

    private fun backgroundOf(bitmap: Bitmap, box: Rect): Int = paperColor(bitmap, box)

    // ---------------- 그 밖의 서비스: 기기가 찾은 위치에 번역만 받아 옵니다 ----------------

    private suspend fun hybridRequest(
        c: Candidate, apiKey: String, bitmap: Bitmap, crop: Rect, items: List<OcrItem>, onBubble: suspend (Bubble) -> Unit
    ) = withContext(Dispatchers.IO) {
        val image = encode(bitmap, crop)
        val prompt = checkedPrompt(lang, items, fullGlossary(), recent.toList())
        val content = JSONArray()
            .put(JSONObject().put("type", "text").put("text", prompt))
            .put(JSONObject().put("type", "image_url")
                .put("image_url", JSONObject().put("url", "data:image/jpeg;base64,$image")))
        val body = JSONObject()
            .put("model", c.model)
            .put("stream", true)
            .put("temperature", 0.0)
            .put("max_tokens", 1500)
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", content)))

        val http = URL(endpoint(c.provider)).openConnection() as HttpURLConnection
        val killer = launch(Dispatchers.Default) { try { awaitCancellation() } finally { runCatching { http.disconnect() } } }
        try {
            http.requestMethod = "POST"
            http.connectTimeout = 6000
            http.readTimeout = 25000
            http.doOutput = true
            http.setRequestProperty("Content-Type", "application/json")
            http.setRequestProperty("Authorization", "Bearer $apiKey")
            http.setRequestProperty("Accept", "text/event-stream")
            http.outputStream.use { it.write(body.toString().toByteArray()) }
            if (http.responseCode != 200) {
                val error = http.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                throw ApiException(http.responseCode, errorMessage(error))
            }
            val extractor = ObjectExtractor()
            val raw = StringBuilder()
            var received = 0
            val shown = HashSet<Int>()
            val reader = http.inputStream.bufferedReader()
            suspend fun handle(delta: String) {
                if (raw.length < 3000) raw.append(delta)
                for (obj in extractor.feed(delta)) {
                    mlog("RAW ${c.model} $obj")
                    received++
                    val o = runCatching { JSONObject(obj) }.getOrNull() ?: continue
                    val text = o.optString("t").trim()
                    o.optString("k").takeIf { it.isNotBlank() }?.let { learn(it) }
                    val item = items.getOrNull(o.optInt("i", 0) - 1)
                    // 번호가 없거나 겹치면, 번역에 일본어가 남아 있으면 건너뜁니다. (원문이 그대로 보이는 편이 오번역보다 낫습니다)
                    if (text.isEmpty() || item == null || !shown.add(o.optInt("i")) ||
                        (lang == "ja" && hasSourceScript(text)) || tooShort(o.optString("s").ifBlank { item.source }, text)) continue
                    remember(text)
                    withContext(Dispatchers.Main) {
                        onBubble(Bubble(item.box, text, item.glyph, item.vertical, item.background))
                    }
                }
            }
            val other = StringBuilder()
            var firstPayload = ""
            while (true) {
                val line = reader.readLine() ?: break
                if (!line.startsWith("data:")) {
                    if (other.length < 50000) other.append(line).append('\n')
                    continue
                }
                val payload = line.substring(5).trim()
                if (payload == "[DONE]") break
                if (firstPayload.isEmpty()) firstPayload = payload
                val delta = runCatching {
                    JSONObject(payload).optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("delta")?.optString("content")
                }.getOrNull().orEmpty()
                if (delta.isEmpty() || delta == "null") continue
                handle(delta)
            }
            // 스트리밍을 하지 않고 한 번에 보낸 응답(GitHub Models 등)도 읽습니다.
            if (raw.isEmpty() && other.isNotBlank()) {
                val whole = runCatching {
                    JSONObject(other.toString()).optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")?.optString("content")
                }.getOrNull().orEmpty()
                if (whole.isNotEmpty() && whole != "null") handle(whole)
                else mlog("읽지 못한 응답: ${other.take(400)}")
            }
            if (raw.isEmpty() && firstPayload.isNotEmpty()) mlog("내용 없는 스트림: ${firstPayload.take(400)}")
            if (received == 0 && !Regex("\\[\\s*]").containsMatchIn(raw))
                throw EmptyResult("응답을 읽지 못했어요 (${c.model}): ${raw.toString().take(100)}")
        } finally {
            killer.cancel()
            http.disconnect()
        }
    }
}
