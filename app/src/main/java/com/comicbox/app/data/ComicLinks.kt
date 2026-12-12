package com.comicbox.app.data

import android.net.Uri
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

data class LinkChoice(val urls: List<HttpUrl>, val gallery: Boolean, val title: String)

internal fun String.bookUrl(): HttpUrl? = trim().takeIf { value ->
    value.length <= 8192 && value.startsWith("https://", true) &&
        value.none { it.isWhitespace() || it.isISOControl() || it == '\\' }
}?.toHttpUrlOrNull()?.takeIf { it.username.isEmpty() && it.password.isEmpty() }
    ?.newBuilder()?.fragment(null)?.build()

private val extension = Regex("""(?i)\.(zip|cbz|pdf|jpe?g|png|webp)$""")
private val attachment = Regex("""(?i)(?:^|;)\s*filename\s*=\s*(?:"([^"]+)"|([^;]+))""")
private val encoded = Regex("""(?i)(?:^|;)\s*filename\*\s*=\s*UTF-8'[^']*'([^;]+)""")

internal fun HttpUrl.bookTitle(disposition: String? = null): String {
    val value = disposition.orEmpty().take(8192)
    val plain = attachment.find(value)?.groupValues?.drop(1)?.firstOrNull { it.isNotBlank() }
    val name = encoded.find(value)?.let { Uri.decode(it.groupValues[1]) } ?: plain ?: pathSegments.last()
    return name.substringAfterLast('/').substringAfterLast('\\').trim()
        .replace(extension, "").filterNot { it.isISOControl() || it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069' }
        .take(150).ifBlank { host }
}

// Only scan literal links. Never render remote markup or execute page scripts.
private val attribute = Regex("""\s([a-zA-Z0-9_:-]++)\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'<>]++))""")
private val imageTypes = setOf("jpg", "jpeg", "png", "webp")
private val books = setOf("zip", "cbz", "pdf")

internal fun findComicLinks(base: HttpUrl, html: String): List<LinkChoice> {
    val files = linkedSetOf<HttpUrl>()
    val images = linkedSetOf<HttpUrl>()
    var index = 0
    var title = base.bookTitle()
    while (index < html.length) {
        val start = html.indexOf('<', index)
        if (start < 0) break
        val end = html.indexOf('>', start + 1)
        if (end < 0) break
        index = end + 1
        val tag = html.substring(start + 1, minOf(end, start + 40)).takeWhile { !it.isWhitespace() }.lowercase()
        if (tag == "script" || tag == "style" || tag.startsWith("!--")) {
            val close = if (tag.startsWith("!--")) "-->" else "</$tag>"
            val finish = html.indexOf(close, start + 1, ignoreCase = true)
            if (finish < 0) break
            index = finish + close.length
            continue
        }
        if (tag == "title") {
            title = html.substring(index, minOf(index + 150, html.length)).substringBefore('<')
                .replace("&amp;", "&").filterNot { it.isISOControl() }.trim().ifBlank { title }
        }
        if ((tag != "a" && tag != "img") || end - start > 16384) continue
        val attrs = attribute.findAll(html.substring(start + 1, end)).associate {
            it.groupValues[1].lowercase() to it.groupValues.drop(2).firstOrNull(String::isNotBlank)
        }
        val raw = if (tag == "a") attrs["href"] else attrs["data-src"] ?: attrs["data-original"] ?: attrs["src"]
        val link = raw?.replace("&amp;", "&")?.let(base::resolve)?.toString()?.bookUrl() ?: continue
        val ext = link.pathSegments.last().substringAfterLast('.', "").lowercase()
        if (tag == "a" && ext in books && files.size < 50) files.add(link)
        if (tag == "img" && ext in imageTypes && images.size <= 500) images.add(link)
    }
    // On xkcd the same CDN also serves the logo, navigation and promoted books.
    if (base.host in setOf("www.xkcd.com", "xkcd.com")) {
        val strips = images.filter { it.host == "imgs.xkcd.com" && it.encodedPath.startsWith("/comics/") }
        if (strips.isNotEmpty()) return listOf(LinkChoice(strips, true, title))
    }
    val choices = files.map { LinkChoice(listOf(it), false, it.pathSegments.last().take(150)) }
    if (images.size > 500) return choices
    return choices + images.groupBy { it.host }.values.map { LinkChoice(it, true, title) }
}
