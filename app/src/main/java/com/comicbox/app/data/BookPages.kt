package com.comicbox.app.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.pdf.PdfRenderer
import android.media.ExifInterface
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.util.zip.ZipFile
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import java.util.Locale
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private val NATURAL = Comparator<String> { a, b ->
    val ca = a.lowercase(); val cb = b.lowercase()
    var i = 0; var j = 0
    while (i < ca.length && j < cb.length) {
        val da = ca[i].isDigit(); val db = cb[j].isDigit()
        if (da && db) {
            val si = i; val sj = j
            while (i < ca.length && ca[i].isDigit()) i++
            while (j < cb.length && cb[j].isDigit()) j++
            val na = ca.substring(si, i).trimStart('0')
            val nb = cb.substring(sj, j).trimStart('0')
            if (na.length != nb.length) return@Comparator na.length - nb.length
            val c = na.compareTo(nb)
            if (c != 0) return@Comparator c
        } else {
            val c = ca[i].compareTo(cb[j])
            if (c != 0) return@Comparator c
            i++; j++
        }
    }
    (ca.length - i) - (cb.length - j)
}

data class BookPart(val start: Int, val count: Int, val title: String, internal val file: File, internal val pdf: Boolean)

internal fun chapterStart(folder: File): Int? {
    val start = folder.name.removePrefix("chapter-").toIntOrNull() ?: return null
    return start.takeIf { it > 0 && folder.name == "chapter-$it" }
}

/** Global page numbers stay stable. Keep only the active archive or PDF renderer open. */
class BookPages private constructor(val parts: List<BookPart>, initial: PageSource) {
    val count = parts.last().let { it.start + it.count }
    private val lock = Mutex()
    private var active = parts.first()
    private var source: PageSource? = initial
    private var closed = false

    private suspend fun <T> page(index: Int, use: suspend (PageSource, Int) -> T): T = lock.withLock {
        check(!closed)
        require(index in 0 until count)
        if (index !in active.start until active.start + active.count || source == null) {
            val part = parts.last { it.start <= index }
            source?.close()
            source = null
            val next = PageSource.open(part.file, part.pdf)
            if (next.count != part.count) {
                next.close()
                error("Unexpected chapter length")
            }
            active = part
            source = next
        }
        use(checkNotNull(source), index - active.start)
    }

    suspend fun image(index: Int, size: Int, shortSide: Boolean = false): Bitmap =
        page(index) { source, local -> source.image(local, size, shortSide) }

    suspend fun export(pageMap: List<Int>, destination: File) = withContext(Dispatchers.IO) {
        require(pageMap.isNotEmpty() && pageMap.distinct().size == pageMap.size && pageMap.all { it in 0 until count })
        ZipOutputStream(destination.outputStream().buffered()).use { output ->
            output.setMethod(ZipOutputStream.DEFLATED)
            pageMap.forEachIndexed { position, original ->
                coroutineContext.ensureActive()
                page(original) { source, local -> source.writePage(local, position, output) }
            }
        }
    }

    suspend fun close() = withContext(NonCancellable) {
        lock.withLock { closed = true; source?.close(); source = null }
    }

    companion object {
        suspend fun open(file: File, isPdf: Boolean, total: Int? = null): BookPages {
            val initial = PageSource.open(file, isPdf)
            try {
                return withContext(Dispatchers.IO) {
                    val parts = mutableListOf(BookPart(0, initial.count, "", file, isPdf))
                    var end = initial.count
                    while (total != null && end < total) {
                        coroutineContext.ensureActive()
                        val dir = File(file.parentFile, "chapter-$end")
                        val meta = org.json.JSONObject(File(dir, "chapter.json").readText())
                        val length = meta.getInt("count")
                        require(length in 1..(total - end))
                        val pdf = meta.getBoolean("pdf")
                        val data = File(dir, if (pdf) "book.pdf" else "book.zip")
                        check(data.isFile)
                        parts.add(BookPart(end, length, meta.optString("title"), data, pdf))
                        end += length
                    }
                    require(total == null || end == total)
                    BookPages(parts, initial)
                }
            } catch (error: Throwable) { initial.close(); throw error }
        }
    }
}

