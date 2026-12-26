package com.comicbox.app

import android.app.Application
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.comicbox.app.data.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

enum class BookMode { TRIM, READER, COVER, EDIT_PAGES }
data class AppendTarget(val id: String, val title: String)
data class BookSession(val comic: Comic, val pages: BookPages, val mode: BookMode, val target: AppendTarget? = null) {
    // Keep potentially large drafts in the ViewModel across rotations, outside the saved state Bundle.
    internal val draft by lazy { PageDraft(comic.pageMap, pages.count) }
}

class ComicViewModel(application: Application) : AndroidViewModel(application) {
    private val progressWrites = Mutex()
    private var lastReaderPages: Pair<String, List<Int>>? = null
    val repository = (application as App).repository
    val comics = repository.comics.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    private val readingSettings = ReadingSettings(application)
    var sort by mutableStateOf(readingSettings.sort())
        private set
    var rememberPage by mutableStateOf(readingSettings.global())
        private set
    var progressOverrides by mutableStateOf(readingSettings.overrides())
        private set
    fun changeSort(value: LibrarySort) { sort = value; readingSettings.setSort(value) }
    fun changeRememberPage(value: Boolean) { rememberPage = value; readingSettings.setGlobal(value) }
    fun setBookProgress(id: String, value: ProgressMode) {
        readingSettings.setBook(id, value)
        progressOverrides = if (value == ProgressMode.DEFAULT) progressOverrides - id else progressOverrides + (id to value)
    }
    fun tracksProgress(id: String): Boolean = when (progressOverrides[id] ?: ProgressMode.DEFAULT) {
        ProgressMode.DEFAULT -> rememberPage
        ProgressMode.ON -> true
        ProgressMode.OFF -> false
    }
    var session by mutableStateOf<BookSession?>(null)
        private set
    var busy by mutableStateOf(false)
        private set
    var photos by mutableStateOf<List<SelectedPhoto>>(emptyList())
        private set
    var photoProgress by mutableStateOf<Int?>(null)
        private set
    fun addPhotos(uris: List<Uri>) = operation(R.string.photos_add_failed) {
        val known = photos.mapTo(HashSet()) { it.uri }
        photos = photos + PhotoZip.describe(getApplication(), uris.distinct().filterNot { it in known })
    }
    fun removePhoto(id: String) { if (!busy) photos = photos.filterNot { it.id == id } }
    fun movePhoto(id: String, offset: Int) {
        if (busy) return
        val from = photos.indexOfFirst { it.id == id }
        val to = from + offset
        if (from < 0 || to !in photos.indices) return
        photos = photos.toMutableList().apply { add(to, removeAt(from)) }
    }
    fun clearPhotos() { if (!busy) photos = emptyList() }
    fun exportPhotos(uri: Uri) = operation(R.string.photos_zip_failed) {
        val selection = photos
        photoProgress = 0
        try {
            PhotoZip.write(getApplication(), selection, uri) { done ->
                withContext(kotlinx.coroutines.Dispatchers.Main) { photoProgress = done }
            }
            messages.send(R.string.photos_zip_saved)
        } finally { photoProgress = null }
    }
    private var pending: PendingImport? = null
    private val queue = ArrayDeque<Uri>()
    private val messages = Channel<Int>(Channel.BUFFERED)
    val events = messages.receiveAsFlow()

    // Keep potentially signed URLs in memory only, including during rotation.
    var linkText by mutableStateOf<String?>(null)
        private set
    var appendTarget by mutableStateOf<AppendTarget?>(null)
        private set
    fun addChapter(comic: Comic) {
        if (busy || session != null) return
        appendTarget = AppendTarget(comic.id, comic.title)
        editLink("")
    }
    var chapterAddress by mutableStateOf<String?>(null)
        private set
    fun openWebsite() {
        val url = linkText?.bookUrl()
        if (url == null) linkError = R.string.link_invalid
        else chapterAddress = linkText?.trim()?.readerAddress()
    }
    fun closeWebsite() { chapterAddress = null }
    var linkError by mutableStateOf<Int?>(null)
        private set
    var transfer by mutableStateOf<Transfer?>(null)
        private set
    var choices by mutableStateOf(emptyList<LinkChoice>())
        private set
    private var selection: CompletableDeferred<LinkChoice>? = null
    private var download: Job? = null

