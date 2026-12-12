package com.comicbox.app

import android.os.Bundle
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.comicbox.app.ui.library.AboutScreen
import com.comicbox.app.ui.library.LibraryScreen
import com.comicbox.app.ui.library.LinkDialog
import com.comicbox.app.ui.library.ChapterScreen
import com.comicbox.app.ui.photos.PhotoZipScreen
import com.comicbox.app.ui.reader.BookScreen
import com.comicbox.app.ui.theme.ComicBoxTheme

class MainActivity : ComponentActivity() {
    private var sharedLink by mutableStateOf<String?>(null)

    private fun receiveLink(intent: Intent) {
        if (intent.action != Intent.ACTION_SEND) return
        val text = intent.getStringExtra(Intent.EXTRA_TEXT)?.take(16384) ?: return
        sharedLink = Regex("""https?://[^\s<>"]+""", RegexOption.IGNORE_CASE).find(text)?.value.orEmpty()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        receiveLink(intent)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )
        if (savedInstanceState == null) receiveLink(intent)
        setContent { ComicBoxTheme { ComicBoxApp(sharedLink, { sharedLink = null }) } }
    }
}

@Composable
private fun ComicBoxApp(shared: String?, consumeShare: () -> Unit, model: ComicViewModel = viewModel()) {
    val comics by model.comics.collectAsStateWithLifecycle()
    var about by rememberSaveable { mutableStateOf(false) }
    var photosOpen by rememberSaveable { mutableStateOf(false) }
    val canReceive = !model.busy && model.session == null && !about && !photosOpen && model.chapterAddress == null
    LaunchedEffect(shared, canReceive) {
        if (shared != null && canReceive) {
            model.editLink(shared)
            consumeShare()
        }
    }
    var archiveDialog by rememberSaveable { mutableStateOf(false) }
    var archiveName by rememberSaveable { mutableStateOf("ComicBox-photos") }
    var galleryId by rememberSaveable { mutableStateOf<String?>(null) }
    var exportId by rememberSaveable { mutableStateOf<String?>(null) }
    val snackbar = remember { SnackbarHostState() }
    val context = LocalContext.current
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
        if (it.isNotEmpty()) model.importBooks(it)
    }
    val chapterFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) model.addChapterFile(uri)
    }
    val chapterPhotos = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) model.addChapterPhotos(uris)
    }
    val bookTypes = arrayOf("application/zip", "application/x-cbz", "application/vnd.comicbook+zip",
        "application/pdf", "application/octet-stream")
    val gallery = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val id = galleryId
        galleryId = null
        if (id != null && uri != null) model.galleryCover(id, uri)
    }
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/vnd.comicbook+zip")) { uri ->
        val id = exportId
        exportId = null
        if (id != null && uri != null) model.export(id, uri)
    }
    val photoPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) model.addPhotos(uris)
    }
    val photoExporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) model.exportPhotos(uri)
    }
    LaunchedEffect(model) {
        model.events.collect { snackbar.showSnackbar(context.getString(it)) }
    }
    BackHandler(enabled = model.session != null || about || photosOpen || model.busy) {
        if (!model.busy) {
            if (about) about = false
            else if (photosOpen) { photosOpen = false; model.clearPhotos() }
            else model.back()
        }
    }
    Box(Modifier.fillMaxSize()) {
        Surface(Modifier.fillMaxSize()) {
            when {
                model.chapterAddress != null -> ChapterScreen(checkNotNull(model.chapterAddress), model::closeWebsite, model::importLink)
                about -> AboutScreen(model.rememberPage, model::changeRememberPage, onBack = { about = false })
                photosOpen -> PhotoZipScreen(model.photos, !model.busy,
                    onBack = { photosOpen = false; model.clearPhotos() },
                    onAdd = { photoPicker.launch(arrayOf("image/*")) },
                    onSave = { archiveDialog = true },
                    onRemove = model::removePhoto, onMove = model::movePhoto)
                model.session != null -> {
                    val session = checkNotNull(model.session)
                    BookScreen(session, model.busy, model::back, model::saveImport,
                        model::selectedCover, model::progress, model::savePages)
                }
                else -> LibraryScreen(
                    comics = comics, repository = model.repository, enabled = !model.busy,
                    onLink = { model.editLink("") },
                    onImport = { importer.launch(bookTypes) }, onAddChapter = model::addChapter,
                    onOpen = { model.open(it, BookMode.READER) },
                    onGalleryCover = { galleryId = it.id; gallery.launch(arrayOf("image/*")) },
                    onPageCover = { model.open(it, BookMode.COVER) },
                    onResetCover = model::resetCover, onRename = model::rename,
                    onDelete = model::delete, onAbout = { about = true }, onPhotos = { photosOpen = true },
                    onEditPages = { model.open(it, BookMode.EDIT_PAGES) },
                    sort = model.sort, onSort = model::changeSort, tracksProgress = model::tracksProgress,
                    progressOverrides = model.progressOverrides, onBookProgress = model::setBookProgress,
                    onExport = { comic ->
                        exportId = comic.id
                        val name = comic.title.map { if (it in "/\\:*?\"<>|" || it.code < 32) '_' else it }.joinToString("").take(120)
                        exporter.launch("${name.ifBlank { "ComicBox" }}.cbz")
                    }
                )
            }
        }
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).navigationBarsPadding())
        if (archiveDialog) {
            val baseName = archiveName.trim().let { value ->
                var name = value
                while (name.endsWith(".zip", ignoreCase = true)) name = name.dropLast(4).trimEnd()
                name
            }
            val validName = baseName.isNotBlank() && baseName !in setOf(".", "..") &&
                !baseName.endsWith('.') && baseName.toByteArray(Charsets.UTF_8).size <= 251 &&
                baseName.none { it in "/\\:*?\"<>|" || it.code < 32 || it.code == 127 } &&
                !Regex("(?i)(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(?:\\..*)?").matches(baseName)
            AlertDialog(
                onDismissRequest = { archiveDialog = false },
                title = { Text(context.getString(R.string.photos_save)) },
                text = {
                    OutlinedTextField(
                        value = archiveName, onValueChange = { archiveName = it }, singleLine = true,
                        label = { Text(context.getString(R.string.archive_name)) },
                        isError = !validName,
                        supportingText = {
                            Text(context.getString(if (validName) R.string.archive_zip_hint else R.string.archive_name_invalid))
                        }
                    )
                },
                confirmButton = {
                    TextButton(enabled = validName, onClick = {
                        archiveDialog = false
                        photoExporter.launch("$baseName.zip")
                    }) { Text(context.getString(R.string.save)) }
                },
                dismissButton = {
                    TextButton(onClick = { archiveDialog = false }) { Text(context.getString(R.string.cancel)) }
                }
            )
        }
        if (model.linkText != null && model.chapterAddress == null) {
            LinkDialog(model, onFile = { chapterFile.launch(bookTypes) },
                onPhotos = { chapterPhotos.launch(arrayOf("image/jpeg", "image/png", "image/webp")) })
        } else if (model.busy) {
            androidx.compose.ui.window.Dialog(onDismissRequest = {}) {
                Surface(shape = MaterialTheme.shapes.large) {
                    Column(Modifier.padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator()
                        model.photoProgress?.let { done ->
                            Text(context.getString(R.string.photos_progress, done, model.photos.size), Modifier.padding(top = 16.dp))
                        }
                    }
                }
            }
        }
    }
}
