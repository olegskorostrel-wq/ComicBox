package com.comicbox.app.ui.reader

import android.graphics.Bitmap
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import kotlinx.coroutines.delay
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.comicbox.app.BookMode
import com.comicbox.app.BookSession
import com.comicbox.app.R
import com.comicbox.app.data.BookPages
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import net.engawapg.lib.zoomable.ZoomState
import net.engawapg.lib.zoomable.rememberZoomState
import net.engawapg.lib.zoomable.zoomable
import net.engawapg.lib.zoomable.ScrollGesturePropagation
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BookScreen(
    session: BookSession, busy: Boolean, onBack: () -> Unit,
    onSave: (Set<Int>) -> Unit, onCover: (Int) -> Unit, onProgress: (String, Int) -> Unit,
    onSavePages: (Set<Int>) -> Unit
) {
    var excluded by rememberSaveable(session.comic.id, session.mode) {
        mutableStateOf(if (session.mode == BookMode.EDIT_PAGES) {
            val visible = session.comic.pageMap.toHashSet()
            (0 until session.pages.count).filterNot { it in visible }
        } else emptyList<Int>())
    }
    val isReader = session.mode == BookMode.READER
    val isEdit = session.mode == BookMode.EDIT_PAGES
    val isTrim = session.mode == BookMode.TRIM || isEdit
    if (isReader) {
        ReaderContent(session, Modifier.fillMaxSize(), onProgress, onBack)
        return
    }
    fun savePages(selection: Set<Int>) { if (isEdit) onSavePages(selection) else onSave(selection) }
    Scaffold(topBar = {
        TopAppBar(title = { Text(if (session.target != null) stringResource(R.string.add_chapter)
            else if (isEdit) stringResource(R.string.edit_pages) else if (isTrim) stringResource(R.string.trim_title)
            else if (isReader) session.comic.title else stringResource(R.string.cover_from_book)) },
            navigationIcon = { TextButton(onClick = onBack, enabled = !busy) { Text(stringResource(R.string.back)) } })
    }, bottomBar = {
        if (isTrim) {
            Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(stringResource(R.string.pages_remaining, session.pages.count - excluded.size, session.pages.count))
                Button(onClick = { savePages(excluded.toSet()) }, enabled = !busy && excluded.size < session.pages.count) {
                    Text(if (session.target != null) stringResource(R.string.append_selected, session.pages.count - excluded.size)
                        else stringResource(R.string.save_without_selected))
                }
                if (session.target == null) {
                    TextButton(onClick = { savePages(emptySet()) }, enabled = !busy) { Text(stringResource(R.string.keep_all)) }
                }
            }
        }
    }) { padding ->
        if (isReader) {
            ReaderContent(session, Modifier.fillMaxSize().padding(padding), onProgress, onBack)
        } else {
            Column(Modifier.fillMaxSize().padding(padding)) {
                Text(if (session.target != null) stringResource(R.string.append_preview, session.target.title)
                    else stringResource(if (isEdit) R.string.edit_pages_hint else if (isTrim) R.string.trim_hint else R.string.cover_page_hint),
                    Modifier.padding(12.dp), maxLines = 3, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                LazyVerticalGrid(GridCells.Fixed(4), contentPadding = PaddingValues(8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items((0 until session.pages.count).toList(), key = { it }) { index ->
                        val selected = index in excluded
                        Column(Modifier.clickable(enabled = !busy) {
                            if (isTrim) excluded = if (selected) excluded - index else excluded + index else onCover(index)
                        }, horizontalAlignment = Alignment.CenterHorizontally) {
                            PageImage(session.pages, index, 200, ContentScale.Crop,
                                Modifier.fillMaxWidth().aspectRatio(3f / 4).alpha(if (selected) .4f else 1f))
                            Text(stringResource(R.string.page_number, index + 1),
                                textDecoration = if (selected) TextDecoration.LineThrough else TextDecoration.None)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ReaderContent(session: BookSession, modifier: Modifier, onProgress: (String, Int) -> Unit, onBack: () -> Unit) {
    val count = session.comic.pageMap.size
    val pager = rememberPagerState(initialPage = session.comic.lastPos.coerceIn(0 until count)) { count }
    val scope = rememberCoroutineScope()
    var zoomScale by remember { mutableFloatStateOf(1f) }
    var resetZoom by remember { mutableIntStateOf(0) }
    var showJump by rememberSaveable { mutableStateOf(false) }
    var showChapters by rememberSaveable { mutableStateOf(false) }
    var pageInput by rememberSaveable { mutableStateOf("") }
    var sliderValue by remember { mutableFloatStateOf(pager.currentPage + 1f) }
    var dragging by remember { mutableStateOf(false) }
    var panels by rememberSaveable { mutableStateOf(true) }
    var interaction by remember { mutableIntStateOf(0) }
    val thumbnails = rememberLazyListState()
    LaunchedEffect(pager.currentPage, panels) {
        if (panels) thumbnails.scrollToItem(pager.currentPage)
    }
    LaunchedEffect(panels, interaction, dragging, showJump, showChapters) {
        if (panels && !dragging && !showJump && !showChapters) { delay(3000); panels = false }
    }
    val configuration = LocalConfiguration.current
    val pageSize = (maxOf(configuration.screenWidthDp, configuration.screenHeightDp) * LocalDensity.current.density).roundToInt().coerceIn(600, 4000)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val currentPosition by rememberUpdatedState(pager.currentPage)
    val progressCallback by rememberUpdatedState(onProgress)
    DisposableEffect(lifecycle, session.comic.id) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) progressCallback(session.comic.id, currentPosition)
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            progressCallback(session.comic.id, currentPosition)
        }
    }
    LaunchedEffect(pager, session.comic.id) {
        snapshotFlow { pager.settledPage }.distinctUntilChanged().collect { onProgress(session.comic.id, it) }
    }
    LaunchedEffect(pager.currentPage, dragging) {
        if (!dragging) sliderValue = pager.currentPage + 1f
    }
    fun jump(position: Int) {
        scope.launch {
            resetZoom++
            pager.scrollToPage(position.coerceIn(0 until count))
            zoomScale = 1f
            dragging = false
        }
    }
    val jumpLabel = stringResource(R.string.go_to_page)
    val sliderLabel = stringResource(R.string.page_slider)
    Box(modifier.background(Color(0xFF121212))) {
        HorizontalPager(pager, Modifier.fillMaxSize().clipToBounds(),
            userScrollEnabled = zoomScale <= 1.01f, beyondViewportPageCount = 1,
            key = { session.comic.pageMap[it] }) { position ->
            val zoom = rememberZoomState(maxScale = 4f)
            val active = position == pager.currentPage
            LaunchedEffect(active, resetZoom) { zoom.reset() }
            LaunchedEffect(active, zoom) {
                if (active) snapshotFlow { zoom.scale }.collect { zoomScale = it }
            }
            PageImage(session.pages, session.comic.pageMap[position], pageSize, ContentScale.Fit,
                Modifier.fillMaxSize().clipToBounds(), zoom, onTap = { fraction ->
                    interaction++
                    if (zoom.scale <= 1.01f && fraction < .35f) jump(pager.currentPage - 1)
                    else if (zoom.scale <= 1.01f && fraction > .65f) jump(pager.currentPage + 1)
                    else panels = !panels
                })
        }
        AnimatedVisibility(panels, Modifier.align(Alignment.TopCenter)) {
            Row(Modifier.fillMaxWidth().background(Color(0xCC121212)).statusBarsPadding().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onBack) { Text(stringResource(R.string.back)) }
                Text(session.comic.title, maxLines = 1, modifier = Modifier.weight(1f), overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                if (session.pages.parts.size > 1) {
                    TextButton(onClick = { showChapters = true }) { Text(stringResource(R.string.chapters_list)) }
                }
            }
        }
        AnimatedVisibility(panels, Modifier.align(Alignment.BottomCenter)) {
        Column(Modifier.fillMaxWidth().background(Color(0xCC121212)).navigationBarsPadding().padding(horizontal = 16.dp)) {
            LazyRow(state = thumbnails, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                itemsIndexed(session.comic.pageMap, key = { _, original -> original }) { position, original ->
                    PageImage(session.pages, original, 100, ContentScale.Fit,
                        Modifier.width(48.dp).height(64.dp).alpha(if (position == pager.currentPage) 1f else .5f)
                            .clickable { interaction++; jump(position) })
                }
            }
            if (count > 1) {
                Slider(value = sliderValue, onValueChange = { interaction++; dragging = true; sliderValue = it },
                    onValueChangeFinished = { jump(sliderValue.roundToInt() - 1) }, valueRange = 1f..count.toFloat(),
                    modifier = Modifier.fillMaxWidth().semantics { contentDescription = sliderLabel })
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { pageInput = (pager.currentPage + 1).toString(); showJump = true },
                    modifier = Modifier.semantics { contentDescription = jumpLabel }) {
                    Text(stringResource(R.string.page_position, if (dragging) sliderValue.roundToInt() else pager.currentPage + 1, count))
                }
                if (zoomScale > 1.01f) {
                    TextButton(onClick = { resetZoom++ }) { Text(stringResource(R.string.reset_zoom)) }
                }
            }
        }
    }
    }
    if (showChapters) {
        val map = session.comic.pageMap
        val parts = session.pages.parts
        val active = parts.indexOfLast { it.start <= map[pager.currentPage] }.coerceAtLeast(0)
        val list = rememberLazyListState(initialFirstVisibleItemIndex = active)
        AlertDialog(onDismissRequest = { showChapters = false },
            title = { Text(stringResource(R.string.chapters_list)) },
            text = {
                LazyColumn(state = list, modifier = Modifier.fillMaxWidth().heightIn(max = 400.dp)) {
                    items(parts.size) { index ->
                        val part = parts[index]
                        val first = map.binarySearch(part.start).let { if (it < 0) it.inv() else it }
                        val end = map.binarySearch(part.start + part.count).let { if (it < 0) it.inv() else it }
                        if (first < end) {
                            Column(Modifier.fillMaxWidth().clickable { showChapters = false; jump(first) }.padding(vertical = 12.dp)) {
                                Text(stringResource(R.string.part_number, index + 1), style = MaterialTheme.typography.titleMedium,
                                    color = if (index == active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
                                if (part.title.isNotBlank()) Text(part.title, maxLines = 2,
                                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                                Text(stringResource(R.string.part_pages, first + 1, end), style = MaterialTheme.typography.bodySmall)
                            }
                            HorizontalDivider()
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showChapters = false }) { Text(stringResource(R.string.close)) } })
    }
    if (showJump) {
        val target = pageInput.toIntOrNull()
        val valid = target != null && target in 1..count
        val go: () -> Unit = {
            if (valid) { showJump = false; jump(checkNotNull(target) - 1) }
        }
        AlertDialog(onDismissRequest = { showJump = false }, title = { Text(jumpLabel) },
            text = {
                OutlinedTextField(pageInput, { pageInput = it.filter(Char::isDigit).take(7) }, singleLine = true,
                    label = { Text(stringResource(R.string.page_input)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Go),
                    keyboardActions = KeyboardActions(onGo = { go() }), isError = !valid,
                    supportingText = { Text(stringResource(R.string.page_range, count)) })
            }, confirmButton = { TextButton(onClick = go, enabled = valid) { Text(stringResource(R.string.go)) } },
            dismissButton = { TextButton(onClick = { showJump = false }) { Text(stringResource(R.string.cancel)) } })
    }
}

@Composable
private fun PageImage(pages: BookPages, index: Int, size: Int, scale: ContentScale, modifier: Modifier, zoom: ZoomState? = null, onTap: ((Float) -> Unit)? = null) {
    var layoutWidth by remember { mutableFloatStateOf(1f) }
    var retry by remember(pages, index) { mutableIntStateOf(0) }
    val result by produceState<Result<Bitmap>?>(null, pages, index, size, retry) {
        value = null
        value = try { Result.success(pages.image(index, size, shortSide = size <= 600)) }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { Result.failure(e) }
    }
    val panelsLabel = stringResource(R.string.reader_panels)
    val accessible = if (zoom == null) modifier else modifier.semantics {
        onClick(label = panelsLabel) { onTap?.invoke(.5f); true }
    }
    Box(accessible, contentAlignment = Alignment.Center) {
        val image = result?.getOrNull()
        LaunchedEffect(image, zoom) {
            if (image != null) zoom?.setContentSize(Size(image.width.toFloat(), image.height.toFloat()))
        }
        when {
            image != null -> Image(image.asImageBitmap(), stringResource(R.string.page_number, index + 1),
                Modifier.fillMaxSize().onSizeChanged { layoutWidth = it.width.toFloat().coerceAtLeast(1f) }.then(if (zoom == null) Modifier else Modifier.zoomable(
                    zoomState = zoom, scrollGesturePropagation = ScrollGesturePropagation.NotZoomed,
                    onTap = { position -> onTap?.invoke(position.x / layoutWidth) },
                    onDoubleTap = { position ->
                        if (zoom.scale > 1.01f) zoom.reset() else zoom.changeScale(2.5f, position)
                    })), contentScale = scale)
            result == null -> CircularProgressIndicator(Modifier.size(24.dp))
            else -> TextButton(onClick = { retry++ }) { Text(stringResource(R.string.page_retry)) }
        }
    }
}
