package com.example.mangalens

import android.content.Context
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.ThinkingConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 인터넷 없이 기기 안에서만 번역합니다. (번역: Gemma 4 / LiteRT-LM, 글자 인식은 TextFinder가 맡습니다.)
 */
class OfflineTranslator(private val context: Context, private val modelPath: String) {
    @Volatile var lang = "ja"
    @Volatile var glossary = ""
    private var llm: Engine? = null
    private val recent = ArrayDeque<String>()
    private val prefs = context.getSharedPreferences("offline", Context.MODE_PRIVATE)

    /** 모델을 미리 메모리에 올려 첫 번역을 빠르게 합니다. */
    suspend fun warmUp() { loadEngine() }

    private val loadLock = Mutex()

    // GPU가 훨씬 빠르지만 일부 기기에서 죽을 수 있어요. 시작 전에 표시를 남기고, 표시가 남은 채 앱이 죽었다면 다음부터 CPU만 씁니다.
    // 미리 불러오기와 번역이 동시에 엔진을 만들면 충돌하므로 한 번에 하나만 만듭니다.
    private suspend fun loadEngine(): Engine = loadLock.withLock {
        withContext(Dispatchers.IO) {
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
                val ready = engine ?: try {
                    Engine(EngineConfig(modelPath = modelPath, backend = Backend.CPU(), cacheDir = context.cacheDir.path))
                        .also { it.initialize() }
                } catch (e: Throwable) {
                    // 이전에 만든 캐시가 맞지 않아 실패할 수 있어서, 캐시를 지우고 캐시 없이 다시 시도합니다.
                    runCatching { context.cacheDir.listFiles()?.forEach { f -> f.deleteRecursively() } }
                    try {
                        Engine(EngineConfig(modelPath = modelPath, backend = Backend.CPU())).also { it.initialize() }
                    } catch (e2: Throwable) {
                        throw IllegalStateException(
                            "오프라인 모델을 열지 못했어요. 앱에서 모델을 삭제한 뒤 다시 받아 주세요 (${e2.javaClass.simpleName})", e2
                        )
                    }
                }
                llm = ready
                ready
            }
        }
    }

    /** 번역이 한 줄씩 완성될 때마다 바로 onBubble을 (메인 스레드에서) 부릅니다. */
    suspend fun translate(items: List<OcrItem>, onBubble: suspend (Bubble) -> Unit) {
        if (items.isEmpty()) return
        translateAll(items) { i, ko ->
            val item = items.getOrNull(i) ?: return@translateAll
            withContext(Dispatchers.Main) {
                onBubble(Bubble(item.box, ko, item.glyph, item.vertical, item.background))
            }
        }
    }

    private suspend fun translateAll(items: List<OcrItem>, onEach: suspend (Int, String) -> Unit) =
        withContext(Dispatchers.IO) {
            val engine = loadEngine()
            val prompt = translationPrompt(lang, items, glossary, recent.toList(), hasImage = false)
            val extractor = StringArrayExtractor()
            var index = 0
            var received = 0
            val sampler = SamplerConfig(topK = 10, topP = 0.95, temperature = 0.2)
            // Gemma 4 기본 생각(thinking) 토큰 생성을 꺼서 기기 안에서 첫 번역이 바로 나오게 합니다.
            val conversation = runCatching {
                engine.createConversation(ConversationConfig(samplerConfig = sampler, thinkingConfig = ThinkingConfig(enableThinking = false, thinkingTokenBudget = 0)))
            }.getOrElse {
                engine.createConversation(ConversationConfig(samplerConfig = sampler))
            }
            conversation.use { conv ->
                conv.sendMessageAsync(prompt).collect { chunk ->
                        for (ko in extractor.feed(chunk.toString())) {
                            received++
                            val text = (if (lang == "ja") cleanKorean(ko) else ko.trim()).orEmpty()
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

    /** 온라인 모드로 바꾸면 램을 돌려줍니다. 다음에 필요하면 다시 불러옵니다. */
    fun unload() {
        runCatching { llm?.close() }
        llm = null
    }

    fun close() = unload()
}
