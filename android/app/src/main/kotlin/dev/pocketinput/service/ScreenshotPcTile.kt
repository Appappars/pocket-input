package dev.pocketinput.service

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast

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
            Toast.makeText(this, PocketInputService.requestTileSnip(), Toast.LENGTH_LONG).show()
        }
        if (isLocked) unlockAndRun(capture) else capture.run()
    }
}
