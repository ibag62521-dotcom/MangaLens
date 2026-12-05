package com.example.mangalens

import android.graphics.Bitmap
import android.graphics.Rect
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.tasks.await

data class Bubble(val box: Rect, val text: String)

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

    suspend fun translate(bitmap: Bitmap): List<Bubble> {
        val result = recognizer.process(InputImage.fromBitmap(bitmap, 0)).await()
        return result.textBlocks.mapNotNull { block ->
            val box = block.boundingBox ?: return@mapNotNull null
            val source = join(block)
            if (source.none { it.isLetter() }) return@mapNotNull null
            Bubble(box, translator.translate(source).await())
        }
    }

    // 세로쓰기는 오른쪽 줄부터, 가로쓰기는 위에서부터 이어 붙입니다.
    private fun join(block: Text.TextBlock): String {
        val lines = block.lines
        if (lang != "ja") {
            return lines.joinToString(" ") { it.text }.replace("- ", "").lowercase()
        }
        val vertical = lines.count {
            val b = it.boundingBox
            b != null && b.height() > b.width()
        } > lines.size / 2
        val ordered = if (vertical) lines.sortedByDescending { it.boundingBox?.right ?: 0 }
        else lines.sortedBy { it.boundingBox?.top ?: 0 }
        return ordered.joinToString("") { it.text }
    }

    fun close() {
        recognizer.close()
        translator.close()
    }
}
