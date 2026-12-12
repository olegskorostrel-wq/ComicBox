package com.comicbox.app.data

import android.os.SystemClock
import android.os.StatFs
import com.comicbox.app.R
import kotlinx.coroutines.*
import okhttp3.*
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class DownloadFailure(val messageId: Int) : IOException()
data class Transfer(val bytes: Long = 0, val total: Long = -1, val page: Int = 0, val pages: Int = 0)

private const val MIB = 1024L * 1024
private const val LIMIT = 1024 * MIB
private val client by lazy {
    // Check the addresses used by the socket, including after a redirect.
    OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(25, TimeUnit.SECONDS)
        .dns(object : Dns {
            override fun lookup(hostname: String) = Dns.SYSTEM.lookup(hostname).filterNot {
                it.isAnyLocalAddress || it.isLoopbackAddress || it.isLinkLocalAddress ||
                    it.isSiteLocalAddress || it.isMulticastAddress ||
                    (it.address.size == 16 && (it.address[0].toInt() and 0xfe) == 0xfc)
            }.ifEmpty { throw DownloadFailure(R.string.link_invalid) }
        }).build()
}

private suspend fun <T> OkHttpClient.fetch(start: HttpUrl, chapter: Chapter? = null, read: suspend (Response) -> T): T = coroutineScope {
    var url = start
    repeat(6) {
        ensureActive()
        val request = Request.Builder().url(url).header("User-Agent", chapter?.userAgent ?: "ComicBox/Android")
        // Never send cookies, private query parameters or the reading path to image hosts.
        if (chapter != null) request.header("Referer", chapter.origin)
        val call = newCall(request.build())
        val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { call.cancel() }
        }
        try {
            call.execute().use { response ->
                when (response.code) {
                    200 -> return@coroutineScope read(response)
                    301, 302, 303, 307, 308 -> url = response.header("Location")?.let(url::resolve)
                        ?.toString()?.bookUrl() ?: throw DownloadFailure(R.string.link_invalid)
                    401, 403, 429 -> throw DownloadFailure(R.string.link_denied)
                    else -> throw DownloadFailure(R.string.link_http_error)
                }
            }
        } finally { watcher.cancel() }
    }
    throw DownloadFailure(R.string.link_http_error)
}

private fun Response.kind(): String {
    val source = checkNotNull(body).source()
    if (!source.request(5)) throw DownloadFailure(R.string.import_failed)
    val header = source.peek().readByteString(5)
    return when {
        header.utf8() == "%PDF-" -> "pdf"
        header.hex().startsWith("504b0304") -> "zip"
        header.hex() == "89504e470d" -> "png"
        header.hex().startsWith("ffd8ff") -> "jpg"
        header.utf8().startsWith("RIFF") && source.request(12) && source.peek().readUtf8(12).endsWith("WEBP") -> "webp"
        header.utf8().trimStart().startsWith("<") || body?.contentType()?.subtype == "html" -> "html"
        else -> throw DownloadFailure(R.string.import_failed)
    }
}

private fun Response.links(): List<LinkChoice> {
    val data = checkNotNull(body)
    if (data.source().request(2 * MIB + 1)) throw DownloadFailure(R.string.link_unsupported)
    return findComicLinks(request.url, data.string()).ifEmpty { throw DownloadFailure(R.string.link_unsupported) }
}

/** One instance per import. Called on the repository's IO dispatcher. */
internal class ComicDownload(
    private val target: File,
    private val http: OkHttpClient = client,
    private val progress: suspend (Transfer) -> Unit
) {
    private var bytes = 0L
    private var lastUpdate = 0L
    private val buffer = ByteArray(64 * 1024)
    private val storage = StatFs(target.parentFile!!.absolutePath)

    private fun checkSize(size: Long) {
        if (size > LIMIT - bytes) throw DownloadFailure(R.string.link_large)
        // Keep a reserve without asking the system to evict the cache we are writing to.
        storage.restat(target.parentFile!!.absolutePath)
        if (size + 32 * MIB > storage.availableBytes) throw DownloadFailure(R.string.link_space)
    }

    private suspend fun copy(response: Response, out: OutputStream, page: Int = 0, pages: Int = 0) {
        val body = checkNotNull(response.body)
        val length = body.contentLength()
        val start = bytes
        checkSize(length.coerceAtLeast(0))
        val input = body.byteStream()
        while (true) {
            currentCoroutineContext().ensureActive()
            val n = input.read(buffer)
            if (n < 0) break
            if (bytes + n > LIMIT) throw DownloadFailure(R.string.link_large)
            if ((bytes + n) / MIB != bytes / MIB) checkSize(n.toLong())
            out.write(buffer, 0, n)
            bytes += n
            val now = SystemClock.elapsedRealtime()
            if (now - lastUpdate >= 180) {
                progress(Transfer(bytes, length, page, pages))
                lastUpdate = now
            }
        }
        if (length >= 0 && bytes - start != length) throw DownloadFailure(R.string.link_network)
    }

    private suspend fun image(zip: ZipOutputStream, response: Response, page: Int, pages: Int) {
        val kind = response.kind()
        if (kind !in listOf("jpg", "png", "webp")) throw DownloadFailure(R.string.link_unsupported)
        zip.putNextEntry(ZipEntry(page.toString().padStart(3, '0') + "." + kind))
        copy(response, zip, page, pages)
        zip.closeEntry()
    }

    private suspend fun save(response: Response): String {
        when (response.kind()) {
            "zip", "pdf" -> target.outputStream().buffered().use { copy(response, it) }
            "html" -> throw DownloadFailure(R.string.link_unsupported)
            else -> ZipOutputStream(target.outputStream().buffered()).use { image(it, response, 1, 1) }
        }
        return response.request.url.bookTitle(response.header("Content-Disposition"))
    }

    suspend fun download(value: String, choose: suspend (List<LinkChoice>) -> LinkChoice): String {
        val url = value.bookUrl() ?: throw DownloadFailure(R.string.link_invalid)
        var choices = emptyList<LinkChoice>()
        val saved = http.fetch(url) { response ->
            if (response.kind() == "html") {
                choices = response.links()
                null
            } else save(response)
        }
        if (saved != null) return saved
        val choice = choose(choices)
        if (!choice.gallery) return http.fetch(choice.urls.single()) { save(it) }
        return gallery(choice.urls, choice.title)
    }

    suspend fun chapter(book: Chapter): String = gallery(book.images, book.title, book)

    private suspend fun gallery(images: List<HttpUrl>, title: String, chapter: Chapter? = null): String {
        require(images.size in 1..500)
        ZipOutputStream(target.outputStream().buffered()).use { zip ->
            zip.setLevel(0)
            images.forEachIndexed { index, link ->
                http.fetch(link, chapter) { image(zip, it, index + 1, images.size) }
            }
        }
        return title
    }
}
