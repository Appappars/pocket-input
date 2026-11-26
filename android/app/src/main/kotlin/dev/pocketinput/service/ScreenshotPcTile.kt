package dev.pocketinput.service

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import dev.pocketinput.MainActivity

class ScreenshotPcTile : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        qsTile?.apply {
            state = Tile.STATE_INACTIVE
            updateTile()
        }
    }

    override fun onClick() {
        super.onClick()
        val capture = Runnable {
            val request = PocketInputService.requestTileSnip()
            if (request == TileSnipRequest.SHOW_IN_APP) openPreview()
            Toast.makeText(this, request.message, Toast.LENGTH_LONG).show()
        }
        if (isLocked) unlockAndRun(capture) else capture.run()
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    @Suppress("DEPRECATION")
    private fun openPreview() {
        val open = Intent(this, MainActivity::class.java).addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP,
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startActivityAndCollapse(PendingIntent.getActivity(this, OPEN_PREVIEW_REQUEST, open, PendingIntent.FLAG_IMMUTABLE))
        } else {
            startActivityAndCollapse(open)
        }
    }

    private companion object {
        const val OPEN_PREVIEW_REQUEST = 1
    }
}
