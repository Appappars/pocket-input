package dev.pocketinput

import android.view.Window
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.core.view.WindowCompat

@Composable
internal fun PocketSurface(window: Window, content: @Composable () -> Unit) {
    val background = MaterialTheme.colorScheme.background
    LaunchedEffect(background) {
        window.statusBarColor = background.toArgb()
        window.navigationBarColor = background.toArgb()
        val light = background.luminance() > 0.5f
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = light
            isAppearanceLightNavigationBars = light
        }
    }
    Surface(modifier = Modifier.fillMaxSize(), color = background) {
        content()
    }
}
