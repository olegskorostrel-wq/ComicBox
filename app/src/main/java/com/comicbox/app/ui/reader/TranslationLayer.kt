package com.comicbox.app.ui.reader

import android.graphics.Paint
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.comicbox.app.BookSession
import com.comicbox.app.R
import com.comicbox.app.data.ReadingSettings
import com.comicbox.app.translation.*
import kotlinx.coroutines.launch

// Still ask ML Kit for local models offline. Avoid waiting two minutes for
// Android's DownloadManager when there is no active network.
internal fun android.content.Context.packTimeoutMs(): Long {
    val network = getSystemService(android.net.ConnectivityManager::class.java)
    return if (network?.activeNetwork == null) 8000L else 120000L
}

internal class TranslationUi(val session: BookSession, private val settings: ReadingSettings) {
    var language by mutableStateOf(settings.translation(session.comic.id)?.takeIf { it == AUTO || it in sourceLanguages })
        private set
    var picker by mutableStateOf(false)
    var transcript by mutableStateOf(false)
    var probe by mutableStateOf(false)
    var refreshPage: Int? = null
    var retry by mutableIntStateOf(0)
    var data by mutableStateOf(ReaderTranslations())
    fun change(code: String?, refresh: Int? = null) {
        settings.setTranslation(session.comic.id,code)
        refreshPage = refresh
        retry++
        data = ReaderTranslations()
        language = code
        picker = false
        transcript = false
    }
}

@Composable
internal fun rememberTranslation(session: BookSession, position: () -> Int): TranslationUi {
    val context = LocalContext.current.applicationContext
    val owner = LocalLifecycleOwner.current
    val ui = remember(session) { TranslationUi(session, ReadingSettings(context)) }
    val language = ui.language
    val generation = ui.retry
    LaunchedEffect(ui, language, generation, owner) {
        if (language != null) owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val worker = ReadingTranslation(session,language,ui.refreshPage) { context.packTimeoutMs() }
            ui.refreshPage = null
            kotlinx.coroutines.coroutineScope {
                launch { worker.run(snapshotFlow { position() }) }
                worker.results.collect { if (generation == ui.retry) ui.data = it }
            }
        }
    }
    return ui
}

