package com.comicbox.app

import android.content.Context
import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.SystemClock
import com.comicbox.app.data.BookPages
import com.comicbox.app.translation.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.URL

/** Opt-in public sample, David Revoy and translators, Pepper&Carrot ep. 1, CC BY 4.0.
 * No user pages or model output leave the device. Only synthetic and licensed sample text is reported. */
internal suspend fun languageChecks(context: Context, mode: String, result: Bundle) = withContext(Dispatchers.IO) {
    if (mode == "quality") {
        val samples = listOf("门开着。 在这里等我。","门开着。在这里等我。","在这里等我。","门开着。\n在这里等我。","门开着，在这里等我。")
        LocalTranslator("zh").use { engine ->
            val jobs = samples.mapIndexed { i,s -> TextRegion("$i", RegionKind.DIALOGUE,s) }
            result.putString("zh_variants",engine.translate(jobs).blocks.toString())
        }
        return@withContext
    }
    PageLanguages(AUTO).use { engine ->
        if (mode == "mixed") {
            val pages = BookPages.open(File(context.getExternalFilesDir(null),"synthetic-multilingual.cbz"),false)
            try {
                val mixed = pages.image(0,1800).copy(android.graphics.Bitmap.Config.ARGB_8888,true)
                val second = pages.image(1,1800)
                val lower = android.graphics.Rect(0,mixed.height/2,mixed.width,mixed.height)
                android.graphics.Canvas(mixed).drawBitmap(second,lower,lower,null)
                val regions = engine.recognize(mixed)
                result.putString("mixed",regions.map { it.code() }.toString())
                check(regions.map { it.code() } == listOf("en","ja"))
                check(engine.translate(regions).blocks.size == 2)
            } finally { pages.close() }
            return@withContext
        }
        if (mode == "auto") {
            val pages = BookPages.open(File(context.getExternalFilesDir(null),"synthetic-multilingual.cbz"),false)
            val expected = listOf("en","ja","zh","ko","es","fr","pt","de","","hi","","","ja","")
            try {
                for (i in 0 until pages.count) {
                    val bm = pages.image(i,1800)
                    val start = SystemClock.elapsedRealtime()
                    val rs = engine.recognize(bm)
                    result.putString("page_${i+1}","${SystemClock.elapsedRealtime()-start} ms "+rs.joinToString { "${it.code()} ${it.source}" })
                    if (expected[i].isBlank()) check(rs.none { it.code().isNotBlank() })
                    else check(rs.size == 2 && rs.all { it.code() == expected[i] })
                    if (i == 13) check(rs.isEmpty())
                    if (i == 12) check(rs.first().source == "ここで待って。")
                }
            } finally { pages.close() }
        } else {
            val code = mode.substringAfter('-')
            require(code in setOf("en","fr","es","ja"))
            val base = "https://www.peppercarrot.com/0_sources/ep01_Potion-of-Flight/low-res/"
            val path = "${code}_Pepper-and-Carrot_by-David-Revoy_E01P01.jpg"
            val image = URL(base+path).openConnection().apply { connectTimeout=15000;readTimeout=20000 }
                .getInputStream().use { BitmapFactory.decodeStream(it) }!!
            val rs = engine.recognize(image)
            check(rs.none { it.kind == RegionKind.DIALOGUE && Placement.read(it.id).rect.top > image.height*.8 })
            result.putString("source",rs.joinToString { "${it.code()} ${it.kind} ${it.source}" })
            val translated = engine.translate(rs)
            result.putString("output",translated.blocks.values.joinToString())
            check(translated.blocks.size == 2 && translated.languages() == listOf(code))
            if (code == "en") check(rs.any { "probably" in it.source })
        }
    }
}
