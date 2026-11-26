package dev.pocketinput.ui.share

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import dev.pocketinput.R
import dev.pocketinput.agent.DesktopLink
import dev.pocketinput.agent.DesktopShareTransfer

@Composable
internal fun clipboardPeerName(link: DesktopLink): String =
    link.peer.filterNot { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }
        .take(96).dropLastWhile(Char::isHighSurrogate).ifBlank { stringResource(R.string.share_pc_windows) }

internal val DesktopShareTransfer.Outcome.clipboardCopyMessage: Int
    @StringRes get() = when (this) {
        DesktopShareTransfer.Outcome.COPIED -> R.string.share_pc_copied
        DesktopShareTransfer.Outcome.DISCONNECTED -> R.string.share_pc_disconnected
        DesktopShareTransfer.Outcome.TIMED_OUT -> R.string.share_pc_timeout
        DesktopShareTransfer.Outcome.UNKNOWN -> R.string.share_pc_unknown
        DesktopShareTransfer.Outcome.REJECTED -> R.string.share_pc_rejected
        DesktopShareTransfer.Outcome.BUSY -> R.string.share_pc_busy
        DesktopShareTransfer.Outcome.CLIPBOARD_FAILED -> R.string.share_pc_clipboard_failed
    }
