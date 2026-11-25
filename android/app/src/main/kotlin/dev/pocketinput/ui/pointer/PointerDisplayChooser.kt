package dev.pocketinput.ui.pointer

import androidx.compose.foundation.layout.Box
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import dev.pocketinput.R

@Composable
internal fun PointerDisplayChooser(displays: List<PointerDisplay>, selected: PointerDisplay, choose: (Int) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { expanded = true }) {
            Text(pointerDisplayLabel(selected, displays))
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            displays.forEachIndexed { index, display ->
                DropdownMenuItem(text = { Text(displayName(display, index)) }, onClick = {
                    expanded = false
                    choose(display.id)
                })
            }
        }
    }
}

@Composable
internal fun pointerDisplayLabel(display: PointerDisplay, displays: List<PointerDisplay>): String =
    displayName(display, displays.indexOfFirst { it.id == display.id }.coerceAtLeast(0))

@Composable
private fun displayName(display: PointerDisplay, index: Int): String =
    if (display.primary) stringResource(R.string.pointer_primary_display, display.width, display.height)
    else stringResource(R.string.pointer_display_number, index + 1, display.width, display.height)
