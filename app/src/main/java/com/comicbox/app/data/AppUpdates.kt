package com.comicbox.app.data

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

data class AppUpdate(val code: Long, val name: String, val tag: String, val apkName: String, val size: Long, val sha256: String)

object AppUpdates {
    const val REPOSITORY = "https://github.com/olegskorostrel-wq/ComicBox"
    private const val MANIFEST = "$REPOSITORY/releases/latest/download/update.json"
    private const val MAX_APK = 200L * 1024 * 1024

    @Suppress("DEPRECATION")
    fun code(info: PackageInfo): Long = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()

    @Suppress("DEPRECATION")
    fun installed(context: Context): PackageInfo = context.packageManager.getPackageInfo(context.packageName, 0)

    private fun connect(address: String): HttpURLConnection {
        var target = URL(address)
        repeat(6) {
            if (target.protocol != "https" || !(target.host == "github.com" || target.host.endsWith(".githubusercontent.com")))
                throw IOException("Untrusted update host")
            val connection = target.openConnection() as HttpURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 15000
                connection.readTimeout = 30000
                connection.setRequestProperty("User-Agent", "ComicBox-Android")
                connection.setRequestProperty("Accept-Encoding", "identity")
                val status = connection.responseCode
                if (status in listOf(301, 302, 303, 307, 308)) {
                    val location = connection.getHeaderField("Location")
                    connection.disconnect()
                    if (location == null) throw IOException("Missing redirect")
                    target = URL(target, location)
                } else {
                    if (status != 200) { connection.disconnect(); throw IOException("HTTP $status") }
                    return connection
                }
            } catch (error: Exception) {
                connection.disconnect()
                throw error
            }
        }
        throw IOException("Too many redirects")
    }

    suspend fun check(): AppUpdate = withContext(Dispatchers.IO) {
        val connection = connect(MANIFEST)
        val text = try {
            connection.inputStream.use { stream ->
                val bytes = stream.readBytesLimited(64 * 1024)
                bytes.toString(Charsets.UTF_8)
            }
        } finally { connection.disconnect() }
        val json = JSONObject(text)
        require(json.getString("applicationId") == "com.comicbox.app")
        val update = AppUpdate(json.getLong("versionCode"), json.getString("versionName"),
            json.getString("tag"), json.getString("apkName"), json.getLong("size"), json.getString("sha256").lowercase())
        require(update.code > 0 && update.name.length in 1..50)
        require(update.tag.matches(Regex("v[0-9]+\\.[0-9]+\\.[0-9]+")))
        require(update.apkName.matches(Regex("ComicBox-[A-Za-z0-9.-]+\\.apk")))
        require(update.size in 1..MAX_APK && update.sha256.matches(Regex("[0-9a-f]{64}")))
        require(json.getInt("minSdk") <= Build.VERSION.SDK_INT)
        update
    }

    private suspend fun java.io.InputStream.readBytesLimited(limit: Int): ByteArray {
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        while (true) {
            currentCoroutineContext().ensureActive()
            val count = read(buffer)
            if (count < 0) break
            require(output.size() + count <= limit)
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }

    suspend fun download(context: Context, update: AppUpdate, progress: suspend (Int) -> Unit): File = withContext(Dispatchers.IO) {
        val directory = File(context.cacheDir, "updates").apply { mkdirs() }
        val partial = File(directory, "update.part")
        val apk = File(directory, "ComicBox-update.apk")
        val connection = connect("$REPOSITORY/releases/download/${update.tag}/${update.apkName}")
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            var received = 0L
            var lastPercent = -1
            connection.inputStream.use { input -> partial.outputStream().buffered(64 * 1024).use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    received += count
                    require(received <= update.size)
                    output.write(buffer, 0, count)
                    digest.update(buffer, 0, count)
                    val percent = (received * 100 / update.size).toInt()
                    if (percent != lastPercent) { lastPercent = percent; progress(percent) }
                }
            } }
            require(received == update.size)
            val actualHash = digest.digest().joinToString("") { "%02x".format(it) }
            require(actualHash == update.sha256)
            validateApk(context, partial, update.code)
            if (apk.exists() && !apk.delete()) throw IOException("Cannot replace cached update")
            if (!partial.renameTo(apk)) throw IOException("Cannot finalize update")
            apk
        } finally { connection.disconnect(); partial.delete() }
    }

    @Suppress("DEPRECATION")
    fun validateApk(context: Context, file: File, expectedCode: Long) {
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        val manager = context.packageManager
        val candidate = requireNotNull(manager.getPackageArchiveInfo(file.absolutePath, flags))
        val current = manager.getPackageInfo(context.packageName, flags)
        require(candidate.packageName == context.packageName && code(candidate) == expectedCode && code(candidate) > code(current))
        fun signers(info: PackageInfo): Set<String> {
            val signatures = if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else info.signatures
            return signatures.orEmpty().map { signature ->
                MessageDigest.getInstance("SHA-256").digest(signature.toByteArray()).joinToString("") { "%02x".format(it) }
            }.toSet()
        }
        val trusted = signers(current)
        require(trusted.isNotEmpty() && signers(candidate) == trusted)
    }
}
