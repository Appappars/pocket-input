package dev.pocketinput.ui.snip

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.pocketinput.R
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SnipPreview(
    file: File,
    actionsEnabled: Boolean,
    onClose: () -> Unit,
    onSave: () -> Unit,
    onShare: () -> Unit,
) {
    val context = LocalContext.current
    var ocrRequested by rememberSaveable(file.path) { mutableStateOf(false) }
    var showText by rememberSaveable(file.path) { mutableStateOf(false) }
    val ocr by key(file) {
        produceState<SnipOcrResult?>(null, ocrRequested) {
            if (ocrRequested) value = SnipOcr.recognize(context.applicationContext, file)
        }
    }
    val onBack = { if (showText) showText = false else onClose() }
    Dialog(onDismissRequest = onBack, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val scroll = maxHeight < 260.dp || LocalDensity.current.fontScale > 1.5f
                val scrollModifier = if (scroll) Modifier.verticalScroll(rememberScrollState()) else Modifier
                Column(
                    modifier = Modifier.fillMaxSize().then(scrollModifier).padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            stringResource(if (showText) R.string.snip_text_title else R.string.snip_title),
                            Modifier.weight(1f).semantics { heading() },
                            style = MaterialTheme.typography.titleMedium,
                        )
                        IconButton(onClick = onBack, enabled = actionsEnabled, modifier = Modifier.size(48.dp)) {
                            val icon = if (showText) R.drawable.pi_back else R.drawable.pi_close
                            val label = if (showText) R.string.snip_show_image else R.string.snip_close
                            Icon(painterResource(icon), stringResource(label))
                        }
                    }
                    val pane = (if (scroll) Modifier.height(220.dp) else Modifier.weight(1f)).fillMaxWidth()
                    if (showText) SnipTextPane(ocr, pane) else SnipImage(file, pane)
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        if (showText) {
                            val text = (ocr as? SnipOcrResult.Recognized)?.text
                            Button(
                                onClick = { text?.let { copySnipText(context, it) } },
                                enabled = actionsEnabled && text != null,
                                modifier = Modifier.heightIn(min = 48.dp),
                                shape = MaterialTheme.shapes.small,
                            ) { Text(stringResource(R.string.snip_copy_text)) }
                        } else {
                            OutlinedButton(
                                onClick = {
                                    ocrRequested = true
                                    showText = true
                                },
                                enabled = actionsEnabled,
                                modifier = Modifier.heightIn(min = 48.dp),
                                shape = MaterialTheme.shapes.small,
                            ) { Text(stringResource(R.string.snip_read_text)) }
                            OutlinedButton(
                                onClick = onSave,
                                enabled = actionsEnabled,
                                modifier = Modifier.heightIn(min = 48.dp),
                                shape = MaterialTheme.shapes.small,
                            ) { Text(stringResource(R.string.snip_save)) }
                            Button(
                                onClick = onShare,
                                enabled = actionsEnabled,
                                modifier = Modifier.heightIn(min = 48.dp),
                                shape = MaterialTheme.shapes.small,
                            ) { Text(stringResource(R.string.snip_share)) }
                        }
                    }
                }
            }
        }
    }
}

private data class SnipImageResult(val bitmap: ImageBitmap?)

@Composable
private fun SnipImage(file: File, modifier: Modifier) {
    val result by key(file) {
        produceState<SnipImageResult?>(null) {
            value = withContext(Dispatchers.IO) {
                SnipImageResult(snipFileResult { decodeSnipBitmap(file, maxEdge = 1920).asImageBitmap() })
            }
        }
    }
    Box(modifier.background(MaterialTheme.colorScheme.surfaceContainerLowest), contentAlignment = Alignment.Center) {
        val image = result?.bitmap
        when {
            image != null -> Image(
                image,
                contentDescription = stringResource(R.string.snip_title),
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Fit,
            )
            result == null -> CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 2.dp)
            else -> Text(
                stringResource(R.string.snip_preview_failed),
                Modifier.padding(12.dp),
                color = MaterialTheme.colorScheme.error,
                textAlign = TextAlign.Center,
            )
        }
    }
}
