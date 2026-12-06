package com.comicbox.app.ui.photos

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.comicbox.app.R
import com.comicbox.app.data.SelectedPhoto

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PhotoZipScreen(photos: List<SelectedPhoto>, enabled: Boolean, onBack: () -> Unit,
    onAdd: () -> Unit, onSave: () -> Unit, onRemove: (String) -> Unit, onMove: (String, Int) -> Unit) {
    Scaffold(topBar = {
        TopAppBar(title = { Text(stringResource(R.string.photos_zip)) }, navigationIcon = {
            TextButton(onClick = onBack, enabled = enabled) { Text(stringResource(R.string.photos_back)) }
        })
    }, bottomBar = {
        Row(Modifier.fillMaxWidth().navigationBarsPadding().padding(12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton(onClick = onAdd, enabled = enabled, modifier = Modifier.weight(1f)) { Text(stringResource(R.string.photos_add)) }
            Button(onClick = onSave, enabled = enabled && photos.isNotEmpty(), modifier = Modifier.weight(1f)) { Text(stringResource(R.string.photos_save)) }
        }
    }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            Text(stringResource(R.string.photos_hint), Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.bodyMedium)
            Text(stringResource(R.string.photos_count, photos.size), Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.titleMedium)
            if (photos.isEmpty()) {
                Box(Modifier.weight(1f).fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                    Text(stringResource(R.string.photos_empty))
                }
            } else LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(12.dp)) {
                itemsIndexed(photos, key = { _, photo -> photo.id }) { index, photo ->
                    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            AsyncImage(model = photo.uri, contentDescription = null, modifier = Modifier.size(52.dp))
                            Text("${index + 1}. ${photo.name}", Modifier.weight(1f).padding(start = 12.dp), maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            TextButton(onClick = { onMove(photo.id, -1) }, enabled = enabled && index > 0) { Text(stringResource(R.string.photos_up)) }
                            TextButton(onClick = { onMove(photo.id, 1) }, enabled = enabled && index < photos.lastIndex) { Text(stringResource(R.string.photos_down)) }
                            TextButton(onClick = { onRemove(photo.id) }, enabled = enabled) { Text(stringResource(R.string.photos_remove)) }
                        }
                        HorizontalDivider()
                    }
                }
            }
        }
    }
}
