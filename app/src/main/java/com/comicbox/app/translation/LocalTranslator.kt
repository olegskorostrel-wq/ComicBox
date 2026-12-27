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
            val a = id.substringBefore('|').split(',').map(String::toInt)
            require(a.size == 12 && a[0] in 1..4000 && a[1] in 1..4000)
            val rect = Rect(a[2],a[3],a[4],a[5])
            require(Rect(0,0,a[0],a[1]).contains(rect) && !rect.isEmpty)
            val lettering = Rect(a[8],a[9],a[10],a[11])
            require(Rect(0,0,a[0],a[1]).contains(lettering) && !lettering.isEmpty)
            return Placement(a[0],a[1],rect,a[6],RegionKind.entries[a[7]],lettering)
        }
    }
}

internal suspend fun <T> Task<T>.resultAsync(): T = suspendCancellableCoroutine { continuation ->
    addOnCompleteListener { task ->
        if (task.isSuccessful) continuation.resume(task.result)
        else continuation.resumeWithException(task.exception ?: IllegalStateException("ML task stopped"))
    }
}

internal class LocalTranslator(private val language: String) : Closeable {
    init { require(language in sourceLanguages) }
    private val ocr = lazy { when (language) {
        "ja" -> TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
        "zh" -> TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
        "ko" -> TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
        "hi" -> TextRecognition.getClient(DevanagariTextRecognizerOptions.Builder().build())
        else -> TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    } }
    private val model = lazy { Translation.getClient(TranslatorOptions.Builder()
        .setSourceLanguage(language).setTargetLanguage("ru").build()) }
    private val translator by model
    private var ready = false

    suspend fun prepare() {
        if (ready) return
        translator.downloadModelIfNeeded(DownloadConditions.Builder().build()).resultAsync()
        ready = true
    }

    suspend fun recognize(page: Bitmap) = recognize(page, SpeechAreas.find(page))

    suspend fun recognize(page: Bitmap, areas: List<Area>, evidence: List<LineEvidence> = emptyList()): List<TextRegion> {
        val regions = mutableListOf<TextRegion>()
        for (area in areas) {
            currentCoroutineContext().ensureActive()
            val input = SpeechAreas.crop(page,area)
            val vertical = area.vertical && (language == "ja" || language == "zh")
            val strip = if (vertical && language == "zh") SpeechAreas.horizontalStrip(input) else null
            // Supersample narrow normalized columns to retain small kana and repeated glyphs.
            val crop = if (area.rect.height() < 76 && input.width <= 600) {
                Bitmap.createScaledBitmap(input,input.width*2,input.height*2,true).also { input.recycle() }
            } else if ((vertical || language == "zh") && input.width <= 720 && input.height <= 1200) {
                Bitmap.createScaledBitmap(input,input.width*3/2,input.height*3/2,true).also { input.recycle() }
            } else input
            val direct = read(crop,vertical)
            val primary = strip?.let { (row,count) ->
                fun complete(text: String) = text.count(Char::isLetter) == count &&
                    text.filter(Char::isLetter).all { c -> c in '\u3400'..'\u9fff' }
                // Prefer agreement with the original column over a different
                // single high-confidence reading of similar Han characters.
                val value = read(row.copy(Bitmap.Config.ARGB_8888,false),false)
                try {
                    if (complete(value.first) && value.second) value else {
                        val attempts = mutableListOf(value,direct)
                        val scales = if (complete(direct.first)) listOf(15,20) else listOf(20,18)
                        var confirmed: Pair<String,Boolean>? = null
                        for (scale in scales) {
                            val resized = Bitmap.createScaledBitmap(row,row.width*scale/10,row.height*scale/10,true)
                            val attempt = read(resized,false)
                            if (!complete(attempt.first)) continue
                            if (attempts.any { sameLetters(it.first,attempt.first) }) {
                                confirmed = attempt.first to true
                                break
                            }
                            attempts.add(attempt)
                        }
                        confirmed ?: attempts.firstOrNull { it.second && complete(it.first) }
                    }
                } finally { row.recycle() }
            } ?: direct
            val (candidate,confident) = if ((!primary.second || !matchesScript(primary.first)) &&
                area.rect.width() <= 800 && area.rect.height() <= 1200) {
                val r = area.rect
                // ML Kit requires both dimensions >= 32. A single tiny candidate
                // must never abort the remaining dialogue on the page.
                val original = if (minOf(r.width(),r.height()) >= 32) {
                    Bitmap.createBitmap(page,r.left,r.top,r.width(),r.height())
                } else Bitmap.createBitmap(r.width()+32,r.height()+32,Bitmap.Config.ARGB_8888).also {
                    android.graphics.Canvas(it).apply {
                        drawColor(area.color)
                        drawBitmap(page,r,Rect(16,16,r.width()+16,r.height()+16),null)
                    }
                }
                val alternative = read(original,vertical)
                if (alternative.second && matchesScript(alternative.first)) alternative else primary
            } else primary
            val support = evidence.filter { area.rect.contains(it.box.centerX(),it.box.centerY()) }
                .let { lines ->
                    if (vertical) lines.sortedWith(compareByDescending<LineEvidence> { it.box.centerX() }
                        .thenBy { it.box.top }) else lines.sortedBy { it.box.top }
                }
            val full = support.joinToString(if (vertical) "" else " ") { it.text }
            val agreement = sameLetters(candidate,full)
            // Cropping can confuse similar glyphs. In transcript-only regions prefer well-read
            // original lines to a low-resolution rescan, without painting over the original.
            val rawLetters = full.filter(Char::isLetterOrDigit).lowercase()
            val rescanned = candidate.filter(Char::isLetterOrDigit).lowercase()
            val preferFull = !area.overlay && rawLetters.length >= 12 &&
                support.any { it.text.count(Char::isLetter) >= 5 && it.confidence >= .80f } &&
                ((rawLetters.length == rescanned.length && rawLetters.indices.count { rawLetters[it] != rescanned[it] } <= 1) ||
                    (rawLetters.length == rescanned.length+1 && rawLetters.endsWith(rescanned))) && matchesScript(full)
            // A scaled crop can confidently confuse two similar Han characters.
            // Only arbitrate a one-character disagreement on a short, single line.
            val confirmedFull = language == "zh" && !vertical && support.size == 1 &&
                support.first().confidence >= .55f && rawLetters.length in 2..12 &&
                rawLetters.length == rescanned.length && rawLetters.all { it in '\u3400'..'\u9fff' } &&
                rawLetters.indices.count { rawLetters[it] != rescanned[it] } == 1 &&
                area.rect.width() <= 720 && area.rect.height() < 76 &&
                read(SpeechAreas.crop(page,area),false).first.filter(Char::isLetterOrDigit) == rawLetters
            val text = if (preferFull || confirmedFull) full else candidate
            val verified = preferFull || confirmedFull || confident || agreement || (matchesScript(text) && area.rect.width() <= 688 && area.rect.height() <= 1168 &&
                verify(page,area,vertical,text))
            val kind = if (!verified || !matchesScript(text))
                RegionKind.UNKNOWN else SpeechAreas.classify(area,text)
            val key = Placement(page.width,page.height,area.rect,if (area.overlay) area.color else 0,kind,area.lettering)
            regions.add(TextRegion(key.id(),kind,text))
        }
        return regions
    }

