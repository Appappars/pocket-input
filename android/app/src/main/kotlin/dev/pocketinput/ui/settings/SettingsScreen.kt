package dev.pocketinput.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import dev.pocketinput.R
import dev.pocketinput.data.PointerScrollSide
import dev.pocketinput.data.SettingsState
import dev.pocketinput.ui.ScreenHeading
import kotlin.math.roundToInt

private enum class SettingsGroup(val title: Int, val icon: Int) {
    TOUCH(R.string.pref_touch, R.drawable.pi_pad),
    POINTER(R.string.settings_pointer_placement, R.drawable.pi_pointer),
    FEEDBACK(R.string.pref_feedback, R.drawable.pi_hand),
    APPEARANCE(R.string.pref_appearance, R.drawable.pi_settings),
}

@Composable
fun SettingsScreen(state: SettingsState, onChange: (SettingsState) -> Unit, onBack: () -> Unit) {
    var group by rememberSaveable { mutableStateOf<SettingsGroup?>(null) }
    val selected = group
    BackHandler(enabled = selected != null) { group = null }
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 8.dp)) {
        ScreenHeading(stringResource(selected?.title ?: R.string.settings_title), onBack = {
            if (selected == null) onBack() else group = null
        })
        key(selected) {
            Column(
                Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                when (selected) {
                    null -> SettingsGroup.entries.forEach { item ->
                        val summary = when (item) {
                            SettingsGroup.TOUCH -> stringResource(R.string.pref_touch_summary, formatOneDecimal(state.sensitivity), formatOneDecimal(state.scrollGain))
                            SettingsGroup.POINTER -> stringResource(
                                R.string.pref_pointer_summary,
                                stringResource(if (state.pointerScrollSide == PointerScrollSide.LEFT) R.string.settings_pointer_left else R.string.settings_pointer_right),
                            )
                            SettingsGroup.FEEDBACK -> stringResource(if (state.vibration) R.string.pref_haptics_on else R.string.pref_haptics_off)
                            SettingsGroup.APPEARANCE -> stringResource(themeLabel(state.theme))
                        }
                        ListItem(
                            headlineContent = { Text(stringResource(item.title)) },
                            supportingContent = { Text(summary) },
                            leadingContent = { Icon(painterResource(item.icon), null) },
                            trailingContent = { Icon(painterResource(R.drawable.pi_chevron), null) },
                            modifier = Modifier.fillMaxWidth().clickable { group = item },
                        )
                    }
                    SettingsGroup.TOUCH -> TouchSettings(state, onChange)
                    SettingsGroup.POINTER -> PointerPlacementSettings(state, onChange)
                    SettingsGroup.FEEDBACK -> SettingSwitch(stringResource(R.string.settings_vibration), state.vibration) {
                        onChange(state.copy(vibration = it))
                    }
                    SettingsGroup.APPEARANCE -> Column(Modifier.selectableGroup()) {
                        SettingsState.THEMES.forEach { theme ->
                            val active = state.theme == theme
                            Row(
                                Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                    .selectable(selected = active, role = Role.RadioButton, onClick = { onChange(state.copy(theme = theme)) }),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                RadioButton(active, onClick = null)
                                Text(stringResource(themeLabel(theme)))
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun themeLabel(theme: String) = when (theme) {
    SettingsState.THEME_DARK -> R.string.settings_theme_dark
    SettingsState.THEME_LIGHT -> R.string.settings_theme_light
    else -> R.string.settings_theme_system
}

@Composable
private fun TouchSettings(state: SettingsState, onChange: (SettingsState) -> Unit) {
    var advanced by rememberSaveable { mutableStateOf(false) }
    SettingSlider(stringResource(R.string.settings_sensitivity), state.sensitivity,
        SettingsState.SENSITIVITY_MIN..SettingsState.SENSITIVITY_MAX, steps = 37) {
        onChange(state.copy(sensitivity = SettingsState.clampSensitivity(roundTenth(it))))
    }
    SettingSlider(stringResource(R.string.settings_scroll), state.scrollGain,
        SettingsState.SCROLL_MIN..SettingsState.SCROLL_MAX, steps = 27) {
        onChange(state.copy(scrollGain = SettingsState.clampScrollGain(roundTenth(it))))
    }
    SettingSwitch(stringResource(R.string.settings_invert_scroll), state.invertScroll) {
        onChange(state.copy(invertScroll = it))
    }
    HorizontalDivider()
    TextButton(onClick = { advanced = !advanced }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        Text(stringResource(R.string.pref_gesture_thresholds), Modifier.weight(1f))
        Icon(painterResource(if (advanced) R.drawable.pi_down else R.drawable.pi_chevron), null)
    }
    if (advanced) {
        SettingIntSlider(stringResource(R.string.settings_tap_hold), state.tapAndHoldMs,
            SettingsState.TAP_HOLD_MIN_MS..SettingsState.TAP_HOLD_MAX_MS, 10, stringResource(R.string.pref_ms)) {
            onChange(state.copy(tapAndHoldMs = SettingsState.clampTapAndHold(it)))
        }
        SettingIntSlider(stringResource(R.string.settings_long_press), state.longPressMs,
            SettingsState.LONG_PRESS_MIN_MS..SettingsState.LONG_PRESS_MAX_MS, 50, stringResource(R.string.pref_ms)) {
            onChange(state.copy(longPressMs = SettingsState.clampLongPress(it)))
        }
        SettingIntSlider(stringResource(R.string.settings_tap_slop), state.tapSlopDp.roundToInt(),
            SettingsState.TAP_SLOP_MIN_DP.toInt()..SettingsState.TAP_SLOP_MAX_DP.toInt(), 1, "dp") {
            onChange(state.copy(tapSlopDp = SettingsState.clampTapSlop(it.toFloat())))
        }
    }
}

@Composable
private fun SettingSwitch(label: String, checked: Boolean, update: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 52.dp).toggleable(checked, role = Role.Switch, onValueChange = update),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        Switch(checked = checked, onCheckedChange = null)
    }
}

@Composable
private fun SettingSlider(
    label: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    steps: Int,
    onValueChange: (Float) -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(text = label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
            Text(
                text = "×" + formatOneDecimal(value),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        Slider(
            value = value.coerceIn(range.start, range.endInclusive),
            onValueChange = onValueChange,
            valueRange = range,
            steps = steps,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = formatOneDecimal(range.start),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = formatOneDecimal(range.endInclusive),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun SettingIntSlider(
    label: String,
    value: Int,
    range: IntRange,
    step: Int,
    unit: String,
    onValueChange: (Int) -> Unit,
) {
    val coefficients = (range.last - range.first) / step
    Column(modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(text = label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            Text(
                text = "$value $unit",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        Slider(
            value = value.toFloat().coerceIn(range.first.toFloat(), range.last.toFloat()),
            onValueChange = { raw -> onValueChange((raw / step).roundToInt() * step) },
            valueRange = range.first.toFloat()..range.last.toFloat(),
            steps = (coefficients - 1).coerceAtLeast(0),
        )
    }
}

private fun roundTenth(value: Float): Float = (value * 10f).roundToInt() / 10f

private fun formatOneDecimal(value: Float): String {
    val tenths = (value * 10f).roundToInt()
    return "${tenths / 10}.${kotlin.math.abs(tenths % 10)}"
}
