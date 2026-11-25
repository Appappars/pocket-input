package dev.pocketinput.ui.share

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import dev.pocketinput.MainActivity
import dev.pocketinput.R
import dev.pocketinput.agent.DesktopLink
import dev.pocketinput.agent.DesktopShareTransfer
import dev.pocketinput.data.SettingsStore
import dev.pocketinput.service.PocketInputService
import dev.pocketinput.ui.theme.PocketInputTheme
import java.io.IOException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class ShareToPcActivity : ComponentActivity() {
    private lateinit var share: IncomingShare
    private var service by mutableStateOf<PocketInputService?>(null)
    private var waitingForService by mutableStateOf(false)
    private var serviceBound = false
    private var sending by mutableStateOf(false)
    private var progress by mutableStateOf<Float?>(null)
    private var receipt by mutableStateOf<Int?>(null)
    private var copied by mutableStateOf(false)
    private var sendJob: Job? = null

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            service = (binder as? PocketInputService.LocalBinder)?.service
            waitingForService = false
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            waitingForService = false
        }

        override fun onBindingDied(name: ComponentName?) {
            releaseBinding()
        }

        override fun onNullBinding(name: ComponentName?) {
            releaseBinding()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        share = IncomingShare.fromIntent(this, intent)
        val settings = SettingsStore(this).load()
        setContent {
            BackHandler { closeShare() }
            PocketInputTheme(settings.theme) {
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    Content()
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        if (share !is IncomingShare.Invalid && !serviceBound) {
            serviceBound = bindService(Intent(this, PocketInputService::class.java), connection, 0)
            waitingForService = serviceBound
        }
    }

    override fun onDestroy() {
        releaseBinding()
        super.onDestroy()
    }

    private fun releaseBinding() {
        if (serviceBound) unbindService(connection)
        serviceBound = false
        service = null
        waitingForService = false
    }

    private fun openConnection() {
        startActivity(Intent(this, MainActivity::class.java).addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP,
        ))
        finish()
    }

    private fun closeShare() {
        sendJob?.cancel()
        finish()
    }

    private fun send(link: DesktopLink) {
        if (sending || copied || service?.transport?.desktop !== link || !link.connected.value) return
        sending = true
        progress = null
        receipt = null
        sendJob = lifecycleScope.launch {
            try {
                val (format, data) = when (val item = share) {
                    is IncomingShare.Text -> DesktopShareTransfer.TEXT to checkNotNull(encodeShareText(item.value))
                    is IncomingShare.Image -> {
                        val png = withTimeoutOrNull(30_000L) { item.encode(this@ShareToPcActivity) }
                            ?: throw IOException()
                        DesktopShareTransfer.PNG to png
                    }
                    is IncomingShare.Invalid -> return@launch
                }
                progress = 0f
                val result = DesktopShareTransfer.send(link, format, data) { progress = it }
                receipt = when (result) {
                    DesktopShareTransfer.Outcome.COPIED -> R.string.share_pc_copied
                    DesktopShareTransfer.Outcome.DISCONNECTED -> R.string.share_pc_disconnected
                    DesktopShareTransfer.Outcome.TIMED_OUT -> R.string.share_pc_timeout
                    DesktopShareTransfer.Outcome.UNKNOWN -> R.string.share_pc_unknown
                    DesktopShareTransfer.Outcome.REJECTED -> R.string.share_pc_rejected
                    DesktopShareTransfer.Outcome.BUSY -> R.string.share_pc_busy
                    DesktopShareTransfer.Outcome.CLIPBOARD_FAILED -> R.string.share_pc_clipboard_failed
                }
                copied = result == DesktopShareTransfer.Outcome.COPIED
            } catch (_: ShareImageTooLarge) {
                receipt = R.string.share_pc_too_large
            } catch (_: SecurityException) {
                receipt = R.string.share_pc_unreadable
            } catch (_: IOException) {
                receipt = R.string.share_pc_unreadable
            } catch (_: IllegalArgumentException) {
                receipt = R.string.share_pc_unreadable
            } finally {
                sending = false
            }
        }
    }

    @Composable
    private fun Content() {
        val link = service?.transport?.desktop
        val active = if (link != null) link.connected.collectAsState().value else false
        var selected by remember(link) { mutableStateOf(false) }
        val ready = link != null && active && !sending && !copied
        Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.TopCenter) {
            Column(
                modifier = Modifier.widthIn(max = 480.dp).fillMaxWidth()
                    .verticalScroll(rememberScrollState()).padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text(
                    stringResource(R.string.share_pc_title),
                    Modifier.semantics { heading() },
                    style = MaterialTheme.typography.headlineSmall,
                )
                SharePreview(share)
                if (share !is IncomingShare.Invalid && !copied) {
                    if (link != null && active) {
                        val name = link.peer.filterNot { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }
                            .take(96).ifBlank { stringResource(R.string.share_pc_windows) }
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(stringResource(R.string.share_pc_recipient), style = MaterialTheme.typography.titleMedium)
                            Row(
                                Modifier.fillMaxWidth().heightIn(min = 56.dp)
                                    .selectable(selected, enabled = ready, role = Role.RadioButton) { selected = true },
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                RadioButton(selected = selected, onClick = null, enabled = ready)
                                Text(name, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    } else if (!sending) {
                        val label = if (waitingForService) R.string.share_pc_checking else R.string.share_pc_no_connection
                        Text(stringResource(label), Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                        if (!waitingForService) {
                            TextButton(onClick = ::openConnection, modifier = Modifier.heightIn(min = 48.dp)) {
                                Text(stringResource(R.string.share_pc_open))
                            }
                        }
                    }
                    if (sending) {
                        val fraction = progress
                        val label = when (fraction) {
                            null -> R.string.share_pc_preparing
                            1f -> R.string.share_pc_confirming
                            else -> R.string.share_pc_sending
                        }
                        Text(
                            stringResource(label),
                            Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        )
                        if (fraction == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                        else LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                    }
                    if (link != null && active && !sending) {
                        Button(
                            onClick = { send(link) },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                            enabled = selected && ready,
                        ) { Text(stringResource(R.string.share_pc_copy)) }
                    }
                }
                receipt?.let {
                    Text(
                        stringResource(it),
                        Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        color = if (copied) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error,
                    )
                }
                TextButton(onClick = ::closeShare, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(if (sending && progress != 1f) R.string.share_pc_cancel else R.string.share_pc_close))
                }
            }
        }
    }
}

@Composable
private fun SharePreview(share: IncomingShare) {
    when (share) {
        is IncomingShare.Invalid -> {
            val message = when (share) {
                IncomingShare.Invalid.UNSUPPORTED -> R.string.share_pc_unsupported
                IncomingShare.Invalid.TOO_LARGE -> R.string.share_pc_too_large
                IncomingShare.Invalid.UNREADABLE -> R.string.share_pc_unreadable
            }
            Text(stringResource(message), color = MaterialTheme.colorScheme.error)
        }
        else -> Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (share is IncomingShare.Text) {
                    Text(stringResource(R.string.share_pc_text), style = MaterialTheme.typography.titleMedium)
                    val excerpt = share.value.trim()
                    val preview = excerpt.take(512).dropLastWhile(Char::isHighSurrogate)
                    Text(
                        if (preview.isBlank()) stringResource(R.string.share_pc_whitespace)
                        else if (preview.length < excerpt.length) "$preview…"
                        else preview,
                        maxLines = 6, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium,
                    )
                } else {
                    Text(stringResource(R.string.share_pc_image), style = MaterialTheme.typography.titleMedium)
                }
            }
        }
    }
}
