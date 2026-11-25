package dev.pocketinput.ui.pointer

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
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
    step: Int,
    guide: @Composable () -> Unit,
    instrument: @Composable (Dp) -> Unit,
    feedback: @Composable () -> Unit,
    secondaryActions: @Composable () -> Unit,
    primaryAction: @Composable () -> Unit,
) {
    val scroll = rememberScrollState()
    LaunchedEffect(step) { scroll.scrollTo(0) }
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
            val plotHeight = (maxHeight * 0.52f).coerceIn(152.dp, 340.dp)
            val instrumentFirst = maxHeight < 330.dp || LocalDensity.current.fontScale >= 1.35f
            Column(
                Modifier.fillMaxWidth().verticalScroll(scroll),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (!instrumentFirst) guide()
                feedback()
                instrument(plotHeight)
                if (instrumentFirst) guide()
                secondaryActions()
            }
        }
        primaryAction()
    }
}
