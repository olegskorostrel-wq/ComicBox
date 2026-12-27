package com.comicbox.app.translation

import android.graphics.Bitmap
import android.graphics.Rect
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.math.*

internal const val OCR_SIDE = 2800

/** Collect text before deciding whether a contour is a safe background. Coordinates
 * always refer to the unmodified high resolution page, including for overlapping tiles. */
internal class PageScan(private val page: Bitmap) {
    val evidence = mutableMapOf<String,List<LocalTranslator.LineEvidence>>()

    suspend fun locate(scripts: List<String>, reader: (String) -> LocalTranslator): List<Area> {
        val scale = min(1f, 1600f/max(page.width,page.height))
        val overview = if (scale == 1f) page else Bitmap.createScaledBitmap(page,
            (page.width*scale).roundToInt().coerceAtLeast(1),(page.height*scale).roundToInt().coerceAtLeast(1),true)
        try {
            if (min(overview.width,overview.height) >= 32) for (code in scripts) {
                currentCoroutineContext().ensureActive()
                evidence[code] = reader(code).locate(overview).map { line ->
                    val b = line.box
                    line.copy(box=Rect(b.left*page.width/overview.width,b.top*page.height/overview.height,
                        ceil(b.right*page.width.toDouble()/overview.width).toInt(),
                        ceil(b.bottom*page.height.toDouble()/overview.height).toInt()))
                }
            }
        } finally { if (overview !== page) overview.recycle() }

        if (scale < .8f && min(page.width,page.height) >= 32) {
            // Refine in native pixels without retaining a pyramid. Use the strongest
            // scripts as search hints only; final language is checked on each crop.
            val hints = scripts.sortedByDescending { evidence[it].orEmpty().sumOf { r -> r.text.count(Char::isLetter) } }
                .filter { evidence[it]?.isNotEmpty() == true }.take(2).ifEmpty { scripts }
            val across = (page.width+1499)/1500
            val down = (page.height+1499)/1500
            for (row in 0 until down) for (col in 0 until across) {
                val r = Rect(col*page.width/across,row*page.height/down,(col+1)*page.width/across,(row+1)*page.height/down)
                r.inset(-96,-96)
                r.intersect(0,0,page.width,page.height)
                val tile = Bitmap.createBitmap(page,r.left,r.top,r.width(),r.height())
                try {
                    for (code in hints) {
                        currentCoroutineContext().ensureActive()
                        val extra = reader(code).locate(tile).filter {
                            val b = it.box
                            // Only discard truncation at interior tile seams.
                            (r.left == 0 || b.left > 4) && (r.top == 0 || b.top > 4) &&
                                (r.right == page.width || b.right < tile.width-4) &&
                                (r.bottom == page.height || b.bottom < tile.height-4)
                        }.map { it.copy(box=Rect(it.box).apply { offset(r.left,r.top) }) }
                        val all = evidence[code].orEmpty().toMutableList()
                        for (line in extra) {
                            val i = all.indexOfFirst { it.box.contains(line.box.centerX(),line.box.centerY()) ||
                                line.box.contains(it.box.centerX(),it.box.centerY()) }
                            if (i < 0) all.add(line)
                            else if (line.text.length >= all[i].text.length && line.confidence >= all[i].confidence) all[i] = line
                        }
                        evidence[code] = all.take(80)
                    }
                } finally { if (tile !== page) tile.recycle() }
            }
        }
        val primary = SpeechAreas.find(page)
        val lines = evidence.values.flatten().map { it.box }
        // A primary crop containing one glyph must not hide an entire sentence.
        fun covers(area: Area, box: Rect): Boolean {
            val rect = Rect(area.rect).apply { inset(-6,-6) }
            return rect.intersect(box) && rect.width()*rect.height() >= box.width()*box.height()*.82
        }
        val missed = lines.filter { box -> primary.none { covers(it,box) } }
        val recovered = SpeechAreas.fromLines(page,missed)
        val areas = primary.toMutableList()
        for (extra in recovered) {
            val partial = areas.filter { extra.rect.contains(it.rect.centerX(),it.rect.centerY()) &&
                (it.rect.width() < extra.rect.width()*.82 || it.rect.height() < extra.rect.height()*.72) }
            if (areas.any { it !in partial && Rect.intersects(it.rect,extra.rect) }) continue
            areas.removeAll(partial.toSet())
            areas.add(if (areas.any { Rect.intersects(it.lettering,extra.rect) }) extra.copy(overlay=false) else extra)
            if (areas.size >= 80) break
        }
        if ("ja" in scripts || "zh" in scripts) {
            val columns = SpeechAreas.columns(page)
            // Whole-page OCR may group several upright columns as one horizontal
            // rectangle or divide them into rows. Keep independent stacks instead.
            fun overlaps(a: Rect, b: Rect): Boolean {
                val part = Rect(a)
                return part.intersect(b) && part.width()*2 >= min(a.width(),b.width()) &&
                    part.height()*2 >= min(a.height(),b.height())
            }
            val replaced = areas.filter { area ->
                val hits = columns.filter { overlaps(area.rect,it) }
                hits.size >= 2 || hits.any { col ->
                    area.rect.height() < col.height()*.75 && col.contains(area.rect.centerX(),area.rect.centerY())
                }
            }
            areas.removeAll(replaced.toSet())
            for (box in columns) {
                if (areas.none { overlaps(it.rect,box) } && areas.size < 80) {
                    areas.add(Area(box,android.graphics.Color.WHITE,false,true,box,false))
                }
            }
        }
        // Top to bottom by row. Aligned manga columns are read from right to left.
        val pending = areas.sortedBy { it.rect.top }.toMutableList()
        val ordered = mutableListOf<Area>()
        while (pending.isNotEmpty()) {
            val first = pending.first()
            val row = pending.takeWhile { it.vertical == first.vertical &&
                it.rect.top-first.rect.top <= min(it.rect.height(),first.rect.height())*.6 }
            ordered.addAll(row.sortedBy { if (first.vertical) -it.rect.right else it.rect.left })
            pending.subList(0,row.size).clear()
        }
        return ordered
    }
}