    data class LineEvidence(val box: Rect,val text: String,val confidence: Float)
    suspend fun locate(page: Bitmap): List<LineEvidence> {
        // The borrowed full image must remain valid until the native task finishes.
        val blocks = withContext(NonCancellable) {
            ocr.value.process(InputImage.fromBitmap(page,0)).resultAsync().textBlocks
        }
        return blocks.filter { block ->
            val text = block.text.trim()
            val letters = text.filter(Char::isLetter)
            matchesScript(text) && (!letters.all(Char::isUpperCase) || text.trim().contains(' ')) &&
                !SpeechAreas.sound.matches(text) && block.lines.any { it.confidence >= .45f }
        }.mapNotNull { block ->
            block.boundingBox?.let { LineEvidence(it,block.text.replace('\n',' '),block.lines.map { line -> line.confidence }.average().toFloat()) }
        }.take(48)
    }

    private fun sameLetters(a: String,b: String): Boolean {
        fun normalize(s: String) = s.filter(Char::isLetterOrDigit).lowercase()
        return a.count(Char::isLetter) >= 4 && normalize(a) == normalize(b)
    }

    private suspend fun read(crop: Bitmap, vertical: Boolean): Pair<String,Boolean> {
        val task = ocr.value.process(InputImage.fromBitmap(crop,0))
        task.addOnCompleteListener { crop.recycle() }
        val lines = task.resultAsync().textBlocks.flatMap { it.lines }
        val sorted = if (vertical) lines.sortedWith(compareByDescending<com.google.mlkit.vision.text.Text.Line> { it.boundingBox?.centerX() }
            .thenBy { it.boundingBox?.top })
            else lines.sortedBy { it.boundingBox?.centerY() }
        val text = sorted.joinToString(if (vertical) "" else " ") { it.text.trim() }.trim()
        return text to lines.all { it.confidence >= .55f }
    }

    private suspend fun verify(page: Bitmap, area: Area, vertical: Boolean, text: String): Boolean {
        val input = SpeechAreas.crop(page,area)
        if (vertical && language == "zh" && sameLetters(text,read(input.copy(Bitmap.Config.ARGB_8888,false),true).first)) {
            input.recycle()
            return true
        }
        val scaled = Bitmap.createScaledBitmap(input,maxOf(32,input.width*9/10),maxOf(32,input.height*9/10),true)
        input.recycle()
        val second = read(scaled,vertical).first
        return second == text || sameLetters(second,text)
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
                val initial = responses[i].resultAsync().trim()
                val translated = refineDialogue(language,entry.value.source,initial) {
                    translator.translate(it).resultAsync().trim()
                }
                if (translated.none { it in 'А'..'я' || it == 'Ё' || it == 'ё' }) {
                    classified[entry.index] = entry.value.copy(kind = RegionKind.UNKNOWN)
                } else replies.add(entry.value.id to translated)
            }
        }
        return PageTranslation.validated(classified,replies)
    }

    override fun close() {
        if (ocr.isInitialized()) ocr.value.close()
        if (model.isInitialized()) model.value.close()
    }
}
