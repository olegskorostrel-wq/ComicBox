package com.comicbox.app.data

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

data class SelectedPhoto(val id: String, val uri: Uri, val name: String)

object PhotoZip {
    suspend fun describe(context: Context, uris: List<Uri>): List<SelectedPhoto> = withContext(Dispatchers.IO) {
        uris.map { uri ->
            currentCoroutineContext().ensureActive()
            val resolver = context.contentResolver
            val displayName = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
            val extension = MimeTypeMap.getSingleton().getExtensionFromMimeType(resolver.getType(uri))
            SelectedPhoto(UUID.randomUUID().toString(), uri,
                displayName?.takeIf { it.isNotBlank() } ?: "photo${extension?.let { ".$it" }.orEmpty()}")
        }
    }

    suspend fun write(context: Context, photos: List<SelectedPhoto>, destination: Uri, progress: suspend (Int) -> Unit) = withContext(Dispatchers.IO) {
        require(photos.isNotEmpty())
        val resolver = context.contentResolver
        try {
            val output = resolver.openOutputStream(destination, "wt") ?: throw IOException("Cannot open destination")
            writeTo(context, photos, output, progress)
        } catch (error: Exception) {
            // Only remove the newly created incomplete archive; selected originals are never modified.
            runCatching { DocumentsContract.deleteDocument(resolver, destination) }
            throw error
        }
    }

    internal suspend fun writeTo(context: Context, photos: List<SelectedPhoto>, output: java.io.OutputStream,
        progress: suspend (Int) -> Unit) {
        val resolver = context.contentResolver
        ZipOutputStream(output.buffered(64 * 1024)).use { zip ->
            // Images are already compressed: copy original bytes, without decoding or recompressing pixels.
            zip.setLevel(0)
            val buffer = ByteArray(64 * 1024)
            photos.forEachIndexed { index, photo ->
                currentCoroutineContext().ensureActive()
                val safeName = photo.name.map { if (it in "/\\:*?\"<>|" || it.code < 32) '_' else it }.joinToString("")
                zip.putNextEntry(ZipEntry("${(index + 1).toString().padStart(6, '0')}_$safeName"))
                (resolver.openInputStream(photo.uri) ?: throw IOException("Cannot open photo")).use { input ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        zip.write(buffer, 0, count)
                    }
                }
                zip.closeEntry()
                progress(index + 1)
            }
        }
    }
}
