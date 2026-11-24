package dev.pocketinput.ui.pointer

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp

@Composable
internal fun PointerLayout(content: @Composable () -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        content = { content() },
    )
}

@Composable
internal fun PointerCaptureLayout(
    instructions: @Composable () -> Unit,
    instrument: @Composable () -> Unit,
    primaryAction: @Composable () -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        if (maxHeight < 145.dp) {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                primaryAction()
                instructions()
                Box(Modifier.fillMaxWidth().height(220.dp)) { instrument() }
            }
        } else {
            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
                    val compact = maxHeight < 280.dp || LocalDensity.current.fontScale >= 1.4f
                    val content = if (compact) Modifier.verticalScroll(rememberScrollState()) else Modifier.fillMaxSize()
                    Column(content.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        instructions()
                        val area = if (compact) Modifier.height(220.dp) else Modifier.weight(1f)
                        Box(area.fillMaxWidth()) { instrument() }
                    }
                }
                primaryAction()
            }
        }
    }
}
