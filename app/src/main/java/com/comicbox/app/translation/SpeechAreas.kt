package com.comicbox.app.translation

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.math.*

/** Coordinates refer to the oriented image, never to the screen or the pager. */
internal data class Area(val rect: Rect, val color: Int, val caption: Boolean, val vertical: Boolean,
    val lettering: Rect, val overlay: Boolean = true)

/**
 * Conservative fast path for flat balloons and caption boxes. An unbounded or
 * textured background must never be treated as permission to erase lettering.
 */
internal object SpeechAreas {
    suspend fun find(page: Bitmap): List<Area> {
        val scale = min(1.0, min(640.0 / page.width, 1200.0 / page.height))
        val w = max(1, (page.width * scale).roundToInt())
        val h = max(1, (page.height * scale).roundToInt())
        val small = Bitmap.createScaledBitmap(page, w, h, false)
        val pixels = IntArray(w*h)
        small.getPixels(pixels, 0, w, 0, 0, w, h)
        if (small !== page) small.recycle()
        val seen = BooleanArray(w*h)
        val queue = IntArray(w*h)
        val result = mutableListOf<Area>()
        for (start in pixels.indices) {
            if (start % (w*32) == 0) currentCoroutineContext().ensureActive()
            if (seen[start]) continue
            val color = pixels[start]
            var left = w
            var right = 0
            var top = h
            var bottom = 0
            var n = 1
            fun visit(i: Int) {
                if (!seen[i] && diff(pixels[i], color) <= 23) {
                    seen[i] = true
                    queue[n++] = i
                }
            }
            seen[start] = true
            queue[0] = start
            var head = 0
            while (head < n) {
                val i = queue[head++]
                val x = i % w
                val y = i / w
                left = min(left,x)
                right = max(right,x)
                top = min(top,y)
                bottom = max(bottom,y)
                if (x > 0) visit(i-1)
                if (x+1 < w) visit(i+1)
                if (y > 0) visit(i-w)
                if (y+1 < h) visit(i+w)
            }
            val bw = right-left+1
            val bh = bottom-top+1
            if (bw < 26 || bh < 16 || n < 180 || bw*bh > w*h*.32 || n < bw*bh*.32 ||
                left == 0 || top == 0 || right == w-1 || bottom == h-1) continue
            val lo = IntArray(bh) { bw }
            val hi = IntArray(bh)
            val up = IntArray(bw) { bh }
            val down = IntArray(bw)
            for (j in 0 until n) {
                val x = queue[j]%w-left
                val y = queue[j]/w-top
                lo[y] = min(lo[y],x)
                hi[y] = max(hi[y],x+1)
                up[x] = min(up[x],y)
                down[x] = max(down[x],y+1)
            }
            // Long chords recover balloon centers even when a tail extends past the ellipse.
            val rx = lo.indices.maxOf { hi[it]-lo[it] } / 2.0
            val ry = up.indices.maxOf { down[it]-up[it] } / 2.0
            val cx = lo.indices.filter { hi[it]-lo[it] >= rx*1.96 }.map { (hi[it]+lo[it])/2.0 }.average()
            val cy = up.indices.filter { down[it]-up[it] >= ry*1.96 }.map { (down[it]+up[it])/2.0 }.average()
            var filled = 0
            var ellipse = 0.0
            var intersection = 0.0
            for (y in lo.indices) {
                val radius = rx*sqrt(max(0.0,1.0-((y+.5-cy)/ry).pow(2)))
                filled += hi[y]-lo[y]
                ellipse += radius*2
                intersection += max(0.0,min(hi[y].toDouble(),cx+radius)-max(lo[y].toDouble(),cx-radius))
            }
            val caption = filled > bw*bh*.92
            if (!caption && intersection/(filled+ellipse-intersection) < .84) continue
            // Only admit interior ink. Keep a margin inside the component and reject drawings.
            val ink = Rect(bw,bh,0,0)
            var marks = 0
            for (y in 2 until bh-2) {
                for (x in lo[y]+2 until hi[y]-2) {
                    if (y < up[x]+2 || y >= down[x]-2) continue
                    if (!caption && ((x-cx)/rx).pow(2)+((y-cy)/ry).pow(2) > .91) continue
                    if (diff(pixels[(top+y)*w+left+x],color) < 70) continue
                    marks++
                    ink.left = min(ink.left,x)
                    ink.top = min(ink.top,y)
                    ink.right = max(ink.right,x+1)
                    ink.bottom = max(ink.bottom,y+1)
                }
            }
            if (marks < 18 || ink.width() < 7 || ink.height() < 6 ||
                marks !in (ink.width()*ink.height()*.025).toInt()..(ink.width()*ink.height()*.58).toInt()) continue
            val vertical = ink.height() > ink.width()*1.45
            val padded = Rect(ink)
            padded.inset(-2,-2)
            // Exclude any proposed rectangle crossing a border, corner, or tail.
            if ((padded.top until padded.bottom).any { y -> padded.left < lo[y] || padded.right > hi[y] }) continue
            if ((padded.left until padded.right).any { x -> padded.top < up[x] || padded.bottom > down[x] }) continue
            fun toPage(r: Rect) = Rect((left+r.left)*page.width/w, (top+r.top)*page.height/h,
                ceil((left+r.right).toDouble()*page.width/w).toInt(), ceil((top+r.bottom).toDouble()*page.height/h).toInt())
            val rect = toPage(padded)
            // Russian words run horizontally. Fit them in the clear middle of the balloon,
            // independently from the narrow column of ink that needs masking.
            val room = if (caption) Rect(3,3,bw-3,bh-3) else Rect(
                ceil(cx-rx*.82).toInt(),ceil(cy-ry*.44).toInt(),
                floor(cx+rx*.82).toInt(),floor(cy+ry*.44).toInt())
            val safe = room.left >= 0 && room.top >= 0 && room.right <= bw && room.bottom <= bh &&
                (room.top until room.bottom).all { y ->
                    (room.left until room.right).all { x ->
                        padded.contains(x,y) || diff(pixels[(top+y)*w+left+x],color) < 35
                    }
                }
            val lettering = if (safe && room.width() > padded.width()) toPage(room) else rect
            if (result.none { Rect.intersects(it.rect,rect) || Rect.intersects(it.lettering,lettering) }) {
                // A slow gradient can pass the component tolerance while a solid
                // rectangle across a tall column would still be clearly visible.
                val uniform = !vertical || (padded.top until padded.bottom step 3).all { y ->
                    listOf(padded.left,padded.right-1).all { x ->
                        diff(pixels[(top+y)*w+left+x],color) < 9
                    }
                }
                result.add(Area(rect,color,caption,vertical,lettering,uniform))
            }
            if (result.size >= 64) break
        }
        return result.sortedBy { it.rect.top }
    }

