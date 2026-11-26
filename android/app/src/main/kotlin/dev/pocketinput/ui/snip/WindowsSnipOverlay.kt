package dev.pocketinput.ui.snip

import android.content.ActivityNotFoundException
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.withResumed
import dev.pocketinput.R
import dev.pocketinput.agent.DesktopLink
import dev.pocketinput.agent.SnipFailure
import dev.pocketinput.agent.SnipState
import dev.pocketinput.service.RoutedInput

@Composable
internal fun WindowsSnipOverlay(activity: ComponentActivity, transport: RoutedInput?) {
    val state = transport?.snipState?.collectAsState()?.value ?: SnipState.Idle
    val visible = if (state.id == transport?.tileSnipId) SnipState.Idle else state
    WindowsSnipOverlay(activity, visible, { transport?.desktop }) { transport?.dismissSnip(it) }
}

@Composable
internal fun WindowsSnipOverlay(
    activity: ComponentActivity,
    state: SnipState,
    currentDesktop: () -> DesktopLink?,
    dismiss: (Long) -> Unit,
) {
    val context = activity.applicationContext
    val exports = remember(activity) { ViewModelProvider(activity)[SnipExportModel::class.java] }
    var pendingDocument by rememberSaveable { mutableStateOf<String?>(null) }
    val documentPicker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(SNIP_MIME_TYPE)) { uri ->
        val name = pendingDocument ?: return@rememberLauncherForActivityResult
        pendingDocument = null
        exports.finishSave(context, name, uri)
    }
    LaunchedEffect(exports.prepared) {
        if (exports.prepared == null) return@LaunchedEffect
        activity.lifecycle.withResumed {
            val export = exports.takePrepared() ?: return@withResumed
            val launched = try {
                snipFileResult {
                    when (export.target) {
                        SnipExportTarget.DOCUMENT -> {
                            pendingDocument = export.file.name
                            documentPicker.launch(export.title)
                        }
                        SnipExportTarget.SHARE -> activity.startActivity(snipShareChooser(activity, export))
                    }
                } != null
            } catch (_: ActivityNotFoundException) {
                false
            }
            if (!launched) {
                if (export.target == SnipExportTarget.DOCUMENT) {
                    pendingDocument = null
                    exports.finishSave(context, export.file.name, null)
                }
                Toast.makeText(context, export.target.errorMessage, Toast.LENGTH_SHORT).show()
            }
        }
    }

    when (state) {
        SnipState.Idle, is SnipState.Pending, is SnipState.Receiving -> Unit
        is SnipState.Cancelled -> LaunchedEffect(state.id) { dismiss(state.id) }
        is SnipState.Failed -> AlertDialog(
            onDismissRequest = { dismiss(state.id) },
            title = { Text(stringResource(R.string.snip_title)) },
            text = { Text(stringResource(state.reason.message)) },
            confirmButton = {
                TextButton(onClick = { dismiss(state.id) }) { Text(stringResource(R.string.snip_close)) }
            },
        )
        is SnipState.Ready -> {
            val blocked = exports.busy || exports.prepared != null || pendingDocument != null
            SnipPreview(
                file = state.file,
                actionsEnabled = !blocked,
                currentDesktop = currentDesktop,
                onClose = { if (!blocked) dismiss(state.id) },
                onSave = { exports.prepare(context, state.file, SnipExportTarget.DOCUMENT) },
                onShare = { exports.prepare(context, state.file, SnipExportTarget.SHARE) },
            )
        }
    }
}

@Composable
internal fun WindowsSnipProgress(transport: RoutedInput?) {
    if (transport == null) return
    val state = transport.snipState.collectAsState().value
    if (state.id == transport.tileSnipId) return
    when (state) {
        is SnipState.Pending -> SnipStatusRow(R.string.snip_waiting, R.string.snip_cancel) { transport.cancelSnip(state.id) }
        is SnipState.Receiving -> SnipStatusRow(R.string.snip_receiving, R.string.snip_cancel) { transport.cancelSnip(state.id) }
        else -> Unit
    }
}

@Composable
internal fun SnipStatusRow(message: Int, action: Int, onAction: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainer)
            .padding(start = 16.dp, end = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            stringResource(message),
            Modifier.weight(1f).padding(vertical = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.bodyMedium,
        )
        TextButton(onClick = onAction) { Text(stringResource(action)) }
    }
}

internal val SnipFailure.message: Int
    get() = when (this) {
        SnipFailure.BUSY -> R.string.snip_busy
        SnipFailure.UNAVAILABLE -> R.string.snip_unavailable
        SnipFailure.TIMEOUT -> R.string.snip_timeout
        SnipFailure.INVALID_IMAGE -> R.string.snip_invalid_image
        SnipFailure.DISCONNECTED -> R.string.snip_disconnected
    }
