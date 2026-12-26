package com.comicbox.app.translation

import android.graphics.Bitmap
import android.graphics.Rect
import com.google.android.gms.tasks.Task
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.*
import java.io.Closeable
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal val sourceLanguages = linkedMapOf(
    "en" to "Английский", "ja" to "Японский", "zh" to "Китайский", "ko" to "Корейский",
    "es" to "Испанский", "fr" to "Французский", "de" to "Немецкий", "it" to "Итальянский",
    "pt" to "Португальский", "hi" to "Хинди", "pl" to "Польский", "tr" to "Турецкий",
    "nl" to "Нидерландский", "vi" to "Вьетнамский", "id" to "Индонезийский"
)

internal data class Placement(val w: Int, val h: Int, val rect: Rect, val color: Int, val kind: RegionKind,
    val lettering: Rect) {
    fun id() = listOf(w,h,rect.left,rect.top,rect.right,rect.bottom,color,kind.ordinal,
        lettering.left,lettering.top,lettering.right,lettering.bottom).joinToString(",")
    companion object {
        fun read(id: String): Placement {
            val a = id.split(',').map(String::toInt)
            require(a.size == 12 && a[0] in 1..4000 && a[1] in 1..4000)
            val rect = Rect(a[2],a[3],a[4],a[5])
            require(Rect(0,0,a[0],a[1]).contains(rect) && !rect.isEmpty)
            val lettering = Rect(a[8],a[9],a[10],a[11])
            require(Rect(0,0,a[0],a[1]).contains(lettering) && !lettering.isEmpty)
            return Placement(a[0],a[1],rect,a[6],RegionKind.entries[a[7]],lettering)
        }
    }
}

private suspend fun <T> Task<T>.resultAsync(): T = suspendCancellableCoroutine { continuation ->
    addOnCompleteListener { task ->
        if (task.isSuccessful) continuation.resume(task.result)
        else continuation.resumeWithException(task.exception ?: IllegalStateException("ML task stopped"))
    }
}

internal class LocalTranslator(private val language: String) : Closeable {
    init { require(language in sourceLanguages) }
    private val recognizer = when (language) {
        "ja" -> TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
        "zh" -> TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
        "ko" -> TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
        "hi" -> TextRecognition.getClient(DevanagariTextRecognizerOptions.Builder().build())
        else -> TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }
    private val translator = Translation.getClient(TranslatorOptions.Builder()
        .setSourceLanguage(language).setTargetLanguage("ru").build())
    private var ready = false

    suspend fun prepare() {
        if (ready) return
        translator.downloadModelIfNeeded(DownloadConditions.Builder().build()).resultAsync()
        ready = true
    }

    suspend fun recognize(page: Bitmap): List<TextRegion> {
        val regions = mutableListOf<TextRegion>()
        for (area in SpeechAreas.find(page)) {
            currentCoroutineContext().ensureActive()
            val input = SpeechAreas.crop(page,area)
            val vertical = area.vertical && (language == "ja" || language == "zh")
            // Supersample narrow normalized columns to retain small kana and repeated glyphs.
            val crop = if ((vertical || language == "zh") && input.width <= 720 && input.height <= 1200) {
                Bitmap.createScaledBitmap(input,input.width*3/2,input.height*3/2,true).also { input.recycle() }
            } else input
            val (text,confident) = read(crop,vertical)
            // A second pass at a different resolution must agree before showing uncertain text.
            val verified = confident || (matchesScript(text) && area.rect.width() <= 688 && area.rect.height() <= 1168 &&
                verify(page,area,vertical,text))
            val kind = if (!verified || !matchesScript(text))
                RegionKind.UNKNOWN else SpeechAreas.classify(area,text)
            val key = Placement(page.width,page.height,area.rect,area.color,kind,area.lettering)
            regions.add(TextRegion(key.id(),kind,text))
        }
        return regions
    }

    private suspend fun read(crop: Bitmap, vertical: Boolean): Pair<String,Boolean> {
        val task = recognizer.process(InputImage.fromBitmap(crop,0))
        task.addOnCompleteListener { crop.recycle() }
        val lines = task.resultAsync().textBlocks.flatMap { it.lines }
        val sorted = if (vertical) lines.sortedByDescending { it.boundingBox?.centerX() }
            else lines.sortedBy { it.boundingBox?.centerY() }
        val text = sorted.joinToString(if (vertical) "" else " ") { it.text.trim() }.trim()
        return text to lines.all { it.confidence >= .55f }
    }

    private suspend fun verify(page: Bitmap, area: Area, vertical: Boolean, text: String): Boolean {
        val input = SpeechAreas.crop(page,area)
        val scaled = Bitmap.createScaledBitmap(input,input.width*9/10,input.height*9/10,true)
        input.recycle()
        return read(scaled,vertical).first == text
    }

    // A selected CJK recognizer can also emit Latin lookalikes on an unrelated page.
    // Do not paint over a page if the alphabet conflicts with the reader's selection.
    private fun matchesScript(text: String): Boolean {
        val letters = text.filter(Char::isLetter)
        val expected = letters.count { c ->
            when (language) {
                "ja" -> c in '\u3040'..'\u30ff' || c in '\u3400'..'\u9fff'
                "zh" -> c in '\u3400'..'\u9fff'
                "ko" -> c in '\uac00'..'\ud7af' || c in '\u3130'..'\u318f'
                "hi" -> c in '\u0900'..'\u097f'
                else -> Character.UnicodeScript.of(c.code) == Character.UnicodeScript.LATIN
            }
        }
        return expected >= 2 && expected * 2 >= letters.length
    }

    // One session per book/language. No cloud translator, API key, metered requests or fallbacks.
    suspend fun translate(regions: List<TextRegion>): PageTranslation {
        val replies = mutableListOf<Pair<String,String>>()
        val classified = regions.toMutableList()
        val jobs = regions.withIndex().filter { it.value.kind in listOf(RegionKind.CAPTION,RegionKind.DIALOGUE) }
        if (jobs.isNotEmpty()) prepare()
        for (group in jobs.chunked(4)) {
            currentCoroutineContext().ensureActive()
            val responses = group.map { translator.translate(it.value.source) }
            for ((i,entry) in group.withIndex()) {
                val translated = responses[i].resultAsync().trim()
                if (translated.none { it in 'А'..'я' || it == 'Ё' || it == 'ё' }) {
                    classified[entry.index] = entry.value.copy(kind = RegionKind.UNKNOWN)
                } else replies.add(entry.value.id to translated)
            }
        }
        return PageTranslation.validated(classified,replies)
    }

    override fun close() {
        recognizer.close()
        translator.close()
    }
}
