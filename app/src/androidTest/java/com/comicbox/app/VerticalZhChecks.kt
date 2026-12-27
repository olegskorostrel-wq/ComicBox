package com.comicbox.app

import android.content.Context
import android.graphics.*
import android.os.Bundle
import com.comicbox.app.translation.*
import com.comicbox.app.ui.reader.*

/** Original text/geometry. Do not copy any user's comic. */
internal suspend fun verticalZhChecks(context:Context,result:Bundle) {
    val cases = listOf(
        listOf("清晨的天空","窗旁有一盆花","請把書放好"),
        listOf("我們去散步","河邊很安靜"),
        listOf("請稍等一下"),
        listOf("請看這片葉子","春天已經到了"))
    val failures = mutableListOf<String>()
    val file = java.io.File(context.getExternalFilesDir(null),"Neutral14.cbz")
    // The four self-contained cases run even without the private PNG set.
    // A fifth Android case reduces a two-column balloon to phone resolution.
    val count = if (file.exists()) 9 else 5
    for (number in 0 until count) {
        val small = number == count-1
        val idx = if (small) 1 else number%4
        val columns=cases[idx]
        var page = Bitmap.createBitmap(1200,1600,Bitmap.Config.ARGB_8888)
        val canvas = Canvas(page)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.shader = LinearGradient(0f,0f,1200f,1600f,0xff3d6c9e.toInt(),0xffb6768e.toInt(),Shader.TileMode.CLAMP)
        canvas.drawRect(0f,0f,1200f,1600f,paint)
        paint.shader = null
        // Uneven abstract backdrop, not a copied image.
        paint.color = 0xff5d7b76.toInt()
        for (i in 0..12) canvas.drawCircle(i*94f, (i%4)*420f+180f, 85f,paint)
        val cx = if(idx==3) 87f else 590f
        val cy = 740f
        val halfWidth = if(idx==3) 230f else maxOf(125f,columns.size*85f)
        val box=RectF(cx-halfWidth,cy-330f,cx+halfWidth,cy+330f)
        paint.shader=LinearGradient(box.left,box.top,box.right,box.bottom,0xaaffffff.toInt(),0xdde8eff8.toInt(),Shader.TileMode.CLAMP)
        canvas.drawOval(box,paint)
        paint.shader=null
        paint.textSize=58f;paint.textAlign=Paint.Align.CENTER
        paint.textLocale=java.util.Locale.forLanguageTag("zh-Hant")
        val expectedBoxes=mutableListOf<Rect>()
        for ((i,s) in columns.withIndex()) {
            val x=if(idx==3) 120f-i*85f else cx+((columns.size-1)/2f-i)*86f
            val top=cy-(s.length-1)*73f/2f
            expectedBoxes.add(Rect(maxOf(0,(x-34).toInt()),(top-34).toInt(),(x+34).toInt(),(top+(s.length-1)*73f+34).toInt()))
            for ((j,c) in s.withIndex()) {
                val y=top+j*73f-(paint.ascent()+paint.descent())/2
                paint.style=Paint.Style.STROKE;paint.strokeWidth=4f;paint.color=Color.WHITE
                canvas.drawText(c.toString(),x,y,paint)
                paint.style=Paint.Style.FILL;paint.color=Color.BLACK
                canvas.drawText(c.toString(),x,y,paint)
            }
        }
        if (small) {
            val full = page
            page = Bitmap.createScaledBitmap(full,720,960,true)
            full.recycle()
        } else if (number >= 4) {
            page.recycle()
            page=java.util.zip.ZipFile(file).use { zip ->
                zip.getInputStream(zip.getEntry("$idx.png")).use { BitmapFactory.decodeStream(it)!! }
            }
        }
        try {
            val fallback=SpeechAreas.columns(page)
            val coverage=expectedBoxes.map { expected -> fallback.maxOfOrNull { actual ->
                val intersection=Rect(actual)
                if(!intersection.intersect(expected)) 0f else intersection.width()*intersection.height().toFloat()/(expected.width()*expected.height())
            } ?: 0f }
            result.putString("fallback_$number",if(number < 4) coverage.toString() else fallback.joinToString { it.toShortString() })
            // Actual OCR/ID/translation/render gates independent for both modes.
            for (mode in listOf("zh",AUTO)) PageLanguages(mode).use { engine ->
                val rs=engine.recognize(page)
                val norm: (String)->String = { it.filter(Char::isLetter) }
                val accepted=rs.filter { it.kind==RegionKind.DIALOGUE || it.kind==RegionKind.CAPTION }
                val key = "${number}_$mode"
                result.putString("source_$key",rs.joinToString { "${Placement.read(it.id).rect.toShortString()}/${it.kind}/${it.code()}:${it.source}" })
                if (accepted.map { norm(it.source) } != columns) failures.add("order-$key")
                if (accepted.any { (it.code().ifEmpty { mode })!="zh" }) failures.add("lang-$key")
                val translated=engine.translate(rs)
                if (idx == 0) {
                    val caption=translated.blocks.values.elementAtOrNull(1).orEmpty().lowercase()
                    if ("окн" !in caption || "цвет" !in caption || "наводнен" in caption) failures.add("meaning-$key")
                }
                result.putString("translated_$key","ocr=${accepted.size} ru=${translated.blocks.size} drawn=${translated.labels().size} "+translated.blocks.values.joinToString())
                if (translated.blocks.size!=columns.size || translated.blocks.values.any { s -> s.none { it in 'А'..'я' || it=='Ё' || it=='ё' } }) failures.add("ru-$key")
                // Gradient fixture should stay transcript-only, not paint opaque rectangles.
                if (translated.labels().isNotEmpty()) failures.add("overlay-$key")
                if (translated.outsideText() != translated.blocks.values.toList()) failures.add("caption-$key")
                val copy=page.copy(Bitmap.Config.ARGB_8888,true)
                try { drawLabels(Canvas(copy),translated.labels(),page.width.toFloat(),page.height.toFloat());if (!copy.sameAs(page)) failures.add("pixels-$key") }
                finally { copy.recycle() }
            }
        }finally { page.recycle() }
    }
    check(failures.isEmpty()) { failures.joinToString() }
}
