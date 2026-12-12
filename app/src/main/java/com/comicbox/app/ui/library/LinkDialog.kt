package com.comicbox.app.ui.library

import android.text.format.Formatter
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.comicbox.app.ComicViewModel
import com.comicbox.app.R

@Composable
fun LinkDialog(model: ComicViewModel, onFile: () -> Unit, onPhotos: () -> Unit) {
    val context = LocalContext.current
    val transfer = model.transfer
    val options = model.choices
    val target = model.appendTarget
    val value = model.linkText ?: return
    AlertDialog(
        onDismissRequest = { if (!model.busy) model.cancelLink() },
        title = { Text(stringResource(when {
            options.isNotEmpty() -> R.string.link_select
            transfer != null -> R.string.link_loading
            target != null -> R.string.add_chapter
            else -> R.string.link_open
        })) },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (target != null) {
                    Text(stringResource(R.string.chapter_destination, target.title), maxLines = 2,
                        overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                }
                when {
                    options.isNotEmpty() -> {
                        Text(stringResource(R.string.link_select_hint))
                        options.forEach { choice ->
                            OutlinedButton(onClick = { model.chooseLink(choice) }, modifier = Modifier.fillMaxWidth()) {
                                Column(Modifier.fillMaxWidth()) {
                                    Text(if (choice.gallery) stringResource(R.string.link_gallery, choice.urls.size)
                                        else choice.title, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    Text(choice.urls.first().host, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                    transfer != null -> {
                        val bytes = Formatter.formatShortFileSize(context, transfer.bytes)
                        if (transfer.total > 0 && transfer.pages == 0) {
                            LinearProgressIndicator(progress = { (transfer.bytes.toFloat() / transfer.total).coerceIn(0f, 1f) },
                                modifier = Modifier.fillMaxWidth())
                            Text("$bytes / " + Formatter.formatShortFileSize(context, transfer.total))
                        } else {
                            LinearProgressIndicator(Modifier.fillMaxWidth())
                            if (transfer.pages > 0) Text(stringResource(R.string.link_pages, transfer.page, transfer.pages))
                            if (transfer.bytes > 0) Text(bytes)
                        }
                    }
                    else -> {
                        Text(stringResource(if (target != null) R.string.append_hint else R.string.link_hint))
                        OutlinedTextField(value, { model.editLink(it) }, modifier = Modifier.fillMaxWidth(),
                            label = { Text(stringResource(R.string.link_address)) },
                            placeholder = { Text("https://…") }, maxLines = 3,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                            isError = model.linkError != null)
                        model.linkError?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
                        Button(onClick = model::openWebsite, enabled = value.isNotBlank(), modifier = Modifier.fillMaxWidth()) {
                            Text(stringResource(R.string.chapter_open))
                        }
                        if (target != null) {
                            HorizontalDivider()
                            OutlinedButton(onClick = onFile, modifier = Modifier.fillMaxWidth()) {
                                Text(stringResource(R.string.chapter_file))
                            }
                            OutlinedButton(onClick = onPhotos, modifier = Modifier.fillMaxWidth()) {
                                Text(stringResource(R.string.chapter_photos))
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (transfer == null) {
                TextButton(onClick = { model.importLink() }, enabled = value.isNotBlank()) { Text(stringResource(R.string.link_get)) }
            }
        },
        dismissButton = { TextButton(onClick = model::cancelLink) { Text(stringResource(R.string.cancel)) } }
    )
}
