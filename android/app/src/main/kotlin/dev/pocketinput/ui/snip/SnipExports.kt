package dev.pocketinput.ui.snip

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

class SnipFileProvider : FileProvider()

internal const val SNIP_MIME_TYPE = "image/png"

internal enum class SnipExportTarget(val stagingDirectory: String) {
    DOCUMENT("windows-snip-save"),
    SHARE("windows-snip-share"),
}

internal data class PreparedSnipExport(val target: SnipExportTarget, val file: File, val title: String)

private const val EXPORT_PREFIX = "snip-"
private val exportLifetime = Duration.ofDays(1).toMillis()
private val exportName = DateTimeFormatter.ofPattern("'PocketInput-'yyyy-MM-dd_HH-mm-ss'.png'", Locale.ROOT)

internal fun prepareSnipExport(cacheDir: File, source: File, target: SnipExportTarget): PreparedSnipExport {
    val directory = File(cacheDir, target.stagingDirectory)
    if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) {
        throw IOException("Could not create the screenshot export directory")
    }
    val now = System.currentTimeMillis()
    directory.listFiles()?.forEach { file ->
        if (file.isFile && isStagedSnipName(file.name) && now - file.lastModified() > exportLifetime) file.delete()
    }
    val file = File.createTempFile(EXPORT_PREFIX, ".png", directory)
    try {
        copySnip(source, file::outputStream)
    } catch (failure: Exception) {
        file.delete()
        throw failure
    }
    val timestamp = Instant.ofEpochMilli(source.lastModified().takeIf { it > 0 } ?: now)
    val title = exportName.withZone(ZoneId.systemDefault()).format(timestamp)
    return PreparedSnipExport(target, file, title)
}

internal fun stagedDocument(cacheDir: File, name: String): File? = stagedSnip(cacheDir, name, SnipExportTarget.DOCUMENT)

internal fun stagedSnip(cacheDir: File, name: String, target: SnipExportTarget): File? =
    if (isStagedSnipName(name)) File(File(cacheDir, target.stagingDirectory), name) else null

private fun isStagedSnipName(name: String): Boolean = name.startsWith(EXPORT_PREFIX) && name.endsWith(".png") &&
    '/' !in name && '\\' !in name

internal fun copySnip(source: File, openDestination: () -> OutputStream) {
    source.inputStream().use { input ->
        if (source.length() <= 0L) throw IOException("The screenshot is empty")
        openDestination().use { output -> input.copyTo(output) }
    }
}

internal fun saveSnipDocument(context: Context, file: File, uri: Uri) {
    copySnip(file) {
        context.contentResolver.openOutputStream(uri, "wt") ?: throw IOException("Could not open the document")
    }
}

internal fun snipShareChooser(context: Context, export: PreparedSnipExport): Intent {
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.snips", export.file, export.title)
    val send = Intent(Intent.ACTION_SEND).apply {
        type = SNIP_MIME_TYPE
        putExtra(Intent.EXTRA_STREAM, uri)
        clipData = ClipData.newUri(context.contentResolver, export.title, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    return Intent.createChooser(send, null)
}
