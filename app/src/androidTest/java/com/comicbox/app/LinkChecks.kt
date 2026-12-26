package com.comicbox.app

import android.app.Activity
import android.app.Instrumentation
import android.graphics.Bitmap
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Bundle
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import com.comicbox.app.ui.library.configureReader
import com.comicbox.app.data.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.ResponseBody.Companion.asResponseBody
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** Run with adb shell am instrument -w com.comicbox.app.test/com.comicbox.app.LinkChecks */
class LinkChecks : Instrumentation() {
    private var translation: String? = null
    override fun onCreate(arguments: Bundle?) {
        translation = arguments?.getString("translation")
        start()
    }

    override fun onStart() {
        val result = Bundle()
        val status = try {
            val mode = translation
            runBlocking {
                if (mode == null) withTimeout(60000) { checks(result) }
                else withTimeout(300000) { translationChecks(targetContext, mode, result) }
            }
            Activity.RESULT_OK
        } catch (e: Throwable) {
            result.putString("failure", e.stackTraceToString())
            Activity.RESULT_CANCELED
        }
        finish(status, result)
    }

    private suspend fun checks(result: Bundle) {
        val repo = (targetContext.applicationContext as App).repository
        val image = ByteArrayOutputStream().apply {
            Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, this)
        }.toByteArray()
        val book = ByteArrayOutputStream().also { out ->
            ZipOutputStream(out).use { zip ->
                zip.putNextEntry(ZipEntry("page.png"))
                zip.write(image)
            }
        }.toByteArray()
        val html = """
            <script>var hidden = '<img src="hidden.png">'</script>
            <a href="/book.cbz?key=1&amp;n=2">Download</a>
            <img data-src="2.png" src="placeholder.png"><img src='1.png'><img src="2.png">
        """.trimIndent()
        val requests = mutableListOf<String>()
        val fake = OkHttpClient.Builder().followRedirects(false).addInterceptor { chain ->
            val request = chain.request()
            val path = request.url.encodedPath
            requests += path
            val response = Response.Builder().protocol(Protocol.HTTP_1_1).request(request).message("fixture").code(200)
            val bytes = when (path) {
                "/start" -> { response.code(302).header("Location", "/book.cbz"); byteArrayOf() }
                "/downgrade" -> { response.code(302).header("Location", "http://example.org/"); byteArrayOf() }
                "/book.cbz" -> { response.header("Content-Disposition", "attachment; filename*=UTF-8''Test%20Book.cbz"); book }
                "/gallery" -> html.toByteArray()
                "/1.png", "/2.png" -> image
                "/large" -> book
                "/broken" -> book.copyOf(20)
                else -> "<html>Empty</html>".toByteArray()
            }
            val body = if (path == "/large") okio.Buffer().write(bytes).asResponseBody(contentLength = 2000000000L)
                else bytes.toResponseBody()
            response.body(body).build()
        }.build()
        suspend fun load(path: String, choose: suspend (List<LinkChoice>) -> LinkChoice = { error("unexpected HTML") }) =
            repo.prepareImport { file ->
                ComicDownload(file, fake) {}.download("https://example.org/$path", choose)
            }
        check(listOf("http://x.org", "https://a:b@x.org/", "file:///test").all { it.bookUrl() == null })
        result.putBoolean("reject_invalid", true)
        val alias = "https://1.readmanga.club/demo/vol1/1?mtr=true#page"
        check(alias.readerAddress() == "https://readmanga.me/demo/vol1/1?mtr=true#page")
        for (unchanged in listOf(alias.readerAddress(), alias.replace(".club", ".club.example"),
            alias.replace("mtr=true", "private=1"), alias.replace("vol1/1", "profile"),
            alias.replace("club/", "club:8443/"), alias.replace("#page", "#private"))) {
            check(unchanged.readerAddress() == unchanged)
        }
        result.putBoolean("chapter_alias_scope", true)
        val direct = load("start")
        try {
            check(direct.comic.title == "Test Book" && direct.comic.originalCount == 1)
            check(File(direct.directory, direct.comic.fileName).readBytes().contentEquals(book))
        } finally { repo.discard(direct) }
        result.putBoolean("redirect_cbz_exact_bytes", true)
        requests.clear()
        val gallery = load("gallery") { choices ->
            check(requests == listOf("/gallery"))
            check(choices.first().urls.single().query == "key=1&n=2")
            choices.single { it.gallery }
        }
        try {
            check(requests == listOf("/gallery", "/2.png", "/1.png"))
            ZipFile(File(gallery.directory, gallery.comic.fileName)).use { zip ->
                check(zip.entries().asSequence().map { it.name }.toList() == listOf("001.png", "002.png"))
                check(zip.getInputStream(zip.getEntry("002.png")).use { it.readBytes().contentEquals(image) })
            }
        } finally { repo.discard(gallery) }
        result.putBoolean("confirm_gallery_order_bytes", true)
        val directory = File(targetContext.cacheDir, "imports")
        val before = directory.list().orEmpty().toSet()
        for (path in listOf("downgrade", "broken", "empty", "large")) {
            val error = runCatching { load(path) }.exceptionOrNull()
            check(error != null && error !is CancellationException)
            if (path == "large") check((error as DownloadFailure).messageId == R.string.link_large)
            check(directory.list().orEmpty().toSet() == before)
            result.putBoolean("reject_$path", true)
        }
        coroutineScope {
            val ready = CompletableDeferred<Unit>()
            val job = launch { load("gallery") { ready.complete(Unit); awaitCancellation() } }
            ready.await()
            job.cancelAndJoin()
            check(directory.list().orEmpty().toSet() == before)
        }
        result.putBoolean("cancel_cleanup", true)
        coroutineScope {
            val writing = CompletableDeferred<Unit>()
            val job = launch {
                repo.prepareImport { file ->
                    ComicDownload(file, fake) { writing.complete(Unit); awaitCancellation() }
                        .download("https://example.org/book.cbz") { error("unexpected HTML") }
                }
            }
            writing.await()
            job.cancelAndJoin()
            check(directory.list().orEmpty().toSet() == before)
        }
        result.putBoolean("cancel_during_copy", true)
        val chapter = readerChecks(result)
        val saved = repo.prepareImport { file -> ComicDownload(file, fake) {}.chapter(chapter) }
        try {
            check(saved.comic.originalCount == 2 && saved.comic.title == "Chapter")
            check(requests.takeLast(2) == listOf("/2.png", "/1.png"))
            appendChecks(repo, saved, image, result)
        } finally { repo.discard(saved) }
        result.putBoolean("chapter_to_import", true)
    }

    private suspend fun appendChecks(repo: ComicRepository, linked: PendingImport, png: ByteArray, result: Bundle) {
        val ids = repo.comics.first().map { it.id }.toSet()
        val original = repo.prepareImport { file ->
            ZipOutputStream(file.outputStream()).use { zip ->
                for (i in 1..3) {
                    zip.putNextEntry(ZipEntry("$i.png"))
                    zip.write(png)
                }
            }
            "Fixture"
        }
        val comic = repo.commit(original, listOf(0, 2))
        suspend fun current() = checkNotNull(repo.dao.getById(comic.id))
        val photo = File.createTempFile("photo", ".png", targetContext.cacheDir)
        val pdf = File.createTempFile("test", ".pdf", targetContext.cacheDir)
        val output = File.createTempFile("result", ".cbz", targetContext.cacheDir)
        try {
            repo.progress(comic.id, 1, comic.pageMap)
            repo.pageCover(comic, 2)
            val before = current()
            val cover = repo.cover(comic).readBytes()
            val source = repo.book(comic).readBytes()
            check(runCatching { repo.append(comic.id, linked, emptyList()) }.isFailure)
            check(current() == before)
            repo.append(comic.id, linked, listOf(1))
            repo.progress(comic.id, 0, comic.pageMap)
            check(current() == before.copy(originalCount = 5, pageMap = listOf(0, 2, 4)))
            check(repo.book(comic).readBytes().contentEquals(source))
            check(repo.cover(comic).readBytes().contentEquals(cover))
            result.putBoolean("append_web_preserves_book", true)
            repo.updatePages(current(), listOf(0, 2, 3, 4))
            photo.writeBytes(png)
            val doc = PdfDocument()
            try {
                doc.finishPage(doc.startPage(PdfDocument.PageInfo.Builder(40, 60, 1).create()))
                pdf.outputStream().use { doc.writeTo(it) }
            } finally { doc.close() }
            val model = withContext(Dispatchers.Main) { ComicViewModel(targetContext.applicationContext as App) }
            suspend fun preview(file: File, cancel: Boolean = false) = withContext(Dispatchers.Main) {
                model.addChapter(current())
                if (file == pdf) model.addChapterFile(Uri.fromFile(file))
                else model.addChapterPhotos(listOf(Uri.fromFile(file)))
                while (model.busy) delay(20)
                check(model.session?.target?.id == comic.id) { "Preview error: ${model.linkError}" }
                if (cancel) model.back() else model.saveImport(checkNotNull(model.session).comic.pageMap)
                while (model.busy) delay(20)
                check(model.session == null && model.appendTarget == null)
            }
            val edited = current()
            preview(photo, cancel = true)
            check(current() == edited)
            result.putBoolean("cancel_chapter_preview", true)
            preview(photo)
            preview(pdf)
            val final = current()
            check(final == before.copy(originalCount = 7, pageMap = listOf(0, 2, 3, 4, 5, 6)))
            check(repo.comics.first().map { it.id }.toSet() == ids + comic.id)
            result.putBoolean("append_photos_pdf_one_book", true)
            val pages = repo.openBook(final)
            try {
                check(pages.parts.map { it.start } == listOf(0, 3, 5, 6))
                for (i in listOf(4, 6, 0, 5)) pages.image(i, 100).recycle()
                pages.export(final.pageMap, output)
            } finally { pages.close() }
            ZipFile(output).use { zip ->
                val entries = zip.entries().asSequence().toList()
                check(entries.map { it.name } == (1..5).map { "00$it.png" } + "006.jpg")
                check(entries.all { it.method == ZipEntry.DEFLATED })
                for (entry in entries.dropLast(1)) {
                    check(zip.getInputStream(entry).use { it.readBytes().contentEquals(png) })
                }
                check(zip.getInputStream(entries.last()).use { it.read() == 255 && it.read() == 216 })
            }
            result.putBoolean("read_export_mixed_chapters", true)
            reorderChecks(repo, final, output, result)
        } finally {
            photo.delete()
            pdf.delete()
            output.delete()
            withContext(NonCancellable) { repo.delete(comic) }
        }
    }

    private suspend fun reorderChecks(repo: ComicRepository, comic: Comic, output: File, result: Bundle) {
        val draft = PageDraft(comic.pageMap, comic.originalCount)
        draft.move(5, 4)
        check(draft.order == listOf(0, 2, 3, 4, 6, 5))
        draft.hide(4)
        draft.restore(6)
        check(draft.order[4] == 6)
        repeat(3) { draft.undo() }
        check(!draft.changed && draft.hidden == listOf(1))
        draft.restore(1)
        check(draft.order == (0..6).toList())
        draft.undo()
        draft.move(5, 0)
        draft.move(3, 1)
        check(draft.order == listOf(6, 3, 0, 2, 4, 5))
        result.putBoolean("reorder_hide_restore_undo", true)

        val cover = repo.cover(comic).readBytes()
        for (invalid in listOf(listOf(0, 0), emptyList(), listOf(7), listOf(-1))) {
            check(runCatching { repo.updatePages(comic, invalid) }.isFailure)
        }
        check(repo.dao.getById(comic.id) == comic)
        repo.updatePages(comic, draft.order)
        repo.progress(comic.id, 0, comic.pageMap)
        val saved = checkNotNull(repo.dao.getById(comic.id))
        check(saved == comic.copy(pageMap = draft.order, lastPos = 3))
        check(repo.cover(comic).readBytes().contentEquals(cover))
        val reopened = PageDraft(saved.pageMap, saved.originalCount)
        check(reopened.order == draft.order && reopened.hidden == listOf(1))
        result.putBoolean("reorder_saved_progress_cover", true)
        val pages = repo.openBook(saved)
        try {
            val positions = pages.parts.positions(saved.pageMap)
            check(positions.map { it.first } == listOf(2, 1, 5, 0))
            check(positions[1] == ChapterPosition(1, 4, 2))
            pages.export(saved.pageMap, output)
            ZipFile(output).use { zip ->
                check(zip.entries().asSequence().map { it.name }.toList() == listOf("001.jpg") + (2..6).map { "00$it.png" })
            }
        } finally { pages.close() }
        result.putBoolean("reorder_chapters_and_export", true)
        reopened.hide(3)
        repo.updatePages(saved, reopened.order)
        val afterHide = checkNotNull(repo.dao.getById(comic.id))
        check(afterHide.pageMap[afterHide.lastPos] == 4)
        result.putBoolean("reorder_reading_fallback", true)
        val extra = repo.prepare(Uri.fromFile(repo.book(comic)))
        try {
            repo.append(comic.id, extra, listOf(2, 0, 1))
            val appended = checkNotNull(repo.dao.getById(comic.id))
            check(appended.pageMap == afterHide.pageMap + listOf(9, 7, 8))
            check(appended.lastPos == afterHide.lastPos)
        } finally { repo.discard(extra) }
        val pending = repo.prepare(Uri.fromFile(repo.book(comic)))
        val imported = repo.commit(pending, listOf(2, 0, 1))
        try {
            check(repo.dao.getById(imported.id)?.pageMap == listOf(2, 0, 1))
            repo.updatePages(imported, listOf(0, 2, 1))
            val swapped = checkNotNull(repo.dao.getById(imported.id))
            check(swapped.lastPos == 1 && swapped.coverVersion > imported.coverVersion)
        } finally { repo.delete(imported) }
        result.putBoolean("reorder_import_append_auto_cover", true)
    }

    private suspend fun readerChecks(result: Bundle): Chapter = withContext(Dispatchers.Main) {
        val view = WebView(targetContext)
        try {
            view.configureReader()
            view.settings.blockNetworkImage = true
            view.layout(0, 0, 480, 800)
            view.webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
                    val html = when (request.url.path) {
                        "/demo/vol1/1" -> """
                            <title>Chapter</title><script>
                            const rm_h = { readerInit: function () {} };
                            rm_h.readerInit({chapterInfo: true, pages:[
                               ['','//img.example.org','/2.png',400,800],
                               ['//img.example.org','','/1.png',400,800]
                            ]});
                            </script><img src="/logo.png">
                        """
                        "/demo/vol2/1" -> """
                            <script type="application/json">
                            rm_h.readerInit(chapterInfo, [['https://rm.one-way.work/','',"auto/nn001.png_res.jpg?reader=1",1114,1600,''],
                            ['https://cdn.example.org/','',"auto/nn002.jpg?keep=2",975,1400,'']]);
                            </script>
                        """
                        "/scroll" -> """
                            <header><img src="/ad.png" width=400 height=300></header>
                            <div id="reader"><img data-src="/a?id=2"><img data-src="/a?id=2"></div>
                            <script>setTimeout(function() {
                              document.getElementById('reader').innerHTML += '<img data-src="https://cdn.example.org/b.jpg">';
                            },500)</script>
                        """
                        "/lazy" -> """
                            <!doctype html><div id="reader" style="height:300px;overflow:auto">
                              <div style="height:900px"><img data-src="/a.jpg"></div>
                            </div>
                            <script>
                              const reader = document.getElementById("reader");
                              reader.onscroll = function() {
                                if (reader.scrollTop > 400) {
                                  reader.onscroll = null;
                                  reader.firstElementChild.innerHTML += '<img data-src="/b.jpg">';
                                }
                              };
                            </script>
                        """
                        "/first" -> """<div id="comic"><img data-src="1.png"></div><a href="/second" rel="next">Next</a>"""
                        "/second" -> """<div id="comic"><img data-src="2.png"></div><a href="/first" rel="next">Next</a>"""
                        else -> ""
                    }
                    return WebResourceResponse("text/html", "utf-8", html.byteInputStream())
                }
            }
            suspend fun loadPage(url: String): Chapter {
                view.loadUrl(url)
                withTimeout(6000) {
                    do { delay(100) } while (view.progress < 100 || view.url != url)
                }
                return view.collectChapter(true) {}
            }
            val indexed = loadPage("https://1.readmanga.example/demo/vol1/1?mtr=true#page")
            check(indexed.images.map { it.toString() } == listOf("https://img.example.org/2.png", "https://img.example.org/1.png"))
            check(indexed.origin == "https://1.readmanga.example/")
            result.putBoolean("reader_index_in_order", true)
            val cdn = loadPage("https://1.readmanga.club/demo/vol2/1?mtr=true#page".readerAddress())
            check(cdn.origin == "https://readmanga.me/")
            check(cdn.images.map { it.toString() } == listOf(
                "https://rm.one-way.work/auto/nn001.png_res.jpg", "https://cdn.example.org/auto/nn002.jpg?keep=2"))
            result.putBoolean("chapter_cdn_query_scope", true)
            val dynamic = loadPage("https://example.org/scroll")
            check(dynamic.images.map { it.toString() } == listOf("https://example.org/a?id=2", "https://cdn.example.org/b.jpg"))
            result.putBoolean("dynamic_images_and_deduplication", true)
            val lazy = loadPage("https://example.org/lazy")
            check(lazy.images.map { it.encodedPath } == listOf("/a.jpg", "/b.jpg"))
            result.putBoolean("scroll_loads_more_images", true)
            val paged = loadPage("https://example.org/first")
            check(paged.images.map { it.encodedPath } == listOf("/1.png", "/2.png"))
            result.putBoolean("pagination_cycle_stops", true)
            indexed
        } finally { view.destroy() }
    }
}
