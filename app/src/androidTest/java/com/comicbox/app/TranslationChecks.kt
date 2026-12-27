package com.comicbox.app

import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import com.comicbox.app.data.*
import com.comicbox.app.translation.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.io.File

/** Opt-in. Use only the synthetic fixtures described in the testing notes. */
internal suspend fun translationChecks(context: Context, mode: String, result: Bundle) {
    if (mode == "complex") return complexChecks(context,result)
    if (mode == "dialogue") return dialogueChecks(result)
    if (mode == "vertical-zh") return verticalZhChecks(context,result)
    if (mode in setOf("auto","quality","mixed") || mode.startsWith("public-")) return languageChecks(context,mode,result)
    if (mode == "book") return bookChecks(context,result)
    if (mode == "render" || mode == "probe") return renderingChecks(context,mode,result)
    val fixture = File(context.getExternalFilesDir(null), "synthetic-multilingual.cbz")
    val pages = BookPages.open(fixture,false)
    try {
        if (mode == "vertical" || mode == "han") {
            val bm = pages.image(if (mode == "vertical") 12 else 2,1800)
            val area = SpeechAreas.find(bm).first()
            val rect = area.rect
            result.putString("sizes","$area")
            val processor = if (mode == "han") com.google.mlkit.vision.text.TextRecognition.getClient(
                com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions.Builder().build())
            else com.google.mlkit.vision.text.TextRecognition.getClient(
                com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions.Builder().build())
            try {
                for (raw in listOf(false,true)) {
                    val b = if (raw) android.graphics.Bitmap.createBitmap(bm,rect.left-10,rect.top-10,rect.width()+20,rect.height()+20)
                        else SpeechAreas.crop(bm,area)
                    for (n in listOf(70, 90, 100, 125, 150, 200)) {
                        val resized = android.graphics.Bitmap.createScaledBitmap(b,b.width*n/100,b.height*n/100,true)
                        val image = com.google.mlkit.vision.common.InputImage.fromBitmap(resized,0)
                        val txt = com.google.android.gms.tasks.Tasks.await(processor.process(image))
                        result.putString("raw_${raw}_$n",txt.text.replace("\n"," "))
                    }
                }
            } finally { processor.close() }
            return
        }
        val cases = listOf("en","ja","zh","ko","es","fr","pt","de","en","hi","en","en","ja","en")
        for (i in cases.indices) {
            if (i in listOf(8,10,11)) continue
            val language = cases[i]
            if (mode != "ocr" && language != mode) continue
            LocalTranslator(language).use { engine ->
                val bitmap = pages.image(i,1600)
                val start = SystemClock.elapsedRealtime()
                val regions = engine.recognize(bitmap)
                result.putString("ocr_${i+1}", "${SystemClock.elapsedRealtime()-start} ms " +
                    regions.joinToString { "${it.kind} ${it.source}" })
                check(regions.none { Placement.read(it.id).rect.bottom > bitmap.height*.75 })
                check(regions.size == if (i == 13) 0 else 2)
                if (i != 13) check(regions.map { it.kind } == listOf(RegionKind.DIALOGUE,RegionKind.CAPTION))
                if (i == 2) check(regions.first().source.contains("等我"))
                if (i == 12) check(regions.first().source == "ここで待って。")
                if (mode == "ocr") return@use
                val download = SystemClock.elapsedRealtime()
                engine.prepare()
                val ready = SystemClock.elapsedRealtime()
                val translation = engine.translate(regions)
                result.putString("ru_${i+1}", "model=${ready-download} ms, translate=${SystemClock.elapsedRealtime()-ready} ms " +
                    translation.blocks.values.joinToString())
                check(if (i == 13) translation.blocks.isEmpty() else translation.blocks.size == 2)
            }
        }
        if (mode == "ocr") LocalTranslator("ja").use { engine ->
            val foreign = engine.recognize(pages.image(11,1600))
            check(foreign.isNotEmpty() && foreign.all { it.kind == RegionKind.UNKNOWN })
            result.putBoolean("wrong_script_kept_original",true)
        }
    } finally { pages.close() }
}

private suspend fun bookChecks(context: Context, result: Bundle) = coroutineScope {
    val repo = (context.applicationContext as App).repository
    val input = File(context.getExternalFilesDir(null),"synthetic-405.cbz")
    val staged = repo.prepareImport { file -> input.copyTo(file); "Read-ahead test" }
    val comic = repo.commit(staged,staged.comic.pageMap)
    suspend fun exercise(book: Comic, key: String, vararg positions: Int) = coroutineScope {
        val source = repo.openBook(book)
        val language = if (key == "manual") "en" else AUTO
        val worker = ReadingTranslation(BookSession(book,source,BookMode.READER),language)
        val current = MutableStateFlow(positions.first())
        val task = launch { worker.run(current) }
        try {
            for (p in positions) {
                val start = SystemClock.elapsedRealtime()
                current.value = p
                val id = book.pageMap[p]
                val state = withTimeout(45000) {
                    worker.results.first { (it.original == id && id in it.pages) ||
                        it.stage in setOf(Stage.ERROR,Stage.PACK_ERROR,Stage.OCR_ERROR,Stage.TRANSLATE_ERROR) }
                }
                val page = checkNotNull(state.pages[id]) { "Missing page $id: ${state.stage}" }
                check(page.blocks.size == 2)
                check(page.languages() == if (language == AUTO) listOf("en") else emptyList<String>())
                check(state.source.isNotEmpty() && state.original == id)
                result.putLong("${key}_original_${id}_ms",SystemClock.elapsedRealtime()-start)
                if (key == "cold" && p == 0) {
                    withTimeout(30000) { worker.results.first { book.pageMap[1] in it.pages } }
                    result.putBoolean("prefetched",true)
                }
            }
        } finally { task.cancelAndJoin(); source.close() }
    }
    try {
        check(comic.originalCount == 405)
        val order = (comic.pageMap.filter { it%14 == 0 } + comic.pageMap.filter { it%14 != 0 })
        repo.updatePages(comic,order)
        val saved = checkNotNull(repo.dao.getById(comic.id))
        exercise(saved,"cold",0,1,28,2)
        exercise(saved,"manual",0)
        val reverse = order.take(29).reversed() + order.drop(29)
        repo.updatePages(saved,reverse)
        val reopened = checkNotNull(repo.dao.getById(comic.id))
        exercise(reopened,"reopen",0,28)
        check(reopened.pageMap[reopened.lastPos] == 0)
        result.putBoolean("read_405_reordered",true)
    } finally { withContext(NonCancellable) { repo.delete(comic) } }
}
