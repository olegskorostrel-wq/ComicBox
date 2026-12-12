package com.comicbox.app.data

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.provider.OpenableColumns
import android.provider.DocumentsContract
import android.util.AtomicFile
import androidx.room.Room
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import kotlin.coroutines.coroutineContext

data class PendingImport(val comic: Comic, val directory: File)

class ComicRepository(private val context: Context) {
    private val database = Room.databaseBuilder(context, ComicDatabase::class.java, "comics.db").build()
    val dao = database.comics()
    private val covers = Mutex()
    private val root = File(context.filesDir, "comics")
    private val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val recovered = worker.async {
        // A new process has no active imports. Only remove our abandoned UUID cache folders.
        File(context.cacheDir, "imports").listFiles()?.filter { isUuid(it.name) }?.forEach { it.deleteRecursively() }
        root.listFiles()?.filter { it.name.startsWith(".deleted-") && isUuid(it.name.removePrefix(".deleted-")) }?.forEach { trash ->
            val id = trash.name.removePrefix(".deleted-")
            val original = File(root, id)
            if (dao.getById(id) == null) trash.deleteRecursively()
            else if (!original.exists()) check(trash.renameTo(original))
        }
        // A crash between moving a chapter and committing Room leaves an unused tail.
        root.listFiles()?.filter { isUuid(it.name) }?.forEach { folder ->
            val candidates = folder.listFiles()?.filter { it.isDirectory && chapterStart(it) != null }.orEmpty()
            if (candidates.isNotEmpty()) {
                val comic = dao.getById(folder.name) ?: return@forEach
                candidates.filter { chapterStart(it)!! >= comic.originalCount && File(it, "chapter.json").isFile }
                    .forEach { it.deleteRecursively() }
            }
        }
    }
    val comics = flow { recovered.await(); emitAll(dao.observeAll()) }
    private fun isUuid(value: String) = runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false)
    fun cleanup(pages: BookPages?, pending: PendingImport?) {
        worker.launch {
            runCatching { pages?.close() }
            runCatching { pending?.let { discard(it) } }
        }
    }
    fun directory(comic: Comic) = File(root, comic.id)
    fun book(comic: Comic) = File(directory(comic), comic.fileName)
    suspend fun openBook(comic: Comic) = BookPages.open(book(comic), comic.isPdf, comic.originalCount)
    fun cover(comic: Comic) = File(directory(comic), "thumb.jpg")

    suspend fun progress(id: String, position: Int, expectedPages: List<Int>) {
        recovered.await()
        covers.withLock {
            val current = dao.getById(id) ?: return@withLock
            // A late reader callback must not overwrite progress after pages were edited.
            if (current.pageMap == expectedPages && position in current.pageMap.indices) {
                dao.updateProgress(id, position, System.currentTimeMillis())
            }
        }
    }

    suspend fun rename(comic: Comic, title: String) = withContext(Dispatchers.IO) {
        val trimmed = title.trim()
        require(trimmed.isNotBlank() && trimmed.length <= 150)
        check(dao.rename(comic.id, trimmed) == 1)
    }

    suspend fun delete(comic: Comic) = withContext(Dispatchers.IO) {
        recovered.await()
        covers.withLock {
            // Only our private UUID directory is moved/deleted; the SAF original is untouched.
            val source = directory(comic)
            check(source.canonicalFile.parentFile == root.canonicalFile)
            val trash = File(root, ".deleted-${comic.id}")
            withContext(NonCancellable) {
                val moved = source.exists()
                if (moved) check(source.renameTo(trash))
                try { dao.delete(comic.id) }
                catch (e: Exception) {
                    if (moved && !trash.renameTo(source)) e.addSuppressed(IllegalStateException("Restore failed"))
                    throw e
                }
                check(!trash.exists() || trash.deleteRecursively())
            }
        }
    }

    suspend fun prepare(uri: Uri): PendingImport = prepareImport { raw ->
        val resolver = context.contentResolver
        val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: uri.lastPathSegment.orEmpty()
        requireNotNull(resolver.openInputStream(uri)).use { input ->
            raw.outputStream().use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    coroutineContext.ensureActive()
                    val read = input.read(buffer)
                    if (read < 0) break
                    output.write(buffer, 0, read)
                }
            }
        }
        name.substringBeforeLast('.').ifBlank { name }
    }

    // Both sources write directly to the same private staging file. No duplicate copy.
    internal suspend fun prepareImport(write: suspend (File) -> String): PendingImport {
        var acquiredDirectory: File? = null
        try {
            return withContext(Dispatchers.IO) {
                recovered.await()
                val pending = File(context.cacheDir, "imports/${UUID.randomUUID()}")
                acquiredDirectory = pending
                check(pending.mkdirs())
                val raw = File(pending, "source")
                val title = write(raw)
                val signature = ByteArray(5)
                raw.inputStream().use { it.read(signature) }
                val isPdf = signature.contentEquals("%PDF-".toByteArray(Charsets.US_ASCII))
                val fileName = if (isPdf) "book.pdf" else "book.zip"
                val file = File(pending, fileName)
                check(raw.renameTo(file))
                val pages = BookPages.open(file, isPdf)
                try {
                    require(pages.count > 0)
                    pages.image(0, 200)
                    PendingImport(Comic(UUID.randomUUID().toString(), title,
                        fileName, isPdf, pages.count, (0 until pages.count).toList()), pending)
                } finally { pages.close() }
            }
        } catch (error: Throwable) {
            withContext(Dispatchers.IO + NonCancellable) { acquiredDirectory?.deleteRecursively() }
            throw error
        }
    }

    suspend fun discard(pending: PendingImport) = withContext(Dispatchers.IO) { pending.directory.deleteRecursively(); Unit }

    suspend fun append(id: String, pending: PendingImport, selected: List<Int>) = withContext(Dispatchers.IO) {
        recovered.await()
        val extra = pending.comic
        require(selected.isNotEmpty() && selected == selected.distinct().sorted() &&
            selected.all { it in 0 until extra.originalCount })
        val source = BookPages.open(File(pending.directory, extra.fileName), extra.isPdf)
        try {
            check(source.count == extra.originalCount)
            source.image(selected.first(), 200)
        } finally { source.close() }
        val metadata = org.json.JSONObject().put("title", extra.title.take(150))
            .put("count", extra.originalCount).put("pdf", extra.isPdf)
        File(pending.directory, "chapter.json").writeText(metadata.toString())
        covers.withLock {
            val current = checkNotNull(dao.getById(id))
            val start = current.originalCount
            val total = Math.addExact(start, extra.originalCount)
            val pages = current.pageMap + selected.map { start + it }
            val destination = File(directory(current), "chapter-$start")
            check(!destination.exists() && book(current).isFile)
            coroutineContext.ensureActive()
            withContext(NonCancellable) {
                check(pending.directory.renameTo(destination))
                try { check(dao.appendPages(id, start, total, pages) == 1) }
                catch (error: Throwable) {
                    if (!destination.renameTo(pending.directory)) error.addSuppressed(IllegalStateException("Chapter rollback failed"))
                    throw error
                }
            }
        }
    }

    suspend fun commit(pending: PendingImport, pageMap: List<Int>): Comic = withContext(Dispatchers.IO) {
        require(pageMap.isNotEmpty() && pageMap.all { it in 0 until pending.comic.originalCount })
        val comic = pending.comic.copy(pageMap = pageMap, coverVersion = System.currentTimeMillis())
        val pages = BookPages.open(File(pending.directory, comic.fileName), comic.isPdf)
        try {
            val bitmap = pages.image(pageMap.first(), 1000)
            writeCover(File(pending.directory, "thumb.jpg"), bitmap)
        } finally { pages.close() }
        File(pending.directory, ".nomedia").createNewFile()
        root.mkdirs()
        val destination = directory(comic)
        // Keep file move and Room commit together even if the screen is leaving.
        withContext(NonCancellable) {
            check(pending.directory.renameTo(destination))
            try { dao.upsert(comic) } catch (e: Throwable) { destination.deleteRecursively(); throw e }
        }
        comic
    }

    suspend fun galleryCover(comic: Comic, uri: Uri) = withContext(Dispatchers.IO) {
        val bitmap = decodeImage(1000) { requireNotNull(context.contentResolver.openInputStream(uri)) }
        try { replaceCover(comic, bitmap, true) } finally { bitmap.recycle() }
    }

    suspend fun pageCover(comic: Comic, index: Int, custom: Boolean = true) {
        val pages = openBook(comic)
        try {
            val bitmap = pages.image(index, 1000)
            replaceCover(comic, bitmap, custom)
        } finally { pages.close() }
    }

    private suspend fun replaceCover(comic: Comic, bitmap: Bitmap, custom: Boolean) = withContext(Dispatchers.IO) {
        covers.withLock {
            checkNotNull(dao.getById(comic.id))
            // Notify Coil only after the new image is committed to disk.
            withContext(NonCancellable) {
                val file = cover(comic)
                val previous = file.readBytes()
                writeCover(file, bitmap)
                try {
                    dao.updateCover(comic.id, custom, maxOf(System.currentTimeMillis(), comic.coverVersion + 1))
                } catch (e: Exception) {
                    val atomic = AtomicFile(file)
                    val output = atomic.startWrite()
                    try { output.write(previous); atomic.finishWrite(output) }
                    catch (restore: Exception) { atomic.failWrite(output); e.addSuppressed(restore) }
                    throw e
                }
            }
        }
    }

    suspend fun updatePages(comic: Comic, pageMap: List<Int>) = withContext(Dispatchers.IO) {
        covers.withLock {
            val current = checkNotNull(dao.getById(comic.id))
            require(pageMap.isNotEmpty() && pageMap == pageMap.distinct().sorted() && pageMap.all { it in 0 until current.originalCount })
            val original = current.pageMap[current.lastPos.coerceIn(current.pageMap.indices)]
            val position = pageMap.indexOf(original).takeIf { it >= 0 }
                ?: pageMap.indexOfFirst { it > original }.takeIf { it >= 0 } ?: pageMap.lastIndex
            val changeCover = !current.customCover && pageMap.first() != current.pageMap.first()
            val previous = if (changeCover) cover(current).readBytes() else null
            val pages = if (changeCover) openBook(current) else null
            val bitmap = try { pages?.image(pageMap.first(), 1000) } finally { pages?.close() }
            try {
                withContext(NonCancellable) {
                    if (bitmap != null) writeCover(cover(current), bitmap)
                    try {
                        val version = if (changeCover) maxOf(System.currentTimeMillis(), current.coverVersion + 1) else current.coverVersion
                        check(dao.updatePages(current.id, pageMap, position, version) == 1)
                    } catch (e: Exception) {
                        if (previous != null) {
                            val atomic = AtomicFile(cover(current)); val output = atomic.startWrite()
                            try { output.write(previous); atomic.finishWrite(output) }
                            catch (restore: Exception) { atomic.failWrite(output); e.addSuppressed(restore) }
                        }
                        throw e
                    }
                }
            } finally { bitmap?.recycle() }
        }
    }

    suspend fun export(comic: Comic, uri: Uri) = withContext(Dispatchers.IO) {
        var temporary: File? = null
        try {
            val staged = File.createTempFile("comic-export-", ".cbz", context.cacheDir).also { temporary = it }
            val pages = openBook(comic)
            try { pages.export(comic.pageMap, staged) } finally { pages.close() }
            requireNotNull(context.contentResolver.openOutputStream(uri, "wt")).use { output ->
                staged.inputStream().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        coroutineContext.ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                    }
                }
            }
        } catch (error: Exception) {
            runCatching { DocumentsContract.deleteDocument(context.contentResolver, uri) }
            throw error
        } finally { temporary?.delete() }
    }

    private fun writeCover(file: File, bitmap: Bitmap) {
        val atomic = AtomicFile(file)
        val output = atomic.startWrite()
        try {
            check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, output))
            atomic.finishWrite(output)
        } catch (e: Throwable) { atomic.failWrite(output); throw e }
    }
}
