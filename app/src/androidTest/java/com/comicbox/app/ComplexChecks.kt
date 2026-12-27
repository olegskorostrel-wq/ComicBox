package com.comicbox.app

import android.content.Context
import android.graphics.*
import android.os.Bundle
import android.os.SystemClock
import com.comicbox.app.data.BookPages
import com.comicbox.app.translation.*
import com.comicbox.app.ui.reader.*
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

private class Reference(val text: String,val x: Int,val y: Int,val safe: Boolean)

// Original instrumentation-only pages. Two false positive frames, interrupted contours,
// halftone artwork, short dialogue, aligned vertical columns, and tiny type at 2x resolution.
private fun fixture(lang: String, refs: MutableList<Reference>): Bitmap {
    val dense = lang == "en"
    val page = Bitmap.createBitmap(if (dense) 2400 else 1200,if (dense) 3200 else 1600,Bitmap.Config.ARGB_8888)
    val canvas = Canvas(page)
    if (dense) canvas.scale(2f,2f)
    val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textLocale = java.util.Locale.forLanguageTag(lang)
    }
    canvas.drawColor(0xff26364e.toInt())
    pen.color = 0xff43557b.toInt()
    for (x in -1500..1200 step 48) canvas.drawLine(x.toFloat(),0f,x+1600f,1600f,pen)
    for (x in listOf(120f,880f)) {
        pen.color = Color.WHITE
        canvas.drawRect(x,50f,x+200,196f,pen)
        pen.color = Color.BLACK
        for (i in 0..2) canvas.drawCircle(x+56+i*45,120f,if(lang == "tiny") 12f else 19f,pen)
    }
    fun speak(text: String,x: Int,y: Int,style: Int, size: Float=40f) {
        val vertical = style == 3
        val w = if (vertical) 94f else 266f
        val h = if (vertical) 225f else 92f
        refs.add(Reference(text,x,y,style == 0 || style == 1))
        canvas.save()
        canvas.translate(x.toFloat(),y.toFloat())
        pen.color = 0xfffafafa.toInt()
        when(style) {
            0 -> canvas.drawOval(-w,-h,w,h,pen)
            1 -> {
                val path = Path().apply {
                    moveTo(-w,-h); lineTo(w-10,-h); lineTo(w,h-12); lineTo(8f,h)
                    lineTo(-85f,h+65); lineTo(-70f,h-6); lineTo(-w,h-12);close()
                }
                canvas.drawPath(path,pen)
            }
            else -> {
                pen.shader = LinearGradient(-w,0f,w,0f,0xff77c0ac.toInt(),0xffffce8c.toInt(),Shader.TileMode.CLAMP)
                canvas.drawRoundRect(-w,-h,w,h,60f,60f,pen)
                pen.shader = null
                pen.color = 0x50876e67
                for (i in -w.toInt()+20..w.toInt()-20 step 8)
                    for (j in -h.toInt()+20..h.toInt()-20 step 8) canvas.drawCircle(i.toFloat(),j.toFloat(),1.7f,pen)
            }
        }
        pen.textSize = size
        pen.color = Color.BLACK
        val center = -(pen.ascent()+pen.descent())/2
        if (vertical) text.forEachIndexed { i,c -> canvas.drawText(c.toString(),0f,center+(i-(text.length-1)/2f)*48,pen) }
        else canvas.drawText(text,0f,center,pen)
        canvas.restore()
    }
    when(lang) {
        "ja","tiny" -> {
            speak("扉は開いている。",600,365,0)
            speak("ここで待って",896,855,3)
            speak("まだ時間がある",530,855,3)
            speak("待って！",400,1260,2)
        }
        "zh" -> {
            speak("在这里等我。",340,400,1)
            speak("还有时间。",840,736,2)
            speak("门开着。",350,1050,2)
        }
        "ko" -> {
            speak("문이 열려 있어.",750,385,0)
            speak("여기서 기다려.",385,777,2)
            speak("아직 시간이 있어.",855,1145,1)
        }
        else -> {
            val words = listOf("The door is open.", "Please wait here.", "We have time.", "Are you ready?",
                "This is the way.", "I can see the river.", "Take my hand.", "Let us go home.")
            for ((i,s) in words.withIndex()) speak(s,310+i%2*580,340+i/2*285+i%2*8,
                if (i%3 == 0) 1 else 2,if (i%2 == 0) 17f else 21f)
        }
    }
    pen.textSize = 62f
    pen.color = Color.YELLOW
    canvas.drawText("BOOM!",655f,1510f,pen)
    return page
}

