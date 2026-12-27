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

internal class TranslationUi(val session: BookSession, private val settings: ReadingSettings) {
    var language by mutableStateOf(settings.translation(session.comic.id)?.takeIf { it == AUTO || it in sourceLanguages })
        private set
    var picker by mutableStateOf(false)
    var transcript by mutableStateOf(false)
    var retry by mutableIntStateOf(0)
    var data by mutableStateOf(ReaderTranslations())
    fun change(code: String?) {
        settings.setTranslation(session.comic.id,code)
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
    LaunchedEffect(ui, language, ui.retry, owner) {
        if (language != null) owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val worker = ReadingTranslation(session,language)
            kotlinx.coroutines.coroutineScope {
                launch { worker.run(snapshotFlow { position() }) }
                worker.results.collect { if (language == ui.language) ui.data = it }
            }
        }
    }
    return ui
}

@Composable
internal fun TranslationMenu(ui: TranslationUi, position: Int) {
    val code = ui.language
    val current = ui.data.pages[ui.session.comic.pageMap[position]]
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
                    if (code == AUTO && current != null) {
                        val detected = current.languages().mapNotNull { sourceLanguages[it] }
                        Text(if (detected.isEmpty()) stringResource(R.string.translate_uncertain)
                            else stringResource(R.string.translate_identified,detected.joinToString(", ")),
                            color=MaterialTheme.colorScheme.primary)
                    }
                    LazyColumn(Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        items(current?.blocks?.entries?.toList().orEmpty()) { entry ->
                            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Text(entry.value,style=MaterialTheme.typography.titleMedium,color=MaterialTheme.colorScheme.onSurface)
                                if (ui.data.original == ui.session.comic.pageMap[position]) {
                                    ui.data.source[entry.key]?.let { raw ->
                                        Text(raw,style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                            }
                        }
                    }
                    if (current == null || current.blocks.isEmpty() || current.needsReview) Text(status(ui,current))
                    if (!current?.blocks.isNullOrEmpty()) Attribution()
                }
            },
            confirmButton = { TextButton({ ui.transcript = false }) { Text(stringResource(R.string.close)) } },
            dismissButton = { TextButton({ ui.transcript = false; ui.picker = true }) { Text(stringResource(R.string.translate_choose)) } })
    }
}

@Composable
private fun status(ui: TranslationUi, page: PageTranslation?) = stringResource(when {
    page?.needsReview == true -> R.string.translate_review
    page != null -> R.string.translate_empty
    ui.data.stage == Stage.PACK -> R.string.translate_wait
    ui.data.stage == Stage.TRANSLATING -> R.string.translate_busy
    ui.data.stage == Stage.PACK_ERROR -> R.string.translate_pack_problem
    ui.data.stage == Stage.ERROR -> R.string.translate_problem
    else -> R.string.translate_idle
})

@Composable
private fun Attribution() {
    Image(painterResource(R.drawable.google_translate),stringResource(R.string.translate_badge),
        Modifier.background(Color(0xE6202020),RoundedCornerShape(6.dp)).padding(horizontal=6.dp,vertical=4.dp).width(176.dp))
}

@Composable
internal fun TranslationStatus(ui: TranslationUi, original: Int, panels: Boolean, modifier: Modifier) {
    if (ui.language == null) return
    val page = ui.data.pages[original]
    val failed = page == null && (ui.data.stage == Stage.ERROR || ui.data.stage == Stage.PACK_ERROR)
    val overflow = remember(page) { page?.blocks?.any { (id,text) -> fit(Placement.read(id),text) == null } == true }
    Column(modifier.padding(horizontal=12.dp), horizontalAlignment=Alignment.CenterHorizontally) {
        if (!page?.blocks.isNullOrEmpty()) Attribution()
        if (page == null || panels && (page.blocks.isEmpty() || page.needsReview || overflow)) {
            Text(if (overflow) stringResource(R.string.translate_overflow) else status(ui,page),
                style=MaterialTheme.typography.labelLarge,
                color = if (failed) MaterialTheme.colorScheme.primary else Color.White,
                modifier=Modifier.background(Color(0xED202020),RoundedCornerShape(16.dp))
                    .clickable(enabled=failed || overflow) { if (failed) ui.retry++ else ui.transcript=true }
                    .padding(horizontal=14.dp,vertical=9.dp))
        }
    }
}

private data class Lettering(val box: Placement, val layout: StaticLayout, val fill: Paint)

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
        val labels = page.blocks.mapNotNull { (id,text) -> fit(Placement.read(id),text) }
        onDrawWithContent {
            drawContent()
            drawIntoCanvas { target ->
                val canvas = target.nativeCanvas
                for ((box,layout,fill) in labels) {
                    val factor = minOf(size.width/box.w,size.height/box.h)
                    val rect = box.lettering
                    val saved = canvas.save()
                    canvas.translate((size.width-box.w*factor)/2,(size.height-box.h*factor)/2)
                    canvas.scale(factor,factor)
                    canvas.drawRect(box.rect,fill)
                    canvas.clipRect(rect)
                    canvas.translate(rect.left.toFloat(),rect.top+(rect.height()-layout.height)/2f)
                    layout.draw(canvas)
                    canvas.restoreToCount(saved)
                }
            }
        }
    }
}
