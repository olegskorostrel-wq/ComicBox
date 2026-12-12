package com.comicbox.app.data

import android.webkit.WebView
import com.comicbox.app.R
import kotlinx.coroutines.*
import okhttp3.HttpUrl
import org.json.JSONObject
import kotlin.coroutines.resume

data class Chapter(val title: String, val images: List<HttpUrl>, val origin: String, val userAgent: String)

// Only map public chapter links from the known alias. Keep unrelated URLs,
// custom ports and private query parameters on their original host.
internal fun String.readerAddress(): String {
    val url = bookUrl() ?: return this
    if (url.host != "1.readmanga.club" || url.port != 443 ||
        !url.encodedPath.matches(Regex("""/[^/]+/vol\d+/\d+(?:[._-]\d+)*/?""")) ||
        (url.encodedQuery != null && url.encodedQuery != "mtr=true") ||
        substringAfter('#', "") !in setOf("", "page")) return this
    return url.newBuilder().host("readmanga.me")
        .fragment(if (endsWith("#page")) "page" else null).build().toString()
}

private suspend fun WebView.evaluate(script: String): String? =
    suspendCancellableCoroutine { continuation ->
        evaluateJavascript(script) { result ->
            if (continuation.isActive) continuation.resume(result)
        }
    }

private fun HttpUrl.origin() = newBuilder().encodedPath("/").query(null).fragment(null).build().toString()

/** Runs on the UI thread, never holds a WebView in a ViewModel. */
internal suspend fun WebView.collectChapter(follow: Boolean, progress: (Int) -> Unit): Chapter {
    val script = resources.openRawResource(R.raw.scan_chapter).bufferedReader().use { it.readText() }
    val start = requireNotNull(url?.bookUrl())
    val visited = hashSetOf<HttpUrl>()
    val images = linkedSetOf<HttpUrl>()
    var title = ""
    var page = start
    while (true) {
        check(visited.add(page))
        if (visited.size > 500) throw DownloadFailure(R.string.chapter_limit)
        val before = images.size
        var next: HttpUrl? = null
        var stable = 0
        var lastSize = 0
        withTimeout(120_000L) {
            evaluate("window.scrollTo(0,0)")
            var first = true
            while (true) {
                delay(350)
                check(url?.bookUrl() == page)
                val raw = evaluate("$script($first)")
                first = false
                if (raw.isNullOrEmpty() || raw == "null") {
                    if (++stable >= 12) throw DownloadFailure(R.string.chapter_failed)
                    continue
                }
                val result = JSONObject(raw)
                if (result.optString("error") == "limit") throw DownloadFailure(R.string.chapter_limit)
                if (title.isBlank()) title = result.optString("title").filterNot { it.isISOControl() }.trim().take(150)
                val list = result.getJSONArray("images")
                for (i in 0 until list.length()) {
                    val link = requireNotNull(list.getString(i).bookUrl())
                    images.add(link)
                    if (images.size > 500) throw DownloadFailure(R.string.chapter_limit)
                }
                progress(images.size)
                if (result.optBoolean("indexed")) break
                stable = if (result.optBoolean("end") && lastSize == images.size) stable + 1 else 0
                lastSize = images.size
                if (stable >= (if (images.size > before) 4 else 12)) {
                    if (follow) next = result.optString("next").bookUrl()
                    break
                }
            }
        }
        check(images.size > before)
        val destination = next ?: break
        if (destination.origin() != start.origin() || destination in visited) break
        // Never follow the next volume/chapter on ReadManga.
        if (start.host.contains("readmanga.") && destination.encodedPath != start.encodedPath) break
        page = destination
        loadUrl(page.toString())
        withTimeout(25_000L) {
            do {
                delay(250)
            } while (url?.bookUrl() != page || this@collectChapter.progress < 100 ||
                evaluate("document.readyState") != "\"complete\"")
        }
    }
    return Chapter(title.ifBlank { start.bookTitle() }, images.toList(), start.origin(), settings.userAgentString)
}
