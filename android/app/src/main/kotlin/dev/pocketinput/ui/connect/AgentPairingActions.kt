package dev.pocketinput.ui.connect

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import dev.pocketinput.R
import dev.pocketinput.agent.PairingCode

private enum class PairingEntry { SCANNER, MANUAL }

@Composable
internal fun AgentPairingActions(
    inProgress: Boolean,
    onBegin: (ByteArray) -> Boolean,
    onCancel: () -> Unit,
    onEntryOpen: (Boolean) -> Unit,
) {
    val context = LocalContext.current
    var entry by remember { mutableStateOf<PairingEntry?>(null) }
    var cameraMessage by remember { mutableStateOf<Int?>(null) }
    var showCameraSettings by remember { mutableStateOf(false) }
    var startFailed by remember { mutableStateOf(false) }

    fun open(next: PairingEntry?) {
        entry = next
        onEntryOpen(next != null)
    }

    fun start(key: ByteArray): Boolean {
        val accepted = onBegin(key)
        startFailed = !accepted
        if (accepted) open(null)
        return accepted
    }

    val cameraPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            cameraMessage = null
            showCameraSettings = false
            open(PairingEntry.SCANNER)
        } else {
            cameraMessage = R.string.agent_camera_permission
            showCameraSettings = true
            open(PairingEntry.MANUAL)
        }
    }

    if (inProgress) {
        Text(
            stringResource(R.string.agent_pairing_waiting),
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.bodyMedium,
        )
        TextButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(stringResource(R.string.agent_pairing_cancel))
        }
        return
    }

    Text(stringResource(R.string.agent_pairing_help), style = MaterialTheme.typography.bodyMedium)
    Button(
        onClick = {
            startFailed = false
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
            ) {
                cameraMessage = null
                showCameraSettings = false
                open(PairingEntry.SCANNER)
            } else {
                onEntryOpen(true)
                cameraPermission.launch(Manifest.permission.CAMERA)
            }
        },
        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
        shape = RoundedCornerShape(12.dp),
    ) {
        Icon(painterResource(R.drawable.pi_qr), null, Modifier.size(20.dp))
        Spacer(Modifier.width(8.dp))
        Text(stringResource(R.string.agent_pairing_scan))
    }
    TextButton(
        onClick = {
            startFailed = false
            cameraMessage = null
            open(PairingEntry.MANUAL)
        },
        modifier = Modifier.heightIn(min = 48.dp),
    ) { Text(stringResource(R.string.agent_pairing_manual)) }
    if (showCameraSettings) {
        TextButton(
            onClick = {
                context.startActivity(Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", context.packageName, null),
                ))
            },
            modifier = Modifier.heightIn(min = 48.dp),
        ) { Text(stringResource(R.string.agent_camera_settings)) }
    }
    if (startFailed) {
        Text(stringResource(R.string.agent_pairing_start_error), color = MaterialTheme.colorScheme.error)
    }
    when (entry) {
        PairingEntry.SCANNER -> ScanPairingDialog(
            onCode = ::start,
            onManual = { open(PairingEntry.MANUAL) },
            onUnavailable = {
                cameraMessage = R.string.agent_camera_unavailable
                open(PairingEntry.MANUAL)
            },
            onCancel = { open(null) },
        )
        PairingEntry.MANUAL -> ManualPairingDialog(cameraMessage, ::start) { open(null) }
        null -> Unit
    }
}

@Composable
private fun ScanPairingDialog(
    onCode: (ByteArray) -> Boolean,
    onManual: () -> Unit,
    onUnavailable: () -> Unit,
    onCancel: () -> Unit,
) {
    var invalidCode by remember { mutableStateOf(false) }
    var startFailed by remember { mutableStateOf(false) }
    Dialog(onDismissRequest = onCancel, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(modifier = Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(stringResource(R.string.agent_pairing_scan), style = MaterialTheme.typography.titleLarge)
                Text(stringResource(R.string.agent_pairing_aim), style = MaterialTheme.typography.bodyMedium)
                PairingScanner(
                    modifier = Modifier.fillMaxWidth().weight(1f).clip(RoundedCornerShape(14.dp)),
                    onCode = { key -> onCode(key).also { startFailed = !it } },
                    onInvalidCode = { invalidCode = true },
                    onUnavailable = onUnavailable,
                )
                if (invalidCode || startFailed) {
                    Text(
                        stringResource(if (startFailed) R.string.agent_pairing_start_error else R.string.agent_pairing_invalid_qr),
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(stringResource(android.R.string.cancel))
                    }
                    TextButton(onClick = onManual, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(stringResource(R.string.agent_pairing_manual))
                    }
                }
            }
        }
    }
}

@Composable
private fun ManualPairingDialog(message: Int?, onKey: (ByteArray) -> Boolean, onCancel: () -> Unit) {
    var input by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<Int?>(null) }
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(stringResource(R.string.agent_pairing_manual)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (message != null) Text(stringResource(message))
                Text(stringResource(R.string.agent_pairing_manual_help))
                OutlinedTextField(
                    value = input,
                    onValueChange = {
                        if (it.length <= 40) input = it
                        error = null
                    },
                    label = { Text(stringResource(R.string.agent_pairing_key)) },
                    isError = error != null,
                    supportingText = error?.let { id -> { Text(stringResource(id)) } },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = input.isNotEmpty(),
                onClick = {
                    val key = PairingCode.fromManual(input)
                    if (key == null) {
                        error = R.string.agent_pairing_invalid_key
                    } else {
                        try {
                            if (onKey(key)) input = "" else error = R.string.agent_pairing_start_error
                        } finally {
                            key.fill(0)
                        }
                    }
                },
            ) { Text(stringResource(R.string.agent_pairing_connect)) }
        },
        dismissButton = {
            TextButton(onClick = onCancel) { Text(stringResource(android.R.string.cancel)) }
        },
    )
}
