package com.comicbox.app.translation

import android.os.SystemClock
import com.comicbox.app.BookSession
import com.comicbox.app.data.BookPages
import com.comicbox.app.data.chapterIndex
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import kotlin.math.ceil

internal enum class Stage { READING, PACK, TRANSLATING, ERROR, PACK_ERROR, OCR_ERROR, TRANSLATE_ERROR }
internal data class ReaderTranslations(
    val pages: Map<Int,PageTranslation> = emptyMap(),
    val stage: Stage = Stage.READING,
    val original: Int = -1,
    val source: Map<String,String> = emptyMap(),
    val languageCodes: List<String> = emptyList(),
    val engineCode: Int? = null,
    val cached: Boolean = false
)

/** Owned by one open reader and a single language. No bitmap is retained in state. */
internal class ReadingTranslation(private val session: BookSession, private val language: String,
    private val refreshPage: Int? = null, private val packTimeoutMs: () -> Long = { 120000L }) {
    private val book = session.comic
    private val parts = session.pages.parts
    private val fingerprints = mutableMapOf<Int,String>()
    private val keys = object : AbstractList<TranslationPageKey>() {
        override val size get() = book.pageMap.size
        override fun get(index: Int): TranslationPageKey {
            val original = book.pageMap[index]
            val part = parts[parts.chapterIndex(original)]
            val signature = fingerprints.getOrPut(part.start) { fingerprint(part.file) }
            val version = "areas7-$language"
            return TranslationPageKey(book.id, original, signature, "ru", version, "mlkit1", "fit1")
        }
    }

    private val state = MutableStateFlow(ReaderTranslations())
    val results = state.asStateFlow()
    private val timings = ArrayDeque<Long>()
    private var readingSeconds = 5.0
    private var lastMove = 0L
    private var previous = -1

    private fun recordMove(position: Int) {
        val now = SystemClock.elapsedRealtime()
        if (position == previous + 1 && previous >= 0) {
            val seconds = (now-lastMove)/1000.0
            if (seconds in .3..60.0) readingSeconds = readingSeconds*.65 + seconds*.35
        }
        lastMove = now
        previous = position
    }

    private fun latency(): Double {
        if (timings.isEmpty()) return 2.0
        return timings.sorted()[ceil(timings.size*.95).toInt()-1]/1000.0
    }

    suspend fun run(positions: Flow<Int>) = withContext(Dispatchers.IO) {
        try {
            val root = File(parts.first().file.parentFile,"translation")
            // Reader deletion or cancellation must not re-create a removed book.
            ensureActive()
            check(root.isDirectory || root.mkdir())
            val cache = DiskTranslationCache(root.toPath())
            val queue = ReadAheadQueue(cache)
            var refresh = refreshPage
            var engine: PageLanguages? = null
            try {
                positions.distinctUntilChanged().collectLatest { position ->
                    recordMove(position)
                    val nearby = keys.subList(maxOf(0,position-1),minOf(keys.size,position+9))
                    val ready = mutableMapOf<Int,PageTranslation>()
                    for (key in nearby) {
                        val value = state.value.pages[key.page] ?: cache.get(key) ?: recoverPrevious(cache,key)
                        if (value != null) ready[key.page] = value
                    }
                    val current = keys[position]
                    val retry = current.page == refresh
                    if (retry) {
                        ready.remove(current.page)
                        queue.retry(current)
                    }
                    var source = if (retry) emptyMap() else cache.get(rawKey(current))?.blocks.orEmpty()
                    var languages = ready[current.page]?.languages().orEmpty()
                    val cached = current.page in ready
                    fun emitPage(stage: Stage = Stage.READING, error: Exception? = null) {
                        state.value = ReaderTranslations(ready.toMap(),stage,current.page,source,languages,
                            (error as? com.google.mlkit.common.MlKitException)?.errorCode,cached)
                    }
                    emitPage()
                    try {
                        while (currentCoroutineContext().isActive) {
                            queue.move(keys,position,readingSeconds,latency())
                            val batch = queue.take(3, allowPartial = true) ?: break
                            try {
                                for (key in batch.keys) {
                                    currentCoroutineContext().ensureActive()
                                    val processor = engine ?: PageLanguages(language).also { engine = it }
                                    val start = SystemClock.elapsedRealtime()
                                    val target = book.pageMap[position] == key.page
                                    val regions = recognize(cache,key,processor, target && retry)
                                    if (target) {
                                        source = regions.associate { it.id to it.source }
                                        languages = regions.map { it.code() }.filter { it in sourceLanguages }.distinct()
                                    }
                                    // Never trigger an unrelated language download merely by looking ahead.
                                    if (!target && regions.any {
                                        it.code() in sourceLanguages && it.code() !in ready[current.page]?.languages().orEmpty()
                                    }) return@collectLatest
                                    val hasText = regions.any { it.kind == RegionKind.DIALOGUE || it.kind == RegionKind.CAPTION }
                                    val before = SystemClock.elapsedRealtime()
                                    if (hasText) {
                                        if (target) emitPage(Stage.PACK)
                                        withTimeoutOrNull(packTimeoutMs()) { processor.prepare(regions); true } ?: error("Model unavailable")
                                        if (target) emitPage(Stage.TRANSLATING)
                                    }
                                    val after = SystemClock.elapsedRealtime()
                                    val translated = processor.translate(regions)
                                    currentCoroutineContext().ensureActive()
                                    queue.publish(batch,key,translated)
                                    if (target) refresh = null
                                    ready[key.page] = translated
                                    emitPage()
                                    timings.addLast(SystemClock.elapsedRealtime()-start-(after-before))
                                    if (timings.size > 24) timings.removeFirst()
                                }
                            } finally { queue.fail(batch) }
                        }
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (error: Exception) {
                        if (current.page !in ready) emitPage(when (state.value.stage) {
                            Stage.PACK -> Stage.PACK_ERROR
                            Stage.TRANSLATING -> Stage.TRANSLATE_ERROR
                            else -> Stage.OCR_ERROR
                        },error)
                    }
                }
            } finally { engine?.close() }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { state.value = state.value.copy(stage = Stage.ERROR) }
    }

    private fun rawKey(key: TranslationPageKey) =
        key.copy(target="source",translationVersion="raw",layoutVersion="coordinates1")

    private fun recoverPrevious(cache: DiskTranslationCache, key: TranslationPageKey): PageTranslation? {
        val legacy = key.copy(recognitionVersion=if (language == AUTO) "areas6-auto2" else "areas5-ml1-$language")
        val old = cache.get(legacy) ?: return null
        if (old.blocks.isEmpty() || old.needsReview) return null
        cache.get(rawKey(legacy))?.let { cache.put(rawKey(key),it) }
        cache.put(key,old)
        return old
    }

    private suspend fun recognize(cache: DiskTranslationCache, key: TranslationPageKey,
        processor: PageLanguages, refresh: Boolean): List<TextRegion> {
        val rawKey = rawKey(key)
        if (!refresh) cache.get(rawKey)?.let { raw ->
            return raw.blocks.map { (id,text) -> TextRegion(id,Placement.read(id).kind,text) } +
                raw.unresolvedRegionIds.map { TextRegion(it,RegionKind.UNKNOWN,"") }
        }
        // Open only the required part, independently of the visible pager's mutex and image caches.
        val part = parts[parts.chapterIndex(key.page)]
        val source = BookPages.open(part.file,part.pdf)
        val bitmap = try { source.image(key.page-part.start,1800) } finally { source.close() }
        val regions = try { processor.recognize(bitmap) } finally { bitmap.recycle() }
        currentCoroutineContext().ensureActive()
        val known = regions.filter { it.kind != RegionKind.UNKNOWN }.associate { it.id to it.source }
        val uncertain = regions.filter { it.kind == RegionKind.UNKNOWN }.map { it.id }.toSet()
        cache.put(rawKey,PageTranslation.fromStorage(known,uncertain))
        return regions
    }
}

// Imported chapter files are immutable and private. Sample both ends instead of hashing a whole
// gigabyte on every open. The book UUID and original index also form part of every cache key.
private fun fingerprint(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    RandomAccessFile(file,"r").use { input ->
        val size = input.length()
        digest.update("$size/${file.lastModified()}".toByteArray())
        val buf = ByteArray(minOf(32768L,size).toInt())
        input.readFully(buf)
        digest.update(buf)
        if (size > buf.size) {
            input.seek(size-buf.size)
            input.readFully(buf)
            digest.update(buf)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}
