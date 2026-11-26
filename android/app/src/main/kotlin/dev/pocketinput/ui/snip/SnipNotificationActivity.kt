package dev.pocketinput.ui.snip

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.Uri
import android.os.Bundle
import android.os.IBinder
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import dev.pocketinput.R
import dev.pocketinput.agent.SnipState
import dev.pocketinput.data.SettingsStore
import dev.pocketinput.service.PocketInputService
import dev.pocketinput.ui.theme.PocketInputTheme
import java.io.File

class SnipNotificationActivity : ComponentActivity() {
    private var service by mutableStateOf<PocketInputService?>(null)
    private var serviceBound = false
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            service = (binder as? PocketInputService.LocalBinder)?.service
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
        }

        override fun onBindingDied(name: ComponentName?) = releaseBinding()

        override fun onNullBinding(name: ComponentName?) = releaseBinding()
    }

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
                    WindowsSnipOverlay(
                        this@SnipNotificationActivity,
                        SnipState.Ready(1L, file),
                        currentDesktop = { service?.transport?.desktop },
                    ) { finish() }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        if (!isFinishing && !serviceBound) {
            serviceBound = true
            if (!bindService(Intent(this, PocketInputService::class.java), connection, 0)) releaseBinding()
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
    }

    internal companion object {
        private const val SCHEME = "pocketinput-snip"

        fun open(context: Context, file: File) = Intent(context, SnipNotificationActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .setData(Uri.fromParts(SCHEME, file.name, null))
    }
}