    // Thin tails and hand-drawn frames can break contour detection. Retain the text
    // for the transcript even if the margin is unsuitable for a mask.
    fun fromLines(page: Bitmap, boxes: List<Rect>): List<Area> {
        val bounds = Rect(0,0,page.width,page.height)
        val candidates = mutableListOf<Rect>()
        for (box in boxes.sortedBy { it.top }) {
            val r = Rect(box)
            if (!bounds.contains(r) || r.width() < 12 || r.height() < 9) continue
            val adjacent = candidates.lastOrNull { a ->
                val overlap = min(a.right,r.right)-max(a.left,r.left)
                overlap > min(a.width(),r.width())*.55 && r.top-a.bottom < min(a.height(),r.height())*.85 &&
                    (a.bottom > r.top || max(a.height(),r.height()) < max(a.width(),r.width()))
            }
            if (adjacent == null) candidates.add(r) else adjacent.union(r)
        }
        val result = mutableListOf<Area>()
        for (box in candidates) {
            val r = Rect(box).apply { inset(-3,-3) }
            val clipped = !bounds.contains(r)
            // Evidence touching the physical page edge remains readable. Never
            // infer permission to paint from a clipped margin.
            if (!r.intersect(bounds) || r.width()*r.height() > page.width*page.height/6 ||
                result.any { Rect.intersects(it.rect,r) }) continue
            val w = r.width()
            val h = r.height()
            val pixels = IntArray(w*h)
            page.getPixels(pixels,0,w,r.left,r.top,w,h)
            val samples = pixels.filterIndexed { i,_ -> i%5 == 0 }
            fun median(channel: (Int) -> Int) = samples.map(channel).sorted()[samples.size/2]
            val background = Color.rgb(median(Color::red),median(Color::green),median(Color::blue))
            val neutral = diff(background,Color.WHITE) <= 110 || diff(background,Color.BLACK) <= 85
            var dark = 0
            var border = 0
            var flat = 0
            var cleanEdge = 0
            for (i in pixels.indices) {
                if ((i%w == 0 || i%w == w-1 || i/w == 0 || i/w == h-1) && diff(background,pixels[i]) < 9) cleanEdge++
                if (diff(background,pixels[i]) < 22) flat++
                if (diff(background,pixels[i]) < 65) continue
                dark++
                if (i%w == 0 || i%w == w-1 || i/w == 0 || i/w == h-1) border++
            }
            // Text may be readable on gradients or halftones without being safe to erase.
            val mask = !clipped && neutral && dark in (w*h/30)..(w*h/2) && flat >= w*h*.58 && border <= (w+h)/40 &&
                cleanEdge >= (2*w+2*h-4)*.96
            val vertical = h > w*1.45
            result.add(Area(r,background,false,vertical,r,mask && !vertical))
        }
        return result
    }

