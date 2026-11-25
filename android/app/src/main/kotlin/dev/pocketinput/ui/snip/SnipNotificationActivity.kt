package dev.pocketinput.ui.snip

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import dev.pocketinput.R
import dev.pocketinput.agent.SnipState
import dev.pocketinput.data.SettingsStore
import dev.pocketinput.ui.theme.PocketInputTheme
import java.io.File

class SnipNotificationActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val name = intent.data?.takeIf { it.scheme == SCHEME }?.schemeSpecificPart
        val file = name?.let { stagedSnip(cacheDir, it, SnipExportTarget.SHARE) }
        if (file == null || !file.isFile) {
            Toast.makeText(this, R.string.snip_preview_failed, Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        val theme = SettingsStore(this).load().theme
        setContent {
            PocketInputTheme(theme) {
                Surface(Modifier.fillMaxSize()) {
                    WindowsSnipOverlay(this@SnipNotificationActivity, SnipState.Ready(1L, file)) { finish() }
                }
            }
        }
    }

    internal companion object {
        private const val SCHEME = "pocketinput-snip"

        fun open(context: Context, file: File) = Intent(context, SnipNotificationActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .setData(Uri.fromParts(SCHEME, file.name, null))
    }
}
