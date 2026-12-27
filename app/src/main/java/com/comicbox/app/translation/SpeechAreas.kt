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
                result.add(Area(rect,color,caption,vertical,lettering))
            }
            if (result.size >= 64) break
        }
        return result.sortedBy { it.rect.top }
    }

    // Thin tails and hand-drawn frames can break contour detection. Recover only blocks
    // with a mostly uniform margin. Never cover a drawing on OCR evidence alone.
    fun fromLines(page: Bitmap, boxes: List<Rect>): List<Area> {
        val bounds = Rect(0,0,page.width,page.height)
        val candidates = mutableListOf<Rect>()
        for (box in boxes.sortedBy { it.top }) {
            val r = Rect(box)
            if (!bounds.contains(r) || r.width() < 12 || r.height() < 9) continue
            val adjacent = candidates.lastOrNull { a ->
                val overlap = min(a.right,r.right)-max(a.left,r.left)
                overlap > min(a.width(),r.width())*.55 && r.top-a.bottom < min(a.height(),r.height())*.85
            }
            if (adjacent == null) candidates.add(r) else adjacent.union(r)
        }
        val result = mutableListOf<Area>()
        for (box in candidates) {
            val r = Rect(box).apply { inset(-3,-3) }
            if (!bounds.contains(r) || r.width()*r.height() > page.width*page.height/6 ||
                result.any { Rect.intersects(it.rect,r) }) continue
            val w = r.width()
            val h = r.height()
            val pixels = IntArray(w*h)
            page.getPixels(pixels,0,w,r.left,r.top,w,h)
            val samples = pixels.filterIndexed { i,_ -> i%5 == 0 }
            fun median(channel: (Int) -> Int) = samples.map(channel).sorted()[samples.size/2]
            val background = Color.rgb(median(Color::red),median(Color::green),median(Color::blue))
            if (diff(background,Color.WHITE) > 110 && diff(background,Color.BLACK) > 85) continue
            var dark = 0
            var border = 0
            var flat = 0
            for (i in pixels.indices) {
                if (diff(background,pixels[i]) < 22) flat++
                if (diff(background,pixels[i]) < 65) continue
                dark++
                if (i%w == 0 || i%w == w-1 || i/w == 0 || i/w == h-1) border++
            }
            if (flat < w*h*.38 || dark !in (w*h/30)..(w*h/2)) continue
            // The transcript can still show a line touching a contour, with no paint on the artwork.
            result.add(Area(r,background,false,h > w*1.45,r,flat >= w*h*.58 && border <= (w+h)/40))
        }
        return result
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

    private val sound = Regex("(?i)^(?:B+O+M+|B+A+M+|CR+A+SH+|POW+|BANG+|WHAM+|KABOOM+|THUD+|ド[オー]*ン|バン|ガーン|バーン|ズドン|쿵|쾅|砰|轰)[!.?！。…〜~\\s]*$")
    fun classify(area: Area, text: String): RegionKind = when {
        sound.matches(text.trim()) -> RegionKind.SFX
        text.count { it.isLetter() } < 2 || text.length > 1500 -> RegionKind.UNKNOWN
        area.caption -> RegionKind.CAPTION
        else -> RegionKind.DIALOGUE
    }
}