internal suspend fun complexChecks(context: Context,result: Bundle) {
    val path = File(context.getExternalFilesDir(null),"reference.cbz")
    val references = linkedMapOf<String,MutableList<Reference>>()
    ZipOutputStream(path.outputStream()).use { archive ->
        for (lang in listOf("ja","zh","ko","en","tiny")) {
            val refs = mutableListOf<Reference>()
            references[lang] = refs
            archive.putNextEntry(ZipEntry("0${references.size}.png"))
            val bm = fixture(lang,refs)
            check(bm.compress(Bitmap.CompressFormat.PNG,100,archive))
            bm.recycle()
            archive.closeEntry()
        }
    }
    val pages = BookPages.open(path,false)
    try {
        PageLanguages(AUTO).use { engine ->
            for ((index,lang) in references.keys.withIndex()) {
                val refs = references.getValue(lang)
                val page = pages.image(index,OCR_SIDE)
                val primary = SpeechAreas.find(page)
                val start = SystemClock.elapsedRealtime()
                result.putString("primary_$lang",primary.joinToString { it.rect.toShortString() })
                val rs = engine.recognize(page)
                val ocr = SystemClock.elapsedRealtime()-start
                result.putString("source_$lang",rs.joinToString { r ->
                    val rect = Placement.read(r.id).rect
                    "${rect.centerX()},${rect.centerY()} ${r.code()} ${r.source}"
                })
                val translated = engine.translate(rs)
                val labels = translated.labels()
                val output = page.copy(Bitmap.Config.ARGB_8888,true)
                drawLabels(Canvas(output),labels,page.width.toFloat(),page.height.toFloat())
                val elapsed = SystemClock.elapsedRealtime()-start
                fun same(r: Rect): Boolean {
                    fun crop(b: Bitmap) = Bitmap.createBitmap(b,r.left,r.top,r.width(),r.height())
                    return crop(output).sameAs(crop(page))
                }
                val ratio = page.width/1200f
                val order = mutableListOf<Int>()
                fun norm(s: String) = s.filter(Char::isLetter).lowercase()
                var ru = 0
                var painted = 0
                for (r in rs) {
                    val box = Placement.read(r.id)
                    val n = refs.indexOfFirst { ref -> box.rect.contains((ref.x*ratio).toInt(),(ref.y*ratio).toInt()) }
                    if (n < 0 || r.code() != (if (lang == "tiny") "ja" else lang) || norm(r.source) != norm(refs[n].text)) continue
                    check(n !in order)
                    order.add(n)
                    val text = translated.blocks[r.id] ?: continue
                    if (text.none { it in 'А'..'я' }) continue
                    ru++
                    if (labels.any { it.box == box && it.layout.text.toString() == text } && !same(box.rect)) painted++
                }
                result.putString("metrics_$lang","primary=${primary.size} count=${refs.size} exact=$order ru=$ru drawn=$painted ocrMs=$ocr totalMs=$elapsed")
                result.putString("ru_$lang",translated.blocks.values.joinToString())
                check(order == refs.indices.toList() && ru == refs.size && translated.blocks.size == ru)
                check(painted == labels.size && painted > 0)
                check(translated.blocks.values.any { it.contains("дверь открыта",ignoreCase=true) })
                check(labels.any { it.layout.text.any { c -> c in 'А'..'я' } })
                if (lang == "tiny") check(primary.count { minOf(it.rect.width(),it.rect.height()) < 32 } >= 2)
                check(same(Rect(0,(1420*ratio).toInt(),page.width,page.height)))
                for (ref in refs.filterNot { it.safe }) {
                    val x = (ref.x*ratio).toInt()
                    val y = (ref.y*ratio).toInt()
                    val column = (lang == "tiny" || lang == "ja") && ref.y == 855
                    val dx = ((if (column) 94 else 266)*ratio).toInt()
                    val dy = ((if (column) 225 else 92)*ratio).toInt()
                    check(same(Rect(x-dx,y-dy,x+dx,y+dy))) { "Painted over textured artwork for $lang" }
                }
                page.recycle()
                output.recycle()
            }
        }
    } finally { pages.close() }
}
