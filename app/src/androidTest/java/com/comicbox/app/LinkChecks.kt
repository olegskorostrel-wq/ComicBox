package com.comicbox.app

import android.app.Activity
import android.app.Instrumentation
import android.graphics.Bitmap
import android.os.Bundle
import com.comicbox.app.data.*
import kotlinx.coroutines.*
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
    override fun onCreate(arguments: Bundle?) { start() }

    override fun onStart() {
        val result = Bundle()
        val status = try {
            runBlocking { withTimeout(20000) { checks(result) } }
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
    }
}
