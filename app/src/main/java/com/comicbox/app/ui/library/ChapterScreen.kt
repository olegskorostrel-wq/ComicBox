package com.comicbox.app.ui.library

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.webkit.*
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.comicbox.app.R
import com.comicbox.app.data.*
import kotlinx.coroutines.*

@SuppressLint("SetJavaScriptEnabled")
internal fun WebView.configureReader() {
    // The visible browser runs the site's scripts, with no native JS bridge.
    settings.apply {
        allowFileAccess = false
        allowContentAccess = false
        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        javaScriptCanOpenWindowsAutomatically = false
        javaScriptEnabled = true
        domStorageEnabled = true
        cacheMode = WebSettings.LOAD_NO_CACHE
        mediaPlaybackRequiresUserGesture = true
    }
    CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
}

@Composable
fun ChapterScreen(address: String, onClose: () -> Unit, onSave: (Chapter) -> Unit) {
    var browser by remember { mutableStateOf<WebView?>(null) }
    var site by remember { mutableStateOf(address.bookUrl()?.host.orEmpty()) }
    var loading by remember { mutableStateOf(true) }
    var follow by remember { mutableStateOf(false) }
    var error by remember { mutableIntStateOf(0) }
    var status by remember { mutableIntStateOf(0) }
    var count by remember { mutableIntStateOf(0) }
    var chapter by remember { mutableStateOf<Chapter?>(null) }
    val scope = rememberCoroutineScope()
    var scan by remember { mutableStateOf<Job?>(null) }
    fun close() { scan?.cancel(); onClose() }
    BackHandler {
        val view = browser
        when {
            scan != null -> scan?.cancel()
            view?.canGoBack() == true -> view.goBack()
            else -> close()
        }
    }
    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = ::close) { Text(stringResource(R.string.back)) }
            Text(site, style = MaterialTheme.typography.titleSmall, maxLines = 1)
        }
        if (loading || scan != null) LinearProgressIndicator(Modifier.fillMaxWidth())
        AndroidView(
            modifier = Modifier.fillMaxWidth().weight(1f),
            factory = { context ->
                WebView(context).apply {
                    browser = this
                    configureReader()
                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) =
                            request.url.toString().bookUrl() == null

                        override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                            loading = true
                            error = 0
                            status = 0
                            chapter = null
                            site = url.bookUrl()?.host.orEmpty()
                        }
                        override fun onPageFinished(view: WebView, url: String) {
                            loading = false
                            site = url.bookUrl()?.host.orEmpty()
                        }
                        override fun onReceivedError(view: WebView, request: WebResourceRequest, failure: WebResourceError) {
                            if (request.isForMainFrame) error = R.string.link_network
                        }
                        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
                            if (request.isForMainFrame) {
                                status = response.statusCode
                                error = R.string.link_http_error
                            }
                        }
                        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                            close()
                            return true
                        }
                    }
                    loadUrl(address)
                }
            },
            onRelease = { view ->
                scan?.cancel()
                browser = null
                view.stopLoading()
                view.webViewClient = WebViewClient()
                view.destroy()
            }
        )
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) controls@{
            val ready = chapter
            when {
                scan != null -> {
                    Text(stringResource(R.string.chapter_progress, count))
                    OutlinedButton(onClick = { scan?.cancel() }, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.chapter_stop))
                    }
                }
                ready != null -> {
                    Text(ready.title, maxLines = 1, style = MaterialTheme.typography.titleSmall)
                    Text(stringResource(R.string.chapter_review), style = MaterialTheme.typography.bodySmall)
                    Button(onClick = { onSave(ready) }, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.chapter_save, ready.images.size))
                    }
                    TextButton(onClick = { chapter = null }) { Text(stringResource(R.string.chapter_retry)) }
                }
                else -> {
                    if (status != 0) Text(stringResource(R.string.chapter_http, status), color = MaterialTheme.colorScheme.error)
                    else if (error != 0) Text(stringResource(error), color = MaterialTheme.colorScheme.error)
                    else Text(stringResource(R.string.chapter_start), style = MaterialTheme.typography.bodySmall)
                    if (status != 0 || error == R.string.link_network) {
                        Button(onClick = { browser?.reload() }, enabled = !loading, modifier = Modifier.fillMaxWidth()) {
                            Text(stringResource(R.string.chapter_reload))
                        }
                        return@controls
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = follow, onCheckedChange = { follow = it })
                        Text(stringResource(R.string.chapter_follow), style = MaterialTheme.typography.bodyMedium)
                    }
                    Button(enabled = !loading && browser != null, modifier = Modifier.fillMaxWidth(), onClick = {
                        val view = browser ?: return@Button
                        count = 0
                        error = 0
                        scan = scope.launch {
                            try {
                                chapter = view.collectChapter(follow) { count = it }
                            } catch (_: TimeoutCancellationException) { error = R.string.chapter_failed }
                            catch (e: CancellationException) { throw e }
                            catch (e: Exception) { error = (e as? DownloadFailure)?.messageId ?: R.string.chapter_failed }
                            finally { scan = null }
                        }
                    }) { Text(stringResource(R.string.chapter_scan)) }
                }
            }
        }
    }
}