    fun editLink(value: String?) {
        if (busy) return
        if (value == null) appendTarget = null
        linkText = value?.take(8193)
        linkError = null
    }

    fun cancelLink() {
        if (busy) download?.cancel() else editLink(null)
    }

    fun chooseLink(choice: LinkChoice) { selection?.complete(choice) }

    fun importLink(chapter: Chapter? = null) {
        val url = linkText ?: return
        prepareSelection(R.string.link_network) { ready ->
            repository.prepareImport { file ->
                val downloader = ComicDownload(file) { status ->
                    withContext(Dispatchers.Main) { transfer = status }
                }
                val title = if (chapter != null) downloader.chapter(chapter) else downloader.download(url) { options ->
                    withContext(Dispatchers.Main) {
                        val answer = CompletableDeferred<LinkChoice>()
                        selection = answer
                        choices = options
                        try { answer.await() }
                        finally { choices = emptyList(); selection = null }
                    }
                }
                ready()
                title
            }
        }
    }

    fun addChapterFile(uri: Uri) {
        if (appendTarget != null) prepareSelection(R.string.import_failed) { repository.prepare(uri) }
    }

    fun addChapterPhotos(uris: List<Uri>) {
        if (appendTarget == null || uris.isEmpty()) return
        prepareSelection(R.string.photos_add_failed) {
            val context = getApplication<Application>()
            repository.prepareImport { file ->
                val images = PhotoZip.describe(context, uris).mapIndexed { index, photo ->
                    val extension = when (context.contentResolver.getType(photo.uri)) {
                        "image/jpeg" -> "jpg"
                        "image/webp" -> "webp"
                        "image/png" -> "png"
                        else -> (if ('.' in photo.name) photo.name else photo.uri.lastPathSegment.orEmpty())
                            .substringAfterLast('.', "").lowercase()
                    }
                    require(extension in setOf("jpg", "jpeg", "webp", "png"))
                    photo.copy(name = "${index + 1}.$extension")
                }
                PhotoZip.writeTo(context, images, file.outputStream()) { done ->
                    withContext(Dispatchers.Main) { transfer = Transfer(page = done, pages = images.size) }
                }
                context.getString(R.string.chapter_photos)
            }
        }
    }

    private fun prepareSelection(initialError: Int, prepare: suspend (() -> Unit) -> PendingImport) {
        if (busy || session != null) return
        closeWebsite()
        busy = true
        linkError = null
        transfer = Transfer()
        download = viewModelScope.launch {
            var prepared: PendingImport? = null
            var failure = initialError
            try {
                prepared = prepare { failure = R.string.import_failed }
                showImport(prepared, appendTarget)
                prepared = null
                linkText = null
            } catch (error: CancellationException) {
                linkText = null
                throw error
            } catch (error: Exception) {
                if (!isActive) linkText = null
                else linkError = (error as? DownloadFailure)?.messageId ?: failure
            } finally {
                withContext(NonCancellable) { prepared?.let { repository.discard(it) } }
                if (linkText == null) appendTarget = null
                transfer = null
                busy = false
            }
        }
    }

    private suspend fun showImport(prepared: PendingImport, target: AppendTarget? = null) {
        val pages = BookPages.open(File(prepared.directory, prepared.comic.fileName), prepared.comic.isPdf)
        pending = prepared
        session = BookSession(prepared.comic, pages, BookMode.TRIM, target)
    }