@Composable
internal fun TranslationMenu(ui: TranslationUi, position: Int) {
    val code = ui.language
    val original = ui.session.comic.pageMap[position]
    val current = ui.data.pages[original]
    if (ui.probe) {
        TranslationProbe { ui.probe = false }
        return
    }
    if (ui.picker) {
        var selected by remember { mutableStateOf(code ?: AUTO) }
        val choices = linkedMapOf(AUTO to stringResource(R.string.translate_auto)) + sourceLanguages
        var expanded by remember { mutableStateOf(false) }
        AlertDialog(onDismissRequest = { ui.picker = false },
            title = { Text(stringResource(R.string.translate_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(R.string.translate_hint),color=MaterialTheme.colorScheme.onSurface)
                    Text(stringResource(R.string.translate_language), style = MaterialTheme.typography.labelLarge)
                    Box {
                        OutlinedButton(onClick = { expanded = true }, modifier = Modifier.fillMaxWidth()) {
                            Text(choices.getValue(selected),Modifier.weight(1f))
                            Text("▾")
                        }
                        DropdownMenu(expanded, onDismissRequest = { expanded = false },
                            modifier = Modifier.heightIn(max = 300.dp)) {
                            choices.forEach { (key,title) ->
                                DropdownMenuItem(text = { Text(title) }, onClick = { selected = key; expanded = false })
                            }
                        }
                    }
                    TextButton({ ui.probe = true }) { Text(stringResource(R.string.translate_probe)) }
                }
            },
            confirmButton = { TextButton({ ui.change(selected) }) { Text(stringResource(R.string.translate_start)) } },
            dismissButton = { TextButton({ ui.picker = false }) { Text(stringResource(R.string.cancel)) } })
    }
    if (ui.transcript && code != null) {
        AlertDialog(onDismissRequest = { ui.transcript = false },
            title = { Text(stringResource(R.string.translate_text_title, position+1)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    LazyColumn(Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        item {
                            val info = ui.data.takeIf { it.original == original }
                            val detected = (current?.languages() ?: info?.languageCodes.orEmpty()).mapNotNull { sourceLanguages[it] }
                            val manual = sourceLanguages[code]
                            val overlay = remember(current) { current?.labels()?.size ?: 0 }
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                if (manual != null) Text(stringResource(R.string.translate_manual,manual))
                                if (detected.isNotEmpty()) Text(stringResource(R.string.translate_identified,detected.joinToString(", ")),
                                    color=MaterialTheme.colorScheme.primary)
                                else if (current != null && code == AUTO && current.blocks.isEmpty() && current.needsReview)
                                    Text(stringResource(R.string.translate_uncertain))
                                if (info?.stage == Stage.PACK_ERROR || (current == null && info?.stage == Stage.PACK))
                                    Text(stringResource(R.string.translate_pack_help))
                                if (current == null || current.blocks.isEmpty() || current.needsReview) Text(status(ui,current))
                                if (info != null) {
                                    Text(stringResource(R.string.translate_counts,info.source.values.count { it.isNotBlank() },
                                        current?.blocks?.size ?: 0,overlay),style=MaterialTheme.typography.bodyMedium)
                                    info.engineCode?.let { Text(stringResource(R.string.translate_error_code,it)) }
                                    if (info.cached) Text(stringResource(R.string.translate_cache))
                                }
                                if (code != AUTO) TextButton({ ui.change(AUTO) }) { Text(stringResource(R.string.translate_auto)) }
                                Row {
                                    TextButton({ ui.change(code,original) }) { Text(stringResource(R.string.page_retry)) }
                                    TextButton({ ui.probe = true }) { Text(stringResource(R.string.translate_probe)) }
                                }
                            }
                        }
                        items(current?.blocks?.entries?.toList().orEmpty()) { entry ->
                            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                if (remember(entry) { fit(Placement.read(entry.key),entry.value) == null })
                                    Text(stringResource(R.string.translate_text_only),style=MaterialTheme.typography.labelMedium,
                                        color=MaterialTheme.colorScheme.primary)
                                Text(entry.value,style=MaterialTheme.typography.titleMedium,color=MaterialTheme.colorScheme.onSurface)
                                if (ui.data.original == ui.session.comic.pageMap[position]) {
                                    ui.data.source[entry.key]?.let { raw ->
                                        Text(raw,style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                            }
                        }
                    }
                    if (!current?.blocks.isNullOrEmpty()) Attribution()
                }
            },
            confirmButton = { TextButton({ ui.transcript = false }) { Text(stringResource(R.string.close)) } },
            dismissButton = { TextButton({ ui.transcript = false; ui.picker = true }) { Text(stringResource(R.string.translate_choose)) } })
    }
}

@Composable
private fun status(ui: TranslationUi, page: PageTranslation?) = stringResource(when {
    page?.needsReview == true && page.blocks.isEmpty() -> R.string.translate_unclear
    page?.needsReview == true -> R.string.translate_review
    page != null -> R.string.translate_empty
    ui.data.stage == Stage.PACK -> R.string.translate_wait
    ui.data.stage == Stage.TRANSLATING -> R.string.translate_busy
    ui.data.stage == Stage.PACK_ERROR -> R.string.translate_pack_problem
    ui.data.stage == Stage.OCR_ERROR -> R.string.translate_ocr_problem
    ui.data.stage == Stage.TRANSLATE_ERROR -> R.string.translate_problem
    ui.data.stage == Stage.ERROR -> R.string.translate_problem
    else -> R.string.translate_idle
})

@Composable
internal fun Attribution() {
    Image(painterResource(R.drawable.google_translate),stringResource(R.string.translate_badge),
        Modifier.background(Color(0xE6202020),RoundedCornerShape(6.dp)).padding(horizontal=6.dp,vertical=4.dp).width(176.dp))
}

@Composable
internal fun TranslationStatus(ui: TranslationUi, original: Int, panels: Boolean, modifier: Modifier) {
    if (ui.language == null) return
    val page = ui.data.pages[original]
    val failed = page == null && ui.data.stage in listOf(Stage.ERROR,Stage.PACK_ERROR,Stage.OCR_ERROR,Stage.TRANSLATE_ERROR)
    val outside = remember(page) { page?.outsideText().orEmpty() }
    val overflow = outside.size
    var collapsed by remember(original,ui.language) { mutableStateOf(false) }
    Column(modifier.padding(horizontal=12.dp), horizontalAlignment=Alignment.CenterHorizontally) {
        if (!page?.blocks.isNullOrEmpty()) Attribution()
        if (!panels && overflow > 0 && !collapsed) {
            // A separate caption can be hidden without turning off translation.
            // Never replace a gradient or a clipped margin with an opaque paint.
            Column(Modifier.widthIn(max=480.dp).padding(top=4.dp)
                .background(Color(0xF0202020),RoundedCornerShape(16.dp))
                .padding(start=14.dp,end=8.dp,top=6.dp)) {
                Text(outside.take(3).joinToString("\n"),color=Color.White,
                    style=MaterialTheme.typography.bodyLarge,maxLines=3,
                    overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    modifier=Modifier.fillMaxWidth().clickable { ui.transcript=true })
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                    TextButton({ ui.transcript=true }) { Text(stringResource(R.string.translate_read_all,overflow)) }
                    TextButton({ collapsed=true }) { Text(stringResource(R.string.translate_collapse)) }
                }
            }
        } else if (page == null || page.blocks.isEmpty() || page.needsReview || overflow > 0) {
            Text(if (overflow > 0) stringResource(R.string.translate_overflow,overflow) else status(ui,page),
                style=MaterialTheme.typography.labelLarge,
                color = if (failed) MaterialTheme.colorScheme.primary else Color.White,
                modifier=Modifier.background(Color(0xED202020),RoundedCornerShape(16.dp))
                    .clickable { if (!panels && collapsed && overflow > 0) collapsed=false else ui.transcript=true }
                    .padding(horizontal=14.dp,vertical=if (panels) 9.dp else 7.dp))
        }
    }
}

