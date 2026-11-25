package dev.pocketinput.ui.snip

import android.content.Context
import android.util.AtomicFile
import com.googlecode.tesseract.android.TessBaseAPI
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal sealed interface SnipOcrResult {
    data class Recognized(val text: String) : SnipOcrResult
    data object NoText : SnipOcrResult
    data object Failed : SnipOcrResult
}

internal object SnipOcr {
    private val lock = Mutex()
    private val models = mapOf("eng" to 4_113_088L, "rus" to 3_861_738L)

    suspend fun recognize(context: Context, file: File): SnipOcrResult = lock.withLock {
        val directory = withContext(Dispatchers.IO) { snipFileResult { prepareModels(context) } }
            ?: return@withLock SnipOcrResult.Failed
        withContext(Dispatchers.Default) {
            try {
                recognizeFile(directory, file)
            } catch (_: IOException) {
                SnipOcrResult.Failed
            } catch (_: RuntimeException) {
                SnipOcrResult.Failed
            } catch (_: LinkageError) {
                SnipOcrResult.Failed
            }
        }
    }

    private fun prepareModels(context: Context): File {
        val directory = File(context.noBackupFilesDir, "ocr-v1")
        for ((language, size) in models) {
            val file = File(directory, "tessdata/$language.traineddata")
            if (file.length() == size) continue
            val asset = "ocr/tessdata/${file.name}"
            val atomic = AtomicFile(file)
            val output = atomic.startWrite()
            try {
                val bytes = context.assets.open(asset).use { it.copyTo(output) }
                if (bytes != size) throw IOException("Incomplete OCR model")
                atomic.finishWrite(output)
            } catch (failure: Exception) {
                atomic.failWrite(output)
                throw failure
            }
        }
        return directory
    }

    private fun recognizeFile(directory: File, file: File): SnipOcrResult {
        val engine = TessBaseAPI()
        try {
            if (!engine.init(directory.path, "eng+rus", TessBaseAPI.OEM_LSTM_ONLY)) {
                return SnipOcrResult.Failed
            }
            engine.setPageSegMode(TessBaseAPI.PageSegMode.PSM_AUTO)
            val bitmap = decodeSnipBitmap(file, maxEdge = 4096, maxPixels = 8_000_000)
            try {
                engine.setImage(bitmap)
                val text = engine.getUTF8Text()?.trim().orEmpty()
                return if (text.isEmpty()) SnipOcrResult.NoText else SnipOcrResult.Recognized(text)
            } finally {
                bitmap.recycle()
            }
        } finally {
            engine.recycle()
        }
    }
}
