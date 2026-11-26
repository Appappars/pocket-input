package dev.pocketinput.ui.snip

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.pocketinput.R
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield

@Composable
internal fun SnipTextPane(
    result: SnipOcrResult?,
    modifier: Modifier,
    selection: TextRange,
    onSelectionChange: (TextRange) -> Unit,
) {
    Box(modifier.background(MaterialTheme.colorScheme.surfaceContainerLowest), contentAlignment = Alignment.Center) {
        if (result is SnipOcrResult.Recognized) {
            var focused by remember { mutableStateOf(false) }
            val scope = rememberCoroutineScope()
            var deselection by remember { mutableStateOf<Job?>(null) }
            BasicTextField(
                value = TextFieldValue(result.text, selection),
                onValueChange = {
                    deselection?.cancel()
                    if (!it.selection.collapsed) {
                        onSelectionChange(it.selection)
                    } else {
                        deselection = scope.launch {
                            // Compose collapses the selection on blur before the outer focus callback can run.
                            yield()
                            if (focused) onSelectionChange(it.selection)
                        }
                    }
                },
                modifier = Modifier.fillMaxSize().padding(16.dp).onFocusChanged { focused = it.isFocused },
                readOnly = true,
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
            )
        } else {
            val status = when (result) {
                null -> R.string.snip_reading_text
                SnipOcrResult.NoText -> R.string.snip_no_text
                else -> R.string.snip_text_failed
            }
            Text(
                stringResource(status),
                Modifier.padding(16.dp).semantics { liveRegion = LiveRegionMode.Polite },
                textAlign = TextAlign.Center,
                color = if (result == SnipOcrResult.Failed) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

internal fun copySnipText(context: Context, text: String) {
    val clip = ClipData.newPlainText(context.getText(R.string.snip_text_title), text)
    clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
        Toast.makeText(context, R.string.snip_text_copied, Toast.LENGTH_SHORT).show()
    }
}
