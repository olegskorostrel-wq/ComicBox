package com.comicbox.app.ui.reader

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.comicbox.app.BookMode
import com.comicbox.app.BookSession
import com.comicbox.app.R
import com.comicbox.app.data.moved
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private enum class Symbol(val path: String) {
    Back("M20 12H4 M11 5L4 12L11 19"),
    Undo("M9 5L4 10L9 15 M4 10H14C22 10 22 20 14 20H11"),
    Prev("M15 5L8 12L15 19"), Next("M9 5L16 12L9 19"),
    End("M5 6L12 13L19 6 M5 18H19"), Start("M5 18L12 11L19 18 M5 6H19"),
    Edit("M4 20L5 15L16 4L20 8L9 19Z M13 7L17 11"),
    Hide("M3 3L21 21 M10 5C16 4 20 8 22 12L19 16 M6 6L2 12C6 19 12 21 17 18 M9 9Q7 16 15 15")
}

@Composable
private fun Glyph(symbol: Symbol, label: Int? = null) {
    val path = remember(symbol) { PathParser().parsePathString(symbol.path).toPath() }
    val color = LocalContentColor.current
    val description = label?.let { stringResource(it) }
    Canvas(Modifier.size(22.dp).semantics { if (description != null) contentDescription = description }) {
        scale(size.width / 24f, pivot = Offset.Zero) {
            drawPath(path, color, style = Stroke(2f, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}

@Composable
internal fun PageEditor(session: BookSession, busy: Boolean, back: () -> Unit, save: (List<Int>) -> Unit) {
    val draft = session.draft
    val editing = session.mode == BookMode.EDIT_PAGES
    val order = draft.order
    val index = draft.selected?.let(order::indexOf) ?: -1
    val scope = rememberCoroutineScope()
    val grid = rememberLazyGridState()
    val hiddenGrid = rememberLazyGridState()
    var hidden by rememberSaveable { mutableStateOf(false) }
    var number by rememberSaveable { mutableStateOf(false) }
    var leave by rememberSaveable { mutableStateOf(false) }
    fun exit() { if (draft.changed) leave = true else back() }
    BackHandler(enabled = !busy) { exit() }
    fun reveal(position: Int) {
        hidden = false
        if (position < 0) return
        scope.launch {
            withFrameNanos { }
            val item = grid.layoutInfo.visibleItemsInfo.find { it.index == position }
            if (item == null || item.offset.y < 0 || item.offset.y + item.size.height > grid.layoutInfo.viewportEndOffset) {
                grid.scrollToItem(position, -grid.layoutInfo.viewportSize.height / 4)
            }
        }
    }
    fun move(to: Int) {
        draft.move(index, to)
        reveal(to)
    }
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxSize().systemBarsPadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = ::exit, enabled = !busy) { Glyph(Symbol.Back, R.string.back) }
            Column(Modifier.weight(1f).padding(horizontal = 4.dp)) {
                Text(stringResource(if (session.target != null) R.string.add_chapter else R.string.order_title),
                    style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                Text(if (session.target != null) stringResource(R.string.chapter_destination, session.target.title)
                    else session.comic.title, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            IconButton(onClick = {
                draft.undo()
                reveal(draft.selected?.let(draft.order::indexOf) ?: -1)
            }, enabled = !busy && draft.canUndo) { Glyph(Symbol.Undo, R.string.order_undo) }
        }
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 6.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).clip(RoundedCornerShape(14.dp)).background(colors.surface).padding(4.dp)) {
                for (tab in listOf(false, true)) {
                    val active = tab == hidden
                    val enabled = !busy && (!tab || draft.hidden.isNotEmpty())
                    Box(Modifier.weight(1f).clip(RoundedCornerShape(11.dp))
                        .background(if (active) colors.primary.copy(alpha = .15f) else Color.Transparent)
                        .semantics { selected = active }
                        .clickable(enabled = enabled) { hidden = tab }.heightIn(min = 40.dp),
                        contentAlignment = Alignment.Center) {
                        Text(if (tab) stringResource(R.string.order_hidden, draft.hidden.size)
                            else stringResource(R.string.order_visible, order.size),
                            color = if (active) colors.primary else colors.onSurfaceVariant,
                            style = MaterialTheme.typography.labelLarge)
                    }
                }
            }
            val current = if (hidden) hiddenGrid else grid
            val end = current.canScrollForward
            IconButton(onClick = {
                scope.launch { current.scrollToItem(if (end) current.layoutInfo.totalItemsCount - 1 else 0) }
            }, enabled = !busy && (end || current.canScrollBackward)) {
                if (end) Glyph(Symbol.End, R.string.order_end) else Glyph(Symbol.Start, R.string.order_start)
            }
        }
        EditorGrid(session, if (hidden) hiddenGrid else grid, hidden, busy, Modifier.weight(1f)) { page ->
            draft.restore(page)
            reveal(draft.order.indexOf(page))
        }
        Surface(color = colors.surface, shape = RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp)) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)) {
                if (!hidden && index >= 0) {
                    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
                        IconButton({ move(index - 1) }, enabled = !busy && index > 0) { Glyph(Symbol.Prev, R.string.order_prev) }
                        Surface(onClick = { number = true }, enabled = !busy, shape = RoundedCornerShape(14.dp),
                            color = colors.primary.copy(alpha = .13f), contentColor = colors.primary,
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                            Row(horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                                Text(stringResource(R.string.order_number, index + 1), fontWeight = FontWeight.Bold)
                                Spacer(Modifier.width(6.dp))
                                Glyph(Symbol.Edit, R.string.order_move)
                            }
                        }
                        IconButton({ move(index + 1) }, enabled = !busy && index < order.lastIndex) { Glyph(Symbol.Next, R.string.order_next) }
                        TextButton({ draft.hide(index) }, enabled = !busy && order.size > 1) {
                            Glyph(Symbol.Hide)
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.order_hide))
                        }
                    }
                } else Box(Modifier.fillMaxWidth().heightIn(min = 56.dp), contentAlignment = Alignment.CenterStart) {
                    Text(stringResource(if (hidden) R.string.order_restore else R.string.order_hint),
                        style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                }
                Spacer(Modifier.height(8.dp))
                Button(onClick = { save(order) }, enabled = !busy && (!editing || draft.changed),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp), shape = RoundedCornerShape(15.dp)) {
                    Text(stringResource(when {
                        editing -> R.string.order_save
                        session.target != null -> R.string.append_selected
                        else -> R.string.order_import
                    }, order.size), fontWeight = FontWeight.Bold)
                }
            }
        }
    }
    if (number && index >= 0) NumberDialog(index, order.size, { number = false }) { number = false; move(it) }
    if (leave) AlertDialog(onDismissRequest = { leave = false },
        title = { Text(stringResource(R.string.order_confirm)) },
        confirmButton = { TextButton(onClick = back) { Text(stringResource(R.string.order_leave)) } },
        dismissButton = { TextButton(onClick = { leave = false }) { Text(stringResource(R.string.cancel)) } })
}

