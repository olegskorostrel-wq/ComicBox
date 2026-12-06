package com.comicbox.app.ui.library

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.viewmodel.compose.viewModel
import com.comicbox.app.R
import com.comicbox.app.UpdateViewModel

@Composable
fun UpdateSection(model: UpdateViewModel = viewModel()) {
    val context = LocalContext.current
    val openInstaller = {
        try {
            val apk = checkNotNull(model.ready).also { check(it.exists()) }
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", apk)
            context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (_: Exception) { model.installFailed() }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (context.packageManager.canRequestPackageInstalls()) openInstaller() else model.installFailed()
    }
    LaunchedEffect(model.installRequested) {
        if (model.installRequested) {
            model.consumeInstall()
            if (context.packageManager.canRequestPackageInstalls()) openInstaller()
            else try {
                permission.launch(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")))
            } catch (_: Exception) { model.installFailed() }
        }
    }
    Text(stringResource(R.string.app_version, model.installedVersion), style = MaterialTheme.typography.titleMedium)
    Text(stringResource(R.string.update_hint), style = MaterialTheme.typography.bodyMedium)
    Button(onClick = model::check, enabled = !model.busy) { Text(stringResource(R.string.update_check)) }
    if (model.checking) CircularProgressIndicator()
    model.message?.let { Text(stringResource(it)) }
    model.available?.let { update ->
        Text(stringResource(R.string.update_available, update.name))
        Button(onClick = model::download, enabled = !model.busy) {
            Text(stringResource(if (model.ready?.exists() == true) R.string.update_install else R.string.update_download))
        }
    }
    model.percent?.let { progress ->
        LinearProgressIndicator(progress = { progress / 100f }, modifier = Modifier.fillMaxWidth())
        Text(stringResource(R.string.update_progress, progress))
    }
    HorizontalDivider(Modifier.padding(vertical = 8.dp))
}
