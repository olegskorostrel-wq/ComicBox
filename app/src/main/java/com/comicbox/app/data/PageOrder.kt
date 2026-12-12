package com.comicbox.app.data

internal fun validateOrder(pages: List<Int>, count: Int) {
    require(pages.isNotEmpty() && pages.all { it in 0 until count } && pages.toSet().size == pages.size)
}

// Follow the same image. If hidden, continue with the next surviving page in the old reading order.
internal fun readingPosition(before: List<Int>, position: Int, after: List<Int>): Int {
    val index = position.coerceIn(before.indices)
    val same = after.indexOf(before[index])
    if (same >= 0) return same
    val visible = after.toHashSet()
    for (i in index + 1..before.lastIndex) if (before[i] in visible) return after.indexOf(before[i])
    for (i in index - 1 downTo 0) if (before[i] in visible) return after.indexOf(before[i])
    return 0
}

internal fun List<Int>.moved(from: Int, to: Int): List<Int> =
    toMutableList().apply { add(to, removeAt(from)) }

// The source chapters stay fixed even when pages from them are interleaved by hand.
internal data class ChapterPosition(val first: Int, val last: Int, val count: Int)

internal fun List<BookPart>.chapterIndex(original: Int): Int =
    binarySearchBy(original) { it.start }.let { if (it >= 0) it else -it - 2 }

internal fun List<BookPart>.positions(order: List<Int>): List<ChapterPosition> {
    val first = IntArray(size) { -1 }
    val last = IntArray(size)
    val count = IntArray(size)
    order.forEachIndexed { index, original ->
        val part = chapterIndex(original)
        if (count[part]++ == 0) first[part] = index
        last[part] = index
    }
    return indices.map { ChapterPosition(first[it], last[it], count[it]) }
}
