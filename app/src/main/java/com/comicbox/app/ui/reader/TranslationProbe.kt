package com.comicbox.app.ui.reader

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.os.Build
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.comicbox.app.R
import com.comicbox.app.translation.*
import com.google.mlkit.common.MlKitException
import kotlinx.coroutines.*

private val samples = mapOf("ja" to "扉は開いている。", "zh" to "门开着。", "ko" to "문이 열려 있어.")

internal fun samplePage(code: String): Bitmap {
    val page = Bitmap.createBitmap(900,900,Bitmap.Config.ARGB_8888)
    val canvas = Canvas(page)
    canvas.drawColor(0xff304464.toInt())
    val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = 46f
        textLocale = java.util.Locale.forLanguageTag(code)
    }
    fun balloon(y: Float, color: Int, text: String) {
        pen.color = color
        canvas.drawOval(94f,y-120,806f,y+120,pen)
        pen.color = android.graphics.Color.BLACK
        canvas.drawText(text,450f,y-(pen.ascent()+pen.descent())/2,pen)
    }
    balloon(245f,0xffffedc9.toInt(),samples.getValue(code))
    balloon(650f,0xffd5efff.toInt(),when(code) {
        "ja" -> "待って！"
        "zh" -> "还有时间。"
        else -> "여기서 기다려."
    })
    return page
}

/** Independent of the reader, its private files and cached translations. */
internal suspend fun runProbe(code: String, timeoutMs: Long = 120000L, step: (Int) -> Unit): Bitmap = withContext(Dispatchers.Default) {
    val page = samplePage(code)
    PageLanguages(AUTO).use { engine ->
        step(R.string.translate_idle)
        val regions = engine.recognize(page)
        check(regions.firstOrNull()?.code() == code)
        step(R.string.translate_wait)
        check(withTimeoutOrNull(timeoutMs) { engine.prepare(regions); true } == true)
        step(R.string.translate_busy)
        val translated = engine.translate(regions)
        check(regions.first().id in translated.blocks)
        step(R.string.translate_probe_render)
        val labels = translated.labels()
        check(labels.any { it.box.rect == Placement.read(regions.first().id).rect })
        drawLabels(Canvas(page),labels,page.width.toFloat(),page.height.toFloat())
        Bitmap.createBitmap(page,0,105,900,280)
    }
}

@Composable
internal fun TranslationProbe(close: () -> Unit) {
    var running by remember { mutableStateOf(false) }
    var stage by remember { mutableIntStateOf(R.string.translate_idle) }
    var failure by remember { mutableStateOf(false) }
    var errorCode by remember { mutableStateOf<Int?>(null) }
    var selected by remember { mutableStateOf("") }
    var image by remember { mutableStateOf<Bitmap?>(null) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    AlertDialog(onDismissRequest=close,
        title={ Text(stringResource(R.string.translate_probe)) },
        text={
            Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.translate_probe_hint))
                Text("Android ${Build.VERSION.RELEASE} · API ${Build.VERSION.SDK_INT} · ${Build.SUPPORTED_ABIS.firstOrNull()}",style=MaterialTheme.typography.labelMedium)
                samples.keys.forEach { code ->
                    OutlinedButton(enabled=!running,modifier=Modifier.fillMaxWidth(),onClick={
                        selected = code
                        running = true
                        failure = false
                        errorCode = null
                        image = null
                        stage = R.string.translate_idle
                        scope.launch {
                            try { image = runProbe(code,context.packTimeoutMs()) { stage = it } }
                            catch (e: CancellationException) { throw e }
                            catch (e: Exception) {
                                failure = true
                                errorCode = (e as? MlKitException)?.errorCode
                            } finally { running = false }
                        }
                    }) { Text(sourceLanguages.getValue(code)) }
                }
                samples[selected]?.let { Text(it) }
                if (running) Text(stringResource(stage))
                if (failure) {
                    Text(stringResource(R.string.translate_probe_failed,stringResource(stage)))
                    errorCode?.let { Text(stringResource(R.string.translate_error_code,it)) }
                }
                image?.let {
                    Image(it.asImageBitmap(),stringResource(R.string.translate_title),Modifier.fillMaxWidth())
                    Attribution()
                }
            }
        },
        confirmButton={ TextButton(close) { Text(stringResource(R.string.close)) } })
}