    // Narrow vertical text sometimes disappears from ML Kit's whole-page blocks.
    // Find stacks of spaced, similarly sized ink bands in a small luminance image.
    suspend fun columns(page: Bitmap): List<Rect> {
        val scale = min(1.0,1000.0/max(page.width,page.height))
        val w = (page.width*scale).roundToInt().coerceAtLeast(1)
        val h = (page.height*scale).roundToInt().coerceAtLeast(1)
        val small = Bitmap.createScaledBitmap(page,w,h,true)
        val pixels = IntArray(w*h)
        small.getPixels(pixels,0,w,0,0,w,h)
        if (small !== page) small.recycle()
        val bands = mutableListOf<Rect>()
        var previous = emptyList<Rect>()
        for (y in 0 until h) {
            if (y%64 == 0) currentCoroutineContext().ensureActive()
            val row = mutableListOf<Rect>()
            var start = -1
            var end = -1
            for (x in 0..w) {
                if (x != w && Color.green(pixels[y*w+x]) < 105) {
                    if (start < 0) start = x
                    end = x
                } else if (start >= 0 && (x-end >= 5 || x == w)) {
                    if (end-start in 1..58) {
                        val existing = previous.firstOrNull { it.left <= end+2 && it.right >= start-2 }
                        val band = existing ?: Rect(start,y,end+1,y+1).also { bands.add(it) }
                        band.union(start,y,end+1,y+1)
                        row.add(band)
                    }
                    start = -1
                }
            }
            previous = row
            if (bands.size > 8000) return emptyList()
        }
        val glyphs = bands.filter { it.width() in 8..54 && it.height() in 6..60 && it.width().toDouble() in it.height()*.5..it.height()*2.2 }
        val stacks = mutableListOf<MutableList<Rect>>()
        for (glyph in glyphs) {
            val stack = stacks.lastOrNull { group ->
                val last = group.last()
                abs(last.centerX()-glyph.centerX()) < last.width()*.4 &&
                    glyph.top-last.bottom in 0..last.height() &&
                    glyph.width().toDouble() in last.width()*.55..last.width()*1.8
            }
            if (stack == null) stacks.add(mutableListOf(glyph)) else stack.add(glyph)
        }
        return stacks.filter { it.size >= 3 }.sortedByDescending { it.size }.take(8).mapNotNull { stack ->
            val box = Rect(stack.first())
            stack.forEach { box.union(it) }
            val padding = max(3,box.width()/4)
            box.inset(-padding,-padding)
            if (box.height() < box.width()*2 || !box.intersect(0,0,w,h)) null
            else {
                // Kana may have detached strokes, unlike a contiguous Han glyph.
                // Extend across those strokes until a blank gap or a panel edge.
                fun edge(start: Int, step: Int): Int {
                    var end = start
                    var y = start
                    while (y in 0 until h && abs(y-end) < box.width()*.75 && abs(y-start) < box.width()*5) {
                        val ink = (box.left until box.right).count { Color.green(pixels[y*w+it]) < 105 }
                        if (ink > box.width()*.86) break
                        if (ink >= 2) end = y
                        y += step
                    }
                    return if (end == start) end else (end+step*padding).coerceIn(0,h)
                }
                Rect(box.left*page.width/w,edge(box.top,-1)*page.height/h,
                    box.right*page.width/w,edge(box.bottom,1)*page.height/h)
            }
        }
    }