private class PageSource private constructor(
    private val zip: ZipFile?, private val pdf: PdfRenderer?, private val names: List<String>
) {
    private val lock = Mutex()
    private var closed = false
    private val pageCache = java.util.LinkedHashMap<String, Bitmap>(4, .75f, true)
    private val thumbCache = java.util.LinkedHashMap<String, Bitmap>(64, .75f, true)
    val count = pdf?.pageCount ?: names.size

    suspend fun image(index: Int, size: Int, shortSide: Boolean = false): Bitmap = withContext(Dispatchers.IO) {
        lock.withLock {
            check(!closed)
            require(index in 0 until count)
            val cache = if (size <= 600) thumbCache else pageCache
            val key = "$index:$size:$shortSide"
            cache[key]?.let { return@withLock it }
            val rendered = if (pdf != null) {
                pdf.openPage(index).use { page ->
                    val side = if (shortSide) min(page.width, page.height) else max(page.width, page.height)
                    val pixelBudget = kotlin.math.sqrt(8.0 * 1024 * 1024 / (page.width.toDouble() * page.height)).toFloat()
                    val scale = min(min(size.toFloat() / side, 4000f / max(page.width, page.height)), pixelBudget)
                    val bitmap = Bitmap.createBitmap(max(1, (page.width * scale).roundToInt()),
                        max(1, (page.height * scale).roundToInt()), Bitmap.Config.ARGB_8888)
                    bitmap.eraseColor(Color.WHITE)
                    try {
                        page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        bitmap
                    } catch (error: Throwable) { bitmap.recycle(); throw error }
                }
            } else {
                val archive = checkNotNull(zip)
                val entry = checkNotNull(archive.getEntry(names[index]))
                decodeImage(size, shortSide) { archive.getInputStream(entry) }
            }
            cache[key] = rendered
            val limit = if (size <= 600) 64 else 3
            val bytes = if (size <= 600) 8 * 1024 * 1024 else 48 * 1024 * 1024
            while (cache.size > limit || (cache.size > 1 && cache.values.sumOf { it.allocationByteCount.toLong() } > bytes)) {
                cache.remove(cache.keys.first())
            }
            // Evicted bitmaps may still be displayed by Compose: release references, never recycle here.
            rendered
        }
    }

    suspend fun writePage(original: Int, position: Int, output: ZipOutputStream) {
        if (pdf != null) {
            val bitmap = image(original, 2400)
            try {
                output.putNextEntry(ZipEntry(String.format(Locale.ROOT, "%03d.jpg", position + 1)))
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, output))
                output.closeEntry()
            } finally { /* Cache owns this bitmap until eviction/close. */ }
        } else lock.withLock {
            check(!closed)
            val archive = checkNotNull(zip)
            val name = names[original]
            val extension = name.substringAfterLast('.')
            output.putNextEntry(ZipEntry(String.format(Locale.ROOT, "%03d", position + 1) + "." + extension))
            archive.getInputStream(checkNotNull(archive.getEntry(name))).use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    coroutineContext.ensureActive()
                    val n = input.read(buffer)
                    if (n < 0) break
                    output.write(buffer, 0, n)
                }
            }
            output.closeEntry()
        }
    }

    suspend fun close() = withContext(Dispatchers.IO + NonCancellable) {
        lock.withLock {
            if (!closed) {
                closed = true
                pageCache.clear(); thumbCache.clear()
                try { pdf?.close() } finally { zip?.close() }
            }
        }
    }

    companion object {
        suspend fun open(file: File, isPdf: Boolean): PageSource {
            var acquired: PageSource? = null
            try {
                return withContext(Dispatchers.IO) {
                    if (isPdf) {
                        val descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                        val renderer = try { PdfRenderer(descriptor) } catch (e: Exception) {
                            descriptor.close(); throw e
                        }
                        try { PageSource(null, renderer, emptyList()).also { acquired = it } }
                        catch (error: Throwable) { renderer.close(); throw error }
                    } else {
                        val archive = ZipFile(file)
                        try {
                            val names = archive.entries().asSequence()
                                .filter { !it.isDirectory }
                                .map { it.name }
                                .filter { it.substringAfterLast('.', "").lowercase() in setOf("jpg", "jpeg", "png", "webp") }
                                .sortedWith(NATURAL)
                                .toList()
                            require(names.isNotEmpty())
                            PageSource(archive, null, names).also { acquired = it }
                        } catch (e: Throwable) { archive.close(); throw e }
                    }
                }
            } catch (error: Throwable) {
                acquired?.close()
                throw error
            }
        }
    }
}

/** Bounded decode, EXIF orientation, and a white background for transparent images. */
fun decodeImage(size: Int, shortSide: Boolean = false, open: () -> InputStream): Bitmap {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    open().use { BitmapFactory.decodeStream(it, null, options) }
    require(options.outWidth > 0 && options.outHeight > 0)
    options.inSampleSize = 1
    val decodeSide = if (shortSide) min(options.outWidth, options.outHeight) else max(options.outWidth, options.outHeight)
    while (decodeSide / options.inSampleSize > size * 2 ||
        options.outWidth.toLong() * options.outHeight / options.inSampleSize / options.inSampleSize > 8L * 1024 * 1024) options.inSampleSize *= 2
    options.inJustDecodeBounds = false
    val decoded = open().use { requireNotNull(BitmapFactory.decodeStream(it, null, options)) }
    val orientation = try {
        open().use { ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL) }
    } catch (_: Exception) { ExifInterface.ORIENTATION_NORMAL }
    val matrix = Matrix().apply {
        when (orientation) {
            2 -> setScale(-1f, 1f)
            3 -> setRotate(180f)
            4 -> setScale(1f, -1f)
            5 -> { setRotate(90f); postScale(-1f, 1f) }
            6 -> setRotate(90f)
            7 -> { setRotate(270f); postScale(-1f, 1f) }
            8 -> setRotate(270f)
        }
    }
    val oriented = if (matrix.isIdentity) decoded else Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
    if (oriented !== decoded) decoded.recycle()
    val side = if (shortSide) min(oriented.width, oriented.height) else max(oriented.width, oriented.height)
    val scale = min(1f, min(size.toFloat() / side, 4000f / max(oriented.width, oriented.height)))
    val result = Bitmap.createBitmap(max(1, (oriented.width * scale).roundToInt()),
        max(1, (oriented.height * scale).roundToInt()), Bitmap.Config.ARGB_8888)
    val canvas = Canvas(result)
    canvas.drawColor(Color.WHITE)
    canvas.scale(result.width.toFloat() / oriented.width, result.height.toFloat() / oriented.height)
    canvas.drawBitmap(oriented, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG))
    oriented.recycle()
    return result
}
