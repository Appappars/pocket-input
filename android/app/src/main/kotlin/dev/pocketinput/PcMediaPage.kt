package dev.pocketinput

import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import dev.pocketinput.hid.LinkSnapshot
import dev.pocketinput.service.PcAudio
import dev.pocketinput.service.RoutedInput
import dev.pocketinput.service.WindowsSnippingResult
import dev.pocketinput.ui.media.ListenOnPhone
import dev.pocketinput.ui.media.MediaRemote
import dev.pocketinput.ui.snip.WindowsSnipProgress

@Composable
internal fun PcMediaPage(transport: RoutedInput?, link: LinkSnapshot, audio: PcAudio?, onBack: () -> Unit) {
    val desktop = transport?.desktop
    val context = LocalContext.current
    MediaRemote(
        link = desktop,
        canSnip = link.canSendInput,
        onSnip = {
            val feedback = when (transport?.openWindowsSnipping(link.sessionId)) {
                WindowsSnippingResult.REQUESTED -> null
                WindowsSnippingResult.SHORTCUT_SENT -> R.string.snip_shortcut_only
                WindowsSnippingResult.BUSY -> R.string.snip_busy
                WindowsSnippingResult.FAILED, null -> R.string.workspace_snip_send_failed
            }
            if (feedback != null) Toast.makeText(context, feedback, Toast.LENGTH_LONG).show()
        },
        snipProgress = { WindowsSnipProgress(transport) },
        onBack = onBack,
        listening = { ListenOnPhone(audio) },
    )
}
