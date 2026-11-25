package dev.pocketinput.ui.snip

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.pocketinput.R
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class SnipExportModel : ViewModel() {
    var prepared by mutableStateOf<PreparedSnipExport?>(null)
        private set
    var busy by mutableStateOf(false)
        private set

    fun takePrepared(): PreparedSnipExport? = prepared.also { prepared = null }

    fun prepare(context: Context, source: File, target: SnipExportTarget) {
        if (busy || prepared != null) return
        busy = true
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                snipFileResult { prepareSnipExport(context.cacheDir, source, target) }
            }
            prepared = result
            busy = false
            if (result == null) {
                Toast.makeText(context, target.errorMessage, Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun finishSave(context: Context, name: String, uri: Uri?) {
        busy = true
        viewModelScope.launch {
            val saved = withContext(Dispatchers.IO) {
                val file = stagedDocument(context.cacheDir, name) ?: return@withContext false
                try {
                    uri != null && uri.scheme == ContentResolver.SCHEME_CONTENT &&
                        snipFileResult { saveSnipDocument(context, file, uri) } != null
                } finally {
                    file.delete()
                }
            }
            busy = false
            if (uri != null) {
                Toast.makeText(context, if (saved) R.string.snip_saved else R.string.snip_save_failed, Toast.LENGTH_SHORT).show()
            }
        }
    }
}

internal val SnipExportTarget.errorMessage: Int
    get() = when (this) {
        SnipExportTarget.DOCUMENT -> R.string.snip_save_failed
        SnipExportTarget.SHARE -> R.string.snip_share_failed
    }

internal inline fun <T> snipFileResult(action: () -> T): T? = try {
    action()
} catch (_: IOException) {
    null
} catch (_: IllegalArgumentException) {
    null
} catch (_: SecurityException) {
    null
}