    private fun diff(a: Int,b: Int) = maxOf(abs(Color.red(a)-Color.red(b)),
        abs(Color.green(a)-Color.green(b)),abs(Color.blue(a)-Color.blue(b)))

    /** Normalize polarity on an OCR-only crop. The source always belongs to BookPages. */
    fun crop(page: Bitmap, area: Area): Bitmap {
        val r = area.rect
        val w = r.width()
        val h = r.height()
        val pixels = IntArray(w*h)
        page.getPixels(pixels,0,w,r.left,r.top,w,h)
        val histogram = IntArray(256)
        for (i in pixels.indices) {
            pixels[i] = diff(pixels[i],area.color)
            histogram[pixels[i]]++
        }
        val sum = histogram.indices.sumOf { it.toLong()*histogram[it] }
        var best = 0.0
        var left = 0
        var mass = 0L
        var threshold = 60
        for (k in histogram.indices) {
            left += histogram[k]
            mass += histogram[k].toLong()*k
            if (left == 0 || left == pixels.size) continue
            val right = pixels.size-left
            val score = left.toDouble()*right*(mass.toDouble()/left-(sum-mass).toDouble()/right).pow(2)
            if (score > best) { best = score; threshold = k }
        }
        for (i in pixels.indices) pixels[i] = if (pixels[i] > threshold.coerceIn(36,170)) Color.BLACK else Color.WHITE
        return Bitmap.createBitmap(w+32,h+32,Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.WHITE)
            setPixels(pixels,0,w,16,16,w,h)
        }
    }

    // Repack regularly spaced upright characters for horizontal OCR. Work on
    // the normalized copy only. Reject uneven lines and ambiguous segmentation.
    fun horizontalStrip(input: Bitmap): Pair<Bitmap,Int>? {
        val w = input.width-32
        val h = input.height-32
        if (w !in 12..220 || h < w*2 || h > 1800) return null
        val ink = IntArray(w*h)
        input.getPixels(ink,0,w,16,16,w,h)
        val spans = mutableListOf<IntRange>()
        var start = -1
        var end = -1
        for (y in 0 until h) {
            if ((0 until w).count { ink[it+y*w] == Color.BLACK } < max(2,w/30)) continue
            if (start >= 0 && y-end > max(3,w/7)) {
                spans.add(start..end)
                start = -1
            }
            if (start < 0) start = y
            end = y
        }
        if (start >= 0) spans.add(start..end)
        if (spans.size !in 3..24) return null
        val centers = spans.map { (it.first+it.last)/2 }
        val steps = centers.zipWithNext { a,b -> b-a }
        val pitch = steps.sorted()[steps.size/2]
        if (pitch < w*.58 || pitch > w*1.65 || steps.any { abs(it-pitch) > pitch*.28 }) return null
        val cell = max(w,pitch)
        if (cell*spans.size > 2000) return null
        val out = Bitmap.createBitmap(cell*spans.size+32,cell+32,Bitmap.Config.ARGB_8888)
        out.eraseColor(Color.WHITE)
        val canvas = android.graphics.Canvas(out)
        for ((i,span) in spans.withIndex()) {
            val rect = Rect(16,16+span.first,16+w,17+span.last)
            val target = Rect(rect).apply { offsetTo(16+cell*i+(cell-w)/2,16+(cell-height())/2) }
            canvas.drawBitmap(input,rect,target,null)
        }
        return out to spans.size
    }

    val sound = Regex("(?i)^(?:B+O+M+|B+A+M+|CR+A+SH+|POW+|BANG+|WHAM+|KABOOM+|THUD+|ド[オー]*ン|バン|ガーン|バーン|ズドン|쿵|쾅|砰|轰)[!.?！。…〜~\\s]*$")
    fun classify(area: Area, text: String): RegionKind = when {
        sound.matches(text.trim()) -> RegionKind.SFX
        text.count { it.isLetter() } < 2 || text.length > 1500 -> RegionKind.UNKNOWN
        area.caption -> RegionKind.CAPTION
        else -> RegionKind.DIALOGUE
    }
}
