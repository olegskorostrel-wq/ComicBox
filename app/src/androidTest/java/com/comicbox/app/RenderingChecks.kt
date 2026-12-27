package com.comicbox.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Bundle
import com.comicbox.app.data.BookPages
import com.comicbox.app.translation.*
import com.comicbox.app.ui.reader.*
import java.io.File

internal suspend fun renderingChecks(context: Context, mode: String, result: Bundle) {
    if (mode == "probe") {
        for (code in listOf("ja","zh","ko")) {
            val output = runProbe(code) { result.putString(code,context.getString(it)) }
            check(output.width == 900)
            result.putString(code,"rendered")
        }
        return
    }
    suspend fun render(page: Bitmap, key: String, codes: List<String>, language: String = AUTO) {
        val original = page.copy(Bitmap.Config.ARGB_8888,false)
        val output = page.copy(Bitmap.Config.ARGB_8888,true)
        PageLanguages(language).use { engine ->
            val regions = engine.recognize(page)
            result.putString("input_$key",regions.joinToString { it.code()+" "+it.source })
            check(regions.map { it.code() } == codes)
            if (key == "color_zh") check(regions.first().source.filter(Char::isLetter) == "门开着")
            engine.prepare(regions)
            val translated = engine.translate(regions)
            val labels = translated.labels()
            result.putString("output_$key",translated.blocks.values.joinToString()+" / labels="+labels.size)
            check(labels.size == codes.size)
            val drawn = labels.joinToString { it.layout.text.toString() }
            check("двер" in drawn.lowercase() && "откр" in drawn.lowercase()) { drawn }
            check(labels.all { it.layout.text.any { c -> c in 'А'..'я' } })
            if (key == "page2") check("подождите меня" in drawn.lowercase() && "жду меня" !in drawn.lowercase())
            if (key == "color_ja") check("подождите!" in drawn.lowercase())
            drawLabels(Canvas(output),labels,page.width.toFloat(),page.height.toFloat())
            fun same(rect: Rect): Boolean {
                fun crop(image: Bitmap) = Bitmap.createBitmap(image,rect.left,rect.top,rect.width(),rect.height())
                return crop(output).sameAs(crop(original))
            }
            check(labels.all { !same(it.box.rect) })
            check(same(Rect(0,page.height*3/4,page.width,page.height))) // artwork and SFX
            check(page.sameAs(original))
        }
    }
    val pages = BookPages.open(File(context.getExternalFilesDir(null),"synthetic-multilingual.cbz"),false)
    try {
        for ((i,code) in mapOf(1 to "ja",2 to "zh",3 to "ko",12 to "ja")) {
            render(pages.image(i,1800),"page$i",listOf(code,code))
        }
        render(pages.image(1,1800),"legacy",listOf("ja","ja"),"en")
        val mixed = pages.image(0,1800).copy(Bitmap.Config.ARGB_8888,true)
        val lower = Rect(0,mixed.height/2,mixed.width,mixed.height)
        Canvas(mixed).drawBitmap(pages.image(1,1800),lower,lower,null)
        render(mixed,"mixed",listOf("en","ja"))
        for (code in listOf("ja","zh","ko")) render(samplePage(code),"color_$code",listOf(code,code))
    } finally { pages.close() }
}
