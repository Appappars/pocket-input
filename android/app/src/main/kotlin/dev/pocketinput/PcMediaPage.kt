package dev.pocketinput

import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import dev.pocketinput.service.RoutedInput
import dev.pocketinput.service.WindowsSnippingResult
import dev.pocketinput.ui.media.ListenOnPhone
import dev.pocketinput.ui.media.MediaRemote

@Composable
internal fun PcMediaPage(transport: RoutedInput?, id: Long, onTrackpad: () -> Unit, onBack: () -> Unit) {
    val link = transport?.desktop
    val context = LocalContext.current
    MediaRemote(link, onSnip = {
        when (transport?.openWindowsSnipping(id)) {
            WindowsSnippingResult.REQUESTED -> onTrackpad()
            WindowsSnippingResult.SHORTCUT_SENT -> Toast.makeText(context, R.string.snip_shortcut_only, Toast.LENGTH_LONG).show()
            else -> Toast.makeText(context, R.string.workspace_snip_send_failed, Toast.LENGTH_SHORT).show()
        }
    }, onBack = onBack, listening = { ListenOnPhone(link) })
}
