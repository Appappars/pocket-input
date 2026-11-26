package dev.pocketinput.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import dev.pocketinput.R
import dev.pocketinput.agent.SnipState
import dev.pocketinput.ui.snip.PreparedSnipExport
import dev.pocketinput.ui.snip.SnipExportTarget
import dev.pocketinput.ui.snip.SnipNotificationActivity
import dev.pocketinput.ui.snip.decodeSnipBitmap
import dev.pocketinput.ui.snip.message
import dev.pocketinput.ui.snip.prepareSnipExport
import dev.pocketinput.ui.snip.snipFileResult
import dev.pocketinput.ui.snip.snipShareChooser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class TileSnipRequest(val message: Int) {
    STARTED(R.string.snip_waiting),
    SHOW_IN_APP(R.string.snip_waiting),
    BUSY(R.string.snip_busy),
    INPUT_BLOCKED(R.string.agent_unlock_on_pc),
    NEEDS_AGENT(R.string.snip_tile_needs_agent),
    UNAVAILABLE(R.string.workspace_snip_send_failed),
}

internal class SnipNotifications(
    private val context: Context,
    private val transport: RoutedInput,
) {
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    init {
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, context.getString(R.string.snip_notification_channel), NotificationManager.IMPORTANCE_DEFAULT),
        )
        scope.launch {
            transport.snipState.collect { state ->
                if (state.id == 0L || state.id != transport.tileSnipId) return@collect
                val delivered = when (state) {
                    is SnipState.Ready -> postScreenshot(state)
                    is SnipState.Failed -> postFailure(state.reason.message)
                    is SnipState.Cancelled -> true
                    else -> return@collect
                }
                transport.finishTileSnip(state.id, delivered)
            }
        }
    }

    fun request(desktopId: Int? = null) =
        transport.requestTileSnip(deliverNotification = enabled(), desktopId = desktopId)

    fun close() = scope.cancel()

    private suspend fun postScreenshot(state: SnipState.Ready): Boolean {
        if (!enabled()) return false
        val export = withContext(Dispatchers.IO) {
            snipFileResult { prepareSnipExport(context.cacheDir, state.file, SnipExportTarget.SHARE) }
        } ?: return false
        val thumbnail = withContext(Dispatchers.IO) {
            snipFileResult { decodeSnipBitmap(export.file, maxEdge = 512) }
        }
        val notification = snipFileResult { screenshotNotification(export, thumbnail) } ?: return false
        return post(notification)
    }

    private fun screenshotNotification(export: PreparedSnipExport, thumbnail: Bitmap?): Notification {
        val builder = notificationBuilder().setContentText(context.getString(R.string.snip_notification_received))
            .setContentIntent(
                PendingIntent.getActivity(
                    context, OPEN, SnipNotificationActivity.open(context, export.file), PendingIntent.FLAG_IMMUTABLE,
                ),
            )
            .addAction(
                Notification.Action.Builder(
                    null,
                    context.getString(R.string.snip_share),
                    PendingIntent.getActivity(
                        context, SHARE, snipShareChooser(context, export).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_CANCEL_CURRENT,
                    ),
                ).build(),
            )
        if (thumbnail != null) {
            builder.setLargeIcon(thumbnail)
                .setStyle(Notification.BigPictureStyle().bigPicture(thumbnail).bigLargeIcon(null as Bitmap?))
        }
        return builder.build()
    }

    private fun postFailure(message: Int): Boolean {
        val details = context.getString(message)
        return post(notificationBuilder().setContentText(details).setStyle(Notification.BigTextStyle().bigText(details)).build())
    }

    private fun notificationBuilder() = Notification.Builder(context, CHANNEL)
        .setSmallIcon(R.drawable.pi_monitor)
        .setContentTitle(context.getString(R.string.snip_title))
        .setGroup(CHANNEL)
        .setVisibility(Notification.VISIBILITY_SECRET)
        .setAutoCancel(true)

    private fun enabled(): Boolean {
        val importance = manager.getNotificationChannel(CHANNEL)?.importance ?: NotificationManager.IMPORTANCE_NONE
        return manager.areNotificationsEnabled() && importance != NotificationManager.IMPORTANCE_NONE
    }

    private fun post(notification: Notification): Boolean =
        enabled() && snipFileResult { manager.notify(NOTIFICATION, notification) } != null

    private companion object {
        const val CHANNEL = "windows_screenshots"
        const val NOTIFICATION = 2
        const val OPEN = 1
        const val SHARE = 2
    }
}