internal data class Lettering(val box: Placement, val layout: StaticLayout, val fill: Paint)

internal fun PageTranslation.labels() = blocks.mapNotNull { (id,text) -> fit(Placement.read(id),text) }

internal fun PageTranslation.outsideText() = blocks.mapNotNull { (id,text) ->
    text.takeIf { fit(Placement.read(id),text) == null }
}

private fun fit(box: Placement, text: String): Lettering? {
    if (box.color == 0) return null
    val rect = box.lettering
    val color = box.color
    val brightness = android.graphics.Color.red(color)*299 + android.graphics.Color.green(color)*587 +
        android.graphics.Color.blue(color)*114
    val ink = if (brightness > 135000) android.graphics.Color.BLACK else android.graphics.Color.WHITE
    var low = maxOf(10,box.w/80)
    var high = minOf(rect.height(),box.w/23)
    var best: StaticLayout? = null
    while (low <= high) {
        val size = (low+high)/2
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = size.toFloat()
            typeface = Typeface.create("sans-serif-medium",Typeface.NORMAL)
            this.color = ink
        }
        val layout = StaticLayout.Builder.obtain(text,0,text.length,paint,rect.width())
            .setAlignment(Layout.Alignment.ALIGN_CENTER).setIncludePad(false).build()
        val fits = (0 until layout.lineCount).all {
            val end = layout.getLineEnd(it)
            val brokenWord = end in 1 until text.length && text[end-1].isLetter() && text[end].isLetter()
            !brokenWord && layout.getLineWidth(it) <= rect.width()+1
        }
        if (layout.height <= rect.height() && fits) {
            best = layout
            low = size+1
        } else high = size-1
    }
    return best?.let { Lettering(box,it,Paint().apply { this.color = color }) }
}

/** Draw inside the very same zoom transform and Fit bounds as the original. Never mutate the bitmap. */
internal fun Modifier.translated(page: PageTranslation?): Modifier {
    if (page == null || page.blocks.isEmpty()) return this
    return drawWithCache {
        val labels = page.labels()
        onDrawWithContent {
            drawContent()
            drawIntoCanvas { drawLabels(it.nativeCanvas,labels,size.width,size.height) }
        }
    }
}

internal fun drawLabels(canvas: android.graphics.Canvas, labels: List<Lettering>, width: Float, height: Float) {
    for ((box,layout,fill) in labels) {
        val factor = minOf(width/box.w,height/box.h)
        val rect = box.lettering
        val saved = canvas.save()
        canvas.translate((width-box.w*factor)/2,(height-box.h*factor)/2)
        canvas.scale(factor,factor)
        canvas.drawRect(box.rect,fill)
        canvas.clipRect(rect)
        canvas.translate(rect.left.toFloat(),rect.top+(rect.height()-layout.height)/2f)
        layout.draw(canvas)
        canvas.restoreToCount(saved)
    }
}
