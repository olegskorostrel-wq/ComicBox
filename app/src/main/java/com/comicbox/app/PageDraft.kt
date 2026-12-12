package com.comicbox.app

import androidx.compose.runtime.*
import com.comicbox.app.data.moved

/** Indexes in the UI refer to positions. Selection and undo refer to stable source pages. */
internal class PageDraft(private val initial: List<Int>, total: Int) {
    var order by mutableStateOf(initial)
        private set
    var hidden by mutableStateOf(run {
        val visible = initial.toHashSet()
        (0 until total).filterNot { it in visible }
    })
        private set
    var selected by mutableStateOf<Int?>(null)
    val changed get() = order != initial
    private val slots = mutableMapOf<Int, Int>()
    private val history = mutableStateListOf<Change>()
    val canUndo get() = history.isNotEmpty()

    // A negative position represents a hidden page. History never copies the entire book.
    private data class Change(val page: Int, val from: Int, val to: Int, val slot: Int?)

    fun move(from: Int, to: Int) {
        if (from != to && from in order.indices && to in order.indices) {
            apply(Change(order[from], from, to, null))
        }
    }

    fun hide(index: Int) {
        if (order.size > 1 && index in order.indices) apply(Change(order[index], index, -1, null))
    }

    fun restore(page: Int) {
        if (page !in hidden) return
        val slot = slots[page]
        val target = slot?.coerceAtMost(order.size) ?: order.indexOfFirst { it > page }.let {
            if (it == -1) order.size else it
        }
        apply(Change(page, -1, target, slot))
    }

    fun undo() {
        if (!canUndo) return
        val last = history.removeAt(history.lastIndex)
        apply(last.copy(from = last.to, to = last.from), undoing = true)
    }

    private fun apply(change: Change, undoing: Boolean = false) {
        val (page, from, to, slot) = change
        if (!undoing) history.add(change)
        when {
            to < 0 -> {
                order = order.toMutableList().apply { removeAt(from) }
                hidden = (hidden + page).sorted()
                if (undoing && slot == null) slots.remove(page) else slots[page] = slot ?: from
            }
            from < 0 -> {
                hidden = hidden - page
                slots.remove(page)
                order = order.toMutableList().apply { add(to, page) }
            }
            else -> order = order.moved(from, to)
        }
        selected = page.takeIf { to >= 0 }
    }
}
