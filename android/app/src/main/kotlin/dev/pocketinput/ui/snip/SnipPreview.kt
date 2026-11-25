package dev.pocketinput.ui.snip

import android.graphics.ImageDecoder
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
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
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
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SnipPreview(
    file: File,
    actionsEnabled: Boolean,
    onClose: () -> Unit,
    onSave: () -> Unit,
    onShare: () -> Unit,
) {
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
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
                            stringResource(R.string.snip_title),
                            Modifier.weight(1f).semantics { heading() },
                            style = MaterialTheme.typography.titleMedium,
                        )
                        IconButton(onClick = onClose, enabled = actionsEnabled, modifier = Modifier.size(48.dp)) {
                            Icon(painterResource(R.drawable.pi_close), stringResource(R.string.snip_close))
                        }
                    }
                    val imageSpace = if (scroll) Modifier.height(220.dp) else Modifier.weight(1f)
                    SnipImage(file, imageSpace.fillMaxWidth())
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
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

private data class SnipImageResult(val bitmap: ImageBitmap?)

@Composable
private fun SnipImage(file: File, modifier: Modifier) {
    val result by produceState<SnipImageResult?>(null, file) {
        value = withContext(Dispatchers.IO) {
            SnipImageResult(snipFileResult { loadSnipPreview(file) })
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

private fun loadSnipPreview(file: File): ImageBitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
    val width = info.size.width
    val height = info.size.height
    val longestEdge = maxOf(width, height)
    if (longestEdge > 1920) {
        val ratio = 1920.0 / longestEdge
        decoder.setTargetSize((width * ratio).roundToInt().coerceAtLeast(1), (height * ratio).roundToInt().coerceAtLeast(1))
    }
}.asImageBitmap()
