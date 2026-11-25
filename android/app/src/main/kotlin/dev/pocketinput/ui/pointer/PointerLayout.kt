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
internal fun PointerLayout(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        content = { content() },
    )
}

@Composable
internal fun PointerCaptureLayout(
    step: Int,
    header: @Composable () -> Unit,
    guide: @Composable () -> Unit,
    instrument: @Composable (Dp, Boolean) -> Unit,
    feedback: @Composable () -> Unit,
    secondaryActions: @Composable () -> Unit,
    primaryAction: @Composable () -> Unit,
) {
    val scroll = rememberScrollState()
    LaunchedEffect(step) { scroll.scrollTo(0) }
    Column(
        Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        header()
        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
            val plotHeight = (maxHeight * 0.52f).coerceIn(152.dp, 340.dp)
            val instrumentFirst = maxHeight < 330.dp || LocalDensity.current.fontScale >= 1.35f
            Column(
                Modifier.fillMaxWidth().verticalScroll(scroll),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (!instrumentFirst) guide()
                instrument(plotHeight, instrumentFirst)
                feedback()
                if (instrumentFirst) guide()
                secondaryActions()
            }
        }
        primaryAction()
    }
}