    private fun operation(failure: Int, block: suspend () -> Unit) {
        if (busy) return
        busy = true
        viewModelScope.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { messages.send(failure) }
            finally { busy = false }
        }
    }
    fun importBooks(uris: List<Uri>) = operation(R.string.import_failed) {
        queue.addAll(uris)
        prepareNext()
    }
    private suspend fun prepareNext() {
        var failed = false
        while (queue.isNotEmpty()) {
            val uri = queue.removeFirst()
            var prepared: PendingImport? = null
            try {
                prepared = repository.prepare(uri)
                showImport(prepared)
                if (failed) messages.trySend(R.string.import_failed)
                return
            } catch (e: CancellationException) {
                withContext(NonCancellable) { prepared?.let { repository.discard(it) } }
                throw e
            } catch (_: Exception) {
                prepared?.let { repository.discard(it) }
                failed = true
            }
        }
        if (failed) messages.trySend(R.string.import_failed)
    }
    fun saveImport(map: List<Int>) = operation(R.string.import_failed) {
        val current = pending ?: return@operation
        if (map.isEmpty()) return@operation
        val target = session?.target
        if (target == null) repository.commit(current, map)
        else repository.append(target.id, current, map)
        session?.pages?.close()
        session = null
        pending = null
        messages.send(if (target == null) R.string.import_saved else R.string.chapter_added)
        prepareNext()
    }
    fun open(comic: Comic, mode: BookMode) = operation(R.string.open_failed) {
        val pages = repository.openBook(comic)
        var transferred = false
        try {
            if (mode == BookMode.READER) repository.dao.updateOpened(comic.id, System.currentTimeMillis())
            val opened = if (mode == BookMode.READER && !tracksProgress(comic.id)) comic.copy(lastPos = 0) else comic
            session = BookSession(opened, pages, mode)
            if (mode == BookMode.READER) lastReaderPages = comic.id to comic.pageMap
            transferred = true
        } finally { if (!transferred) pages.close() }
    }
    fun back() = operation(R.string.open_failed) {
        session?.pages?.close()
        session = null
        pending?.let { repository.discard(it) }
        pending = null
        prepareNext()
    }
    fun galleryCover(id: String, uri: Uri) = operation(R.string.cover_failed) {
        val comic = checkNotNull(repository.dao.getById(id))
        repository.galleryCover(comic, uri)
        messages.send(R.string.cover_saved)
    }
    fun selectedCover(page: Int) = operation(R.string.cover_failed) {
        val current = session ?: return@operation
        repository.pageCover(current.comic, page)
        current.pages.close()
        session = null
        messages.send(R.string.cover_saved)
    }
    fun resetCover(comic: Comic) = operation(R.string.cover_failed) {
        repository.pageCover(comic, comic.pageMap.first(), false)
        messages.send(R.string.cover_saved)
    }
    fun rename(comic: Comic, title: String) = operation(R.string.rename_failed) {
        repository.rename(comic, title)
        messages.send(R.string.rename_saved)
    }
    fun delete(comic: Comic) = operation(R.string.delete_failed) {
        repository.delete(comic)
        readingSettings.setTranslation(comic.id, null)
        setBookProgress(comic.id, ProgressMode.DEFAULT)
        messages.send(R.string.book_deleted)
    }
    fun savePages(map: List<Int>) = operation(R.string.pages_failed) {
        val current = session ?: return@operation
        repository.updatePages(current.comic, map)
        current.pages.close()
        session = null
        messages.send(R.string.pages_saved)
    }
    fun export(id: String, uri: Uri) = operation(R.string.export_failed) {
        repository.export(checkNotNull(repository.dao.getById(id)), uri)
        messages.send(R.string.export_saved)
    }
    fun progress(id: String, position: Int) {
        val pages = lastReaderPages?.takeIf { it.first == id }?.second ?: return
        viewModelScope.launch {
            try {
                progressWrites.withLock {
                    if (tracksProgress(id)) repository.progress(id, position, pages)
                }
            } catch (error: CancellationException) { throw error }
            catch (_: Exception) { messages.trySend(R.string.progress_failed) }
        }
    }
    override fun onCleared() {
        repository.cleanup(session?.pages, pending)
        super.onCleared()
    }
}