@Composable
private fun NumberDialog(index: Int, count: Int, dismiss: () -> Unit, move: (Int) -> Unit) {
    var value by rememberSaveable { mutableStateOf("") }
    val target = value.toIntOrNull() ?: 0
    val valid = target in 1..count
    val focus = remember { androidx.compose.ui.focus.FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    AlertDialog(onDismissRequest = dismiss, title = { Text(stringResource(R.string.order_move_title, index + 1)) },
        text = {
            OutlinedTextField(value, { if (it.all(Char::isDigit) && it.length <= 9) value = it },
                modifier = Modifier.fillMaxWidth().focusRequester(focus),
                singleLine = true, label = { Text(stringResource(R.string.page_input)) },
                supportingText = { Text(stringResource(R.string.page_range, count)) },
                isError = value.isNotBlank() && !valid,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { if (valid) move(target - 1) }))
        },
        confirmButton = { TextButton({ move(target - 1) }, enabled = valid) { Text(stringResource(R.string.order_move_ok)) } },
        dismissButton = { TextButton(dismiss) { Text(stringResource(R.string.cancel)) } })
}

@Composable
private fun EditorGrid(session: BookSession, grid: LazyGridState, hidden: Boolean, busy: Boolean,
    modifier: Modifier, restore: (Int) -> Unit) {
    val draft = session.draft
    val pages = if (hidden) draft.hidden else draft.order
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current
    val edge = with(density) { 56.dp.toPx() }
    var start by remember(grid) { mutableIntStateOf(-1) }
    var destination by remember(grid) { mutableIntStateOf(-1) }
    var finger by remember(grid) { mutableStateOf(Offset.Zero) }
    var grab by remember(grid) { mutableStateOf(Offset.Zero) }
    var width by remember(grid) { mutableIntStateOf(0) }
    val displayed = remember(pages, start, destination) {
        if (start in pages.indices && destination in pages.indices) pages.moved(start, destination) else pages
    }
    fun hit(p: Offset) = grid.layoutInfo.visibleItemsInfo.firstOrNull {
        p.x >= it.offset.x && p.x < it.offset.x + it.size.width &&
            p.y >= it.offset.y && p.y < it.offset.y + it.size.height
    }
    fun hover() {
        val p = finger.copy(y = finger.y.coerceIn(1f, (grid.layoutInfo.viewportSize.height - 2).coerceAtLeast(1).toFloat()))
        val next = hit(p)?.index ?: return
        if (destination != next && next in draft.order.indices) {
            // Keep the viewport still if the first visible item's stable key moves.
            grid.requestScrollToItem(grid.firstVisibleItemIndex, grid.firstVisibleItemScrollOffset)
            destination = next
        }
    }
    LaunchedEffect(grid, start) {
        if (start < 0) return@LaunchedEffect
        while (true) {
            delay(16)
            val delta = when {
                finger.y < edge -> finger.y - edge
                finger.y > grid.layoutInfo.viewportSize.height - edge -> finger.y - grid.layoutInfo.viewportSize.height + edge
                else -> 0f
            }
            if (delta != 0f && grid.scrollBy(delta.coerceIn(-edge, edge) * .17f) != 0f) hover()
        }
    }
    val drag = if (hidden || busy) Modifier else Modifier.pointerInput(grid, session) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val press = awaitLongPressOrCancellation(down.id) ?: return@awaitEachGesture
            val item = hit(press.position) ?: return@awaitEachGesture
            if (draft.order.getOrNull(item.index) != item.key) return@awaitEachGesture
            start = item.index
            destination = item.index
            draft.selected = item.key as Int
            finger = press.position
            grab = finger - Offset(item.offset.x.toFloat(), item.offset.y.toFloat())
            width = item.size.width
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            try {
                // Claim vertical motion before the grid's scroll detector after a long press.
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val change = event.changes.singleOrNull { it.id == press.id } ?: break
                    if (change.isConsumed || event.changes.size > 1) break
                    val released = change.changedToUp()
                    change.consume()
                    finger = change.position
                    hover()
                    if (released) {
                        draft.move(start, destination)
                        break
                    }
                    if (!change.pressed) break
                }
            } finally { start = -1 }
        }
    }
    Box(modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background).clipToBounds()) {
        LazyVerticalGrid(GridCells.Adaptive(98.dp), state = grid, userScrollEnabled = start < 0,
            modifier = Modifier.fillMaxSize().then(drag),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            itemsIndexed(displayed, key = { _, original -> original }) { index, original ->
                val active = !hidden && draft.selected == original
                val label = stringResource(R.string.order_access, index + 1, original + 1)
                val cell = Modifier.animateItem().fillMaxWidth().aspectRatio(.74f)
                    .clip(RoundedCornerShape(12.dp)).clickable(enabled = !busy) {
                        if (hidden) restore(original) else draft.selected = if (active) null else original
                    }.clearAndSetSemantics { contentDescription = label; selected = active }
                if (start >= 0 && destination == index) {
                    Box(cell.background(MaterialTheme.colorScheme.primary.copy(alpha = .14f))
                        .border(2.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(12.dp)))
                } else {
                    PageTile(session, original, if (hidden) original + 1 else index + 1, active, cell)
                }
            }
        }
        if (start in pages.indices) {
            PageTile(session, pages[start], destination + 1, true,
                Modifier.offset { IntOffset((finger.x - grab.x).roundToInt(), (finger.y - grab.y).roundToInt()) }
                    .width(with(density) { width.toDp() }).aspectRatio(.74f))
        }
    }
}

@Composable
private fun PageTile(session: BookSession, original: Int, number: Int, active: Boolean, modifier: Modifier) {
    val shape = RoundedCornerShape(12.dp)
    val colors = MaterialTheme.colorScheme
    Box(modifier.clip(shape).background(colors.surface)
        .then(if (active) Modifier.border(3.dp, colors.primary, shape) else Modifier)) {
        PageImage(session.pages, original, 320, ContentScale.Fit, Modifier.fillMaxSize())
        Box(Modifier.padding(6.dp).clip(RoundedCornerShape(8.dp))
            .background(if (active) colors.primary else Color.Black.copy(alpha = .8f))
            .defaultMinSize(minWidth = 28.dp).padding(horizontal = 7.dp, vertical = 3.dp),
            contentAlignment = Alignment.Center) {
            Text(number.toString(), color = if (active) colors.onPrimary else Color.White,
                style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
        }
    }
}
