package com.comicbox.app.ui.library

import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.comicbox.app.R
import com.comicbox.app.data.Comic
import com.comicbox.app.data.ComicRepository
import com.comicbox.app.data.LibrarySort
import com.comicbox.app.data.ProgressMode

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun LibraryScreen(
    comics: List<Comic>, repository: ComicRepository, enabled: Boolean, onLink: () -> Unit,
    onImport: () -> Unit, onAddChapter: (Comic) -> Unit, onOpen: (Comic) -> Unit, onGalleryCover: (Comic) -> Unit,
    onPageCover: (Comic) -> Unit, onResetCover: (Comic) -> Unit,
    onRename: (Comic, String) -> Unit, onDelete: (Comic) -> Unit, onAbout: () -> Unit,
    onEditPages: (Comic) -> Unit, onExport: (Comic) -> Unit, onPhotos: () -> Unit,
    sort: LibrarySort, onSort: (LibrarySort) -> Unit, tracksProgress: (String) -> Boolean,
    progressOverrides: Map<String, ProgressMode>, onBookProgress: (String, ProgressMode) -> Unit
) {
    var sortExpanded by remember { mutableStateOf(false) }
    var trackingId by rememberSaveable { mutableStateOf<String?>(null) }
    var menuId by rememberSaveable { mutableStateOf<String?>(null) }
    var renameId by rememberSaveable { mutableStateOf<String?>(null) }
    var deleteId by rememberSaveable { mutableStateOf<String?>(null) }
    var newTitle by rememberSaveable { mutableStateOf("") }
    var search by rememberSaveable { mutableStateOf("") }
    Scaffold(topBar = {
        TopAppBar(title = { Text(stringResource(R.string.app_name)) }, actions = {
            TextButton(onClick = onLink, enabled = enabled) { Text(stringResource(R.string.link_open)) }
            TextButton(onClick = onAbout, enabled = enabled) { Text(stringResource(R.string.about_title)) }
        })
    }, bottomBar = {
        Row(Modifier.fillMaxWidth().navigationBarsPadding().padding(12.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
            Button(onClick = onImport, enabled = enabled) { Text(stringResource(R.string.import_book)) }
            OutlinedButton(onClick = onPhotos, enabled = enabled) { Text(stringResource(R.string.photos_zip)) }
        }
    }) { padding ->
        if (comics.isEmpty()) {
            Box(Modifier.fillMaxSize().padding(padding).padding(24.dp), contentAlignment = Alignment.Center) { EmptyState() }
        } else {
            Column(Modifier.fillMaxSize().padding(padding)) {
                OutlinedTextField(search, { search = it }, label = { Text(stringResource(R.string.search_books)) },
                    singleLine = true, modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp))
                Box(Modifier.padding(horizontal = 12.dp)) {
                    TextButton(onClick = { sortExpanded = true }, enabled = enabled) {
                        Text(stringResource(R.string.sort_label, stringResource(sort.label)))
                    }
                    DropdownMenu(expanded = sortExpanded, onDismissRequest = { sortExpanded = false }) {
                        LibrarySort.entries.forEach { option ->
                            DropdownMenuItem(text = { Text(stringResource(option.label)) }, onClick = { sortExpanded = false; onSort(option) })
                        }
                    }
                }
                LazyVerticalGrid(GridCells.Fixed(2), contentPadding = PaddingValues(12.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    items(sort.apply(comics).filter { it.title.contains(search, ignoreCase = true) }, key = { it.id }) { comic ->
                        Column {
                            val cacheKey = "${comic.id}:${comic.coverVersion}"
                            AsyncImage(
                                model = ImageRequest.Builder(LocalContext.current).data(repository.cover(comic))
                                    .memoryCacheKey(cacheKey).diskCacheKey(cacheKey).build(),
                                contentDescription = stringResource(R.string.book_cover, comic.title),
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxWidth().aspectRatio(2f / 3).clip(RoundedCornerShape(12.dp))
                                    .combinedClickable(enabled = enabled, onClick = { onOpen(comic) }, onLongClick = { menuId = comic.id })
                            )
                            Text(comic.title, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 6.dp))
                            Text(if (tracksProgress(comic.id)) stringResource(R.string.reading_progress, comic.lastPos + 1, comic.pageMap.size) else stringResource(R.string.tracking_disabled),
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            TextButton(onClick = { menuId = comic.id }, enabled = enabled) { Text(stringResource(R.string.book_actions)) }
                        }
                    }
                }
            }
        }
    }
    comics.firstOrNull { it.id == menuId }?.let { comic ->
        AlertDialog(onDismissRequest = { menuId = null }, title = { Text(stringResource(R.string.book_actions)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(comic.title, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Button(onClick = { menuId = null; onAddChapter(comic) }, enabled = enabled,
                        modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) {
                        Text(stringResource(R.string.add_chapter))
                    }
                    TextButton(onClick = { menuId = null; newTitle = comic.title; renameId = comic.id }) {
                        Text(stringResource(R.string.rename_book))
                    }
                    TextButton(onClick = { menuId = null; deleteId = comic.id }) {
                        Text(stringResource(R.string.delete_book), color = MaterialTheme.colorScheme.error)
                    }
                    TextButton(onClick = { menuId = null; onEditPages(comic) }) { Text(stringResource(R.string.edit_pages)) }
                    TextButton(onClick = { menuId = null; onExport(comic) }) { Text(stringResource(R.string.export_book)) }
                    TextButton(onClick = { menuId = null; trackingId = comic.id }) { Text(stringResource(R.string.tracking_book)) }
                    HorizontalDivider()
                    Text(stringResource(R.string.change_cover), Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleSmall)
                    TextButton(onClick = { menuId = null; onGalleryCover(comic) }) { Text(stringResource(R.string.cover_from_gallery)) }
                    TextButton(onClick = { menuId = null; onPageCover(comic) }) { Text(stringResource(R.string.cover_from_book)) }
                    TextButton(onClick = { menuId = null; onResetCover(comic) }) { Text(stringResource(R.string.cover_reset)) }
                }
            }, confirmButton = { TextButton(onClick = { menuId = null }) { Text(stringResource(R.string.close)) } })
    }
    comics.firstOrNull { it.id == trackingId }?.let { comic ->
        AlertDialog(onDismissRequest = { trackingId = null }, title = { Text(stringResource(R.string.tracking_book)) },
            text = {
                Column {
                    Text(comic.title)
                    Text(stringResource(R.string.tracking_hint))
                    ProgressMode.entries.forEach { mode ->
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = (progressOverrides[comic.id] ?: ProgressMode.DEFAULT) == mode,
                                onClick = { onBookProgress(comic.id, mode) }, enabled = enabled)
                            TextButton(onClick = { onBookProgress(comic.id, mode) }, enabled = enabled) { Text(stringResource(mode.label)) }
                        }
                    }
                    Text(stringResource(if (tracksProgress(comic.id)) R.string.tracking_effective_on else R.string.tracking_effective_off))
                }
            }, confirmButton = { TextButton(onClick = { trackingId = null }) { Text(stringResource(R.string.close)) } })
    }
    comics.firstOrNull { it.id == renameId }?.let { comic ->
        val validTitle = newTitle.trim().isNotEmpty() && newTitle.trim().length <= 150
        AlertDialog(onDismissRequest = { renameId = null }, title = { Text(stringResource(R.string.rename_book)) },
            text = {
                OutlinedTextField(newTitle, { newTitle = it.take(150) }, singleLine = true,
                    label = { Text(stringResource(R.string.book_title)) }, isError = !validTitle,
                    supportingText = { if (!validTitle) Text(stringResource(R.string.title_required)) })
            }, confirmButton = {
                TextButton(onClick = { renameId = null; onRename(comic, newTitle.trim()) }, enabled = enabled && validTitle) {
                    Text(stringResource(R.string.save))
                }
            }, dismissButton = { TextButton(onClick = { renameId = null }) { Text(stringResource(R.string.cancel)) } })
    }
    comics.firstOrNull { it.id == deleteId }?.let { comic ->
        AlertDialog(onDismissRequest = { deleteId = null }, title = { Text(stringResource(R.string.delete_confirm_title)) },
            text = { Text(stringResource(R.string.delete_confirm_message, comic.title)) },
            confirmButton = {
                TextButton(onClick = { deleteId = null; onDelete(comic) }, enabled = enabled) {
                    Text(stringResource(R.string.delete_book), color = MaterialTheme.colorScheme.error)
                }
            }, dismissButton = { TextButton(onClick = { deleteId = null }) { Text(stringResource(R.string.cancel)) } })
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AboutScreen(rememberPage: Boolean, onRememberPage: (Boolean) -> Unit, onBack: () -> Unit) {
    Scaffold(topBar = {
        TopAppBar(title = { Text(stringResource(R.string.about_title)) }, navigationIcon = {
            TextButton(onClick = onBack) { Text(stringResource(R.string.back)) }
        })
    }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(stringResource(R.string.tracking_global), style = MaterialTheme.typography.titleMedium)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.tracking_global_switch), Modifier.weight(1f))
                Switch(checked = rememberPage, onCheckedChange = onRememberPage)
            }
            Text(stringResource(R.string.tracking_hint))
            HorizontalDivider()
            UpdateSection()
            Text(stringResource(R.string.about_description))
            Text(stringResource(R.string.reader_hint))
            Text(stringResource(R.string.deletion_warning))
        }
    }
}
