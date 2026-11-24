package dev.pocketinput.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.pocketinput.R
import dev.pocketinput.data.PointerKeyboardCorner
import dev.pocketinput.data.PointerScrollSide
import dev.pocketinput.data.SettingsState

@Composable
internal fun PointerPlacementSettings(state: SettingsState, onChange: (SettingsState) -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            stringResource(R.string.settings_pointer_placement),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.semantics { heading() },
        )
        PlacementChoices(
            title = stringResource(R.string.settings_pointer_scroll_side),
            choices = PointerScrollSide.entries,
            selected = state.pointerScrollSide,
            label = {
                stringResource(when (it) {
                    PointerScrollSide.LEFT -> R.string.settings_pointer_left
                    PointerScrollSide.RIGHT -> R.string.settings_pointer_right
                })
            },
            onSelect = { onChange(state.copy(pointerScrollSide = it)) },
        )
        PlacementChoices(
            title = stringResource(R.string.settings_pointer_keyboard_corner),
            choices = PointerKeyboardCorner.entries,
            selected = state.pointerKeyboardCorner,
            label = {
                stringResource(when (it) {
                    PointerKeyboardCorner.TOP_LEFT -> R.string.settings_pointer_top_left
                    PointerKeyboardCorner.TOP_RIGHT -> R.string.settings_pointer_top_right
                    PointerKeyboardCorner.BOTTOM_LEFT -> R.string.settings_pointer_bottom_left
                    PointerKeyboardCorner.BOTTOM_RIGHT -> R.string.settings_pointer_bottom_right
                })
            },
            onSelect = { onChange(state.copy(pointerKeyboardCorner = it)) },
        )
    }
}

@Composable
private fun <T> PlacementChoices(
    title: String,
    choices: List<T>,
    selected: T,
    label: @Composable (T) -> String,
    onSelect: (T) -> Unit,
) {
    Column(Modifier.selectableGroup()) {
        Text(title, style = MaterialTheme.typography.titleSmall)
        for (choice in choices) {
            val checked = choice == selected
            Row(
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(
                    selected = checked,
                    role = Role.RadioButton,
                    onClick = { if (!checked) onSelect(choice) },
                ),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = checked, onClick = null)
                Text(label(choice), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
            }
        }
    }
}
