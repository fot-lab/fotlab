package io.github.fotlab.fotlab.feature.studio

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.fotlab.fotlab.R
import kotlin.math.roundToInt
import io.github.fotlab.fotlab.feature.studio.StudioEngine
import io.github.fotlab.fotlab_rawler.CaSettings
import io.github.fotlab.fotlab_rawler.DehazeMergeMode

/**
 * LCP lens-profile user focal-length override dialog. The OK action is owned by the caller (it writes
 * the engine and closes the dialog); this composable only renders the field and reports its value.
 */
@Composable
internal fun LcpFocalDialog(
    value: String,
    onValueChange: (String) -> Unit,
    rawFocalLengthMm: Float?,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(text = stringResource(id = R.string.common_action_ok))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(id = R.string.common_action_cancel))
            }
        },
        title = { Text(text = stringResource(id = R.string.studio_lcp_focal_title)) },
        text = {
            Column {
                Text(
                    text = stringResource(
                        id = R.string.studio_lcp_focal_hint,
                        rawFocalLengthMm?.let { "%.0f".format(it) }
                            ?: stringResource(id = R.string.studio_lcp_focal_unknown),
                        StudioEngine.defaultLcpFocalMm.toInt(),
                    ),
                )
                Spacer(modifier = Modifier.height(8.dp))
                TextField(
                    value = value,
                    onValueChange = onValueChange,
                    label = { Text(text = stringResource(id = R.string.studio_lcp_focal_unit)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                )
            }
        },
    )
}

/** Unsupported-format dialog — a single OK that just dismisses. */
@Composable
internal fun UnsupportedDialog(
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(id = R.string.common_action_ok))
            }
        },
        title = { Text(text = stringResource(id = R.string.studio_unsupported_title)) },
        text = { Text(text = stringResource(id = R.string.studio_unsupported_format)) },
    )
}

/**
 * LCA (chromatic-aberration correction) dialog. Auto mode fits the residual-CA polynomial natively;
 * otherwise the manual red/blue strengths apply. OK is always enabled: auto mode needs no numbers, and
 * an empty manual field parses to 0 (= no shift for that channel). The confirm action is the caller's.
 */
@Composable
internal fun CaDialog(
    enabled: Boolean,
    onEnabledChange: (Boolean) -> Unit,
    auto: Boolean,
    onAutoChange: (Boolean) -> Unit,
    red: String,
    onRedChange: (String) -> Unit,
    blue: String,
    onBlueChange: (String) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(text = stringResource(id = R.string.common_action_ok))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(id = R.string.common_action_cancel))
            }
        },
        title = { Text(text = stringResource(id = R.string.studio_ca_title)) },
        text = {
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(text = stringResource(id = R.string.studio_enable_stage))
                    Spacer(modifier = Modifier.weight(1f))
                    Switch(checked = enabled, onCheckedChange = onEnabledChange)
                }
                Spacer(modifier = Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(text = stringResource(id = R.string.studio_ca_auto_label))
                    Spacer(modifier = Modifier.weight(1f))
                    Switch(checked = auto, onCheckedChange = onAutoChange, enabled = enabled)
                }
                Spacer(modifier = Modifier.height(8.dp))
                TextField(
                    value = red,
                    onValueChange = onRedChange,
                    enabled = enabled && !auto,
                    singleLine = true,
                    placeholder = { Text(text = stringResource(id = R.string.studio_ca_red_hint)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                )
                Spacer(modifier = Modifier.height(8.dp))
                TextField(
                    value = blue,
                    onValueChange = onBlueChange,
                    enabled = enabled && !auto,
                    singleLine = true,
                    placeholder = { Text(text = stringResource(id = R.string.studio_ca_blue_hint)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                )
            }
        },
    )
}

/**
 * ACA (fringe correction) dialog — parameter entry for the two ProPhoto cores, split into two tabs.
 *
 * The two cores are independent on the Rust side (two separate `Option` fields), so each gets its own
 * tab — **Purple** (Unpurple, red:blue ratio bounds) and **Cyan** (Uncyan, green:blue ratio bounds) —
 * with its own enable switch and five-field group. Either tab may be on while the other is off, and a
 * group's fields are editable only while that group's switch is on. An empty or unparseable field
 * falls back to that field's default, so OK is always enabled.
 *
 * The body scrolls within the dialog: the native [AlertDialog] sizes to the content and scrolls
 * vertically when a tab's fields overflow the available height.
 */
@Composable
internal fun AcaDialog(
    purpleEnabled: Boolean,
    onPurpleEnabledChange: (Boolean) -> Unit,
    purpleRadius: String,
    onPurpleRadiusChange: (String) -> Unit,
    purpleIntensity: String,
    onPurpleIntensityChange: (String) -> Unit,
    purpleMinBrightness: String,
    onPurpleMinBrightnessChange: (String) -> Unit,
    purpleMinRatio: String,
    onPurpleMinRatioChange: (String) -> Unit,
    purpleMaxRatio: String,
    onPurpleMaxRatioChange: (String) -> Unit,
    cyanEnabled: Boolean,
    onCyanEnabledChange: (Boolean) -> Unit,
    cyanRadius: String,
    onCyanRadiusChange: (String) -> Unit,
    cyanIntensity: String,
    onCyanIntensityChange: (String) -> Unit,
    cyanMinBrightness: String,
    onCyanMinBrightnessChange: (String) -> Unit,
    cyanMinRatio: String,
    onCyanMinRatioChange: (String) -> Unit,
    cyanMaxRatio: String,
    onCyanMaxRatioChange: (String) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    var selectedTab by remember { mutableStateOf(0) }
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(text = stringResource(id = R.string.common_action_ok))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(id = R.string.common_action_cancel))
            }
        },
        title = { Text(text = stringResource(id = R.string.studio_aca_title)) },
        text = {
            Column {
                Text(text = stringResource(id = R.string.studio_aca_body))
                Spacer(modifier = Modifier.height(8.dp))
                TabRow(selectedTabIndex = selectedTab) {
                    Tab(
                        selected = selectedTab == 0,
                        onClick = { selectedTab = 0 },
                        text = { Text(text = stringResource(id = R.string.studio_aca_purple_label)) },
                    )
                    Tab(
                        selected = selectedTab == 1,
                        onClick = { selectedTab = 1 },
                        text = { Text(text = stringResource(id = R.string.studio_aca_cyan_label)) },
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                // Scrollable group body: the native AlertDialog auto-fits to content height and
                // scrolls vertically when the selected tab's fields overflow the available space.
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    when (selectedTab) {
                        0 -> AcaPurpleGroup(
                            enabled = purpleEnabled,
                            onEnabledChange = onPurpleEnabledChange,
                            radius = purpleRadius,
                            onRadiusChange = onPurpleRadiusChange,
                            intensity = purpleIntensity,
                            onIntensityChange = onPurpleIntensityChange,
                            minBrightness = purpleMinBrightness,
                            onMinBrightnessChange = onPurpleMinBrightnessChange,
                            minRatio = purpleMinRatio,
                            onMinRatioChange = onPurpleMinRatioChange,
                            maxRatio = purpleMaxRatio,
                            onMaxRatioChange = onPurpleMaxRatioChange,
                        )
                        else -> AcaCyanGroup(
                            enabled = cyanEnabled,
                            onEnabledChange = onCyanEnabledChange,
                            radius = cyanRadius,
                            onRadiusChange = onCyanRadiusChange,
                            intensity = cyanIntensity,
                            onIntensityChange = onCyanIntensityChange,
                            minBrightness = cyanMinBrightness,
                            onMinBrightnessChange = onCyanMinBrightnessChange,
                            minRatio = cyanMinRatio,
                            onMinRatioChange = onCyanMinRatioChange,
                            maxRatio = cyanMaxRatio,
                            onMaxRatioChange = onCyanMaxRatioChange,
                        )
                    }
                }
            }
        },
    )
}

/** Purple (Unpurple) parameter group — enable switch plus the five red:blue fields. */
@Composable
private fun AcaPurpleGroup(
    enabled: Boolean,
    onEnabledChange: (Boolean) -> Unit,
    radius: String,
    onRadiusChange: (String) -> Unit,
    intensity: String,
    onIntensityChange: (String) -> Unit,
    minBrightness: String,
    onMinBrightnessChange: (String) -> Unit,
    minRatio: String,
    onMinRatioChange: (String) -> Unit,
    maxRatio: String,
    onMaxRatioChange: (String) -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(text = stringResource(id = R.string.studio_aca_purple_label))
        Spacer(modifier = Modifier.weight(1f))
        Switch(checked = enabled, onCheckedChange = onEnabledChange)
    }
    Spacer(modifier = Modifier.height(8.dp))
    AcaField(
        value = radius,
        onValueChange = onRadiusChange,
        enabled = enabled,
        hint = stringResource(id = R.string.studio_aca_radius_hint),
    )
    Spacer(modifier = Modifier.height(8.dp))
    AcaField(
        value = intensity,
        onValueChange = onIntensityChange,
        enabled = enabled,
        hint = stringResource(id = R.string.studio_aca_intensity_hint),
    )
    Spacer(modifier = Modifier.height(8.dp))
    AcaField(
        value = minBrightness,
        onValueChange = onMinBrightnessChange,
        enabled = enabled,
        hint = stringResource(id = R.string.studio_aca_min_brightness_hint),
    )
    Spacer(modifier = Modifier.height(8.dp))
    AcaField(
        value = minRatio,
        onValueChange = onMinRatioChange,
        enabled = enabled,
        hint = stringResource(id = R.string.studio_aca_purple_min_ratio_hint),
    )
    Spacer(modifier = Modifier.height(8.dp))
    AcaField(
        value = maxRatio,
        onValueChange = onMaxRatioChange,
        enabled = enabled,
        hint = stringResource(id = R.string.studio_aca_purple_max_ratio_hint),
    )
}

/** Cyan (Uncyan) parameter group — enable switch plus the five green:blue fields. */
@Composable
private fun AcaCyanGroup(
    enabled: Boolean,
    onEnabledChange: (Boolean) -> Unit,
    radius: String,
    onRadiusChange: (String) -> Unit,
    intensity: String,
    onIntensityChange: (String) -> Unit,
    minBrightness: String,
    onMinBrightnessChange: (String) -> Unit,
    minRatio: String,
    onMinRatioChange: (String) -> Unit,
    maxRatio: String,
    onMaxRatioChange: (String) -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(text = stringResource(id = R.string.studio_aca_cyan_label))
        Spacer(modifier = Modifier.weight(1f))
        Switch(checked = enabled, onCheckedChange = onEnabledChange)
    }
    Spacer(modifier = Modifier.height(8.dp))
    AcaField(
        value = radius,
        onValueChange = onRadiusChange,
        enabled = enabled,
        hint = stringResource(id = R.string.studio_aca_radius_hint),
    )
    Spacer(modifier = Modifier.height(8.dp))
    AcaField(
        value = intensity,
        onValueChange = onIntensityChange,
        enabled = enabled,
        hint = stringResource(id = R.string.studio_aca_intensity_hint),
    )
    Spacer(modifier = Modifier.height(8.dp))
    AcaField(
        value = minBrightness,
        onValueChange = onMinBrightnessChange,
        enabled = enabled,
        hint = stringResource(id = R.string.studio_aca_min_brightness_hint),
    )
    Spacer(modifier = Modifier.height(8.dp))
    AcaField(
        value = minRatio,
        onValueChange = onMinRatioChange,
        enabled = enabled,
        hint = stringResource(id = R.string.studio_aca_cyan_min_ratio_hint),
    )
    Spacer(modifier = Modifier.height(8.dp))
    AcaField(
        value = maxRatio,
        onValueChange = onMaxRatioChange,
        enabled = enabled,
        hint = stringResource(id = R.string.studio_aca_cyan_max_ratio_hint),
    )
}

/** One decimal [TextField] row of the ACA dialog, shared by all five parameters. */
@Composable
private fun AcaField(
    value: String,
    onValueChange: (String) -> Unit,
    enabled: Boolean,
    hint: String,
) {
    TextField(
        value = value,
        onValueChange = onValueChange,
        enabled = enabled,
        singleLine = true,
        placeholder = { Text(text = hint) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
    )
}

/**
 * Clipping dialog — the switch IS the parameter; there is no numeric field, and OK is always enabled.
 */
@Composable
internal fun ClippingDialog(
    enabled: Boolean,
    onEnabledChange: (Boolean) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(text = stringResource(id = R.string.common_action_ok))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(id = R.string.common_action_cancel))
            }
        },
        title = { Text(text = stringResource(id = R.string.studio_clipping_title)) },
        text = {
            Column {
                Text(text = stringResource(id = R.string.studio_clipping_body))
                Spacer(modifier = Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(text = stringResource(id = R.string.studio_enable_stage))
                    Spacer(modifier = Modifier.weight(1f))
                    Switch(checked = enabled, onCheckedChange = onEnabledChange)
                }
            }
        },
    )
}

/**
 * OKLab highlight-compression dialog — the switch IS the parameter; there is no numeric field, and OK
 * is always enabled.
 *
 * Two switches, one per output. The roll-off itself is a single stage running in **camera space**
 * (after white balance, before the camera
→
working matrix), but whether it is *worth* running
 * depends on where the render is going: rolling off the sRGB presentation is what stops the
 * encoder's per-channel clamp from freezing a hue error, while the ProPhoto grade wants its own
 * desaturated (not clamped) highlights. The native side picks the sub-switch that matches the
 * output space the stage dictionary already selects, so the two knobs cannot contradict the render.
 */
@Composable
internal fun OklabDialog(
    srgbEnabled: Boolean,
    onSrgbEnabledChange: (Boolean) -> Unit,
    prophotoEnabled: Boolean,
    onProphotoEnabledChange: (Boolean) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(text = stringResource(id = R.string.common_action_ok))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(id = R.string.common_action_cancel))
            }
        },
        title = { Text(text = stringResource(id = R.string.studio_oklab_title)) },
        text = {
            Column {
                Text(text = stringResource(id = R.string.studio_oklab_body))
                Spacer(modifier = Modifier.height(12.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(text = stringResource(id = R.string.studio_oklab_srgb))
                    Spacer(modifier = Modifier.weight(1f))
                    Switch(checked = srgbEnabled, onCheckedChange = onSrgbEnabledChange)
                }
                Spacer(modifier = Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(text = stringResource(id = R.string.studio_oklab_prophoto))
                    Spacer(modifier = Modifier.weight(1f))
                    Switch(checked = prophotoEnabled, onCheckedChange = onProphotoEnabledChange)
                }
            }
        },
    )
}

/**
 * Exposure dialog. The enable switch gates *application*, not editing — the value field is always
 * editable and the clip-bound row shares the switch's enabled state. OK is disabled when the switch is
 * ON and any of the three fields is not a parseable number. The metering pass is delegated to the
 * caller via [onMeter]; [isMetering] drives the "Calculating…" label.
 */
@Composable
internal fun ExposureDialog(
    enabled: Boolean,
    onEnabledChange: (Boolean) -> Unit,
    ev: String,
    onEvChange: (String) -> Unit,
    clipLower: String,
    onClipLowerChange: (String) -> Unit,
    clipUpper: String,
    onClipUpperChange: (String) -> Unit,
    isMetering: Boolean,
    meteringModes: List<Pair<String, ImageVector>>,
    onMeter: (String) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val confirmEnabled = !enabled || (
        ev.toFloatOrNull() != null &&
            clipLower.toFloatOrNull() != null &&
            clipUpper.toFloatOrNull() != null
        )
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(enabled = confirmEnabled, onClick = onConfirm) {
                Text(text = stringResource(id = R.string.common_action_ok))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(id = R.string.common_action_cancel))
            }
        },
        title = { Text(text = stringResource(id = R.string.studio_exposure_title)) },
        text = {
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(text = stringResource(id = R.string.studio_enable_stage))
                    Spacer(modifier = Modifier.weight(1f))
                    Switch(checked = enabled, onCheckedChange = onEnabledChange)
                }
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TextField(
                        value = clipLower,
                        onValueChange = onClipLowerChange,
                        enabled = enabled,
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                        label = { Text(text = stringResource(id = R.string.studio_exposure_clip_lower)) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    )
                    TextField(
                        value = clipUpper,
                        onValueChange = onClipUpperChange,
                        enabled = enabled,
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                        label = { Text(text = stringResource(id = R.string.studio_exposure_clip_upper)) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                TextField(
                    value = ev,
                    onValueChange = onEvChange,
                    singleLine = true,
                    placeholder = { Text(text = stringResource(id = R.string.studio_exposure_hint)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                )
                Spacer(modifier = Modifier.height(12.dp))
                Text(text = stringResource(id = if (isMetering) R.string.studio_exposure_metering_calculating else R.string.studio_exposure_metering))
                Spacer(modifier = Modifier.height(4.dp))
                Row(modifier = Modifier.horizontalScroll(rememberScrollState())) {
                    meteringModes.forEach { (mode, icon) ->
                        IconButton(onClick = { onMeter(mode) }) {
                            Icon(imageVector = icon, contentDescription = mode)
                        }
                    }
                }
            }
        },
    )
}

/**
 * Parse a signed decimal typed into a dialog field.
 *
 * Android has no "signed decimal" keyboard type — `KeyboardType.Decimal` requests
 * `TYPE_NUMBER_FLAG_DECIMAL` without `TYPE_NUMBER_FLAG_SIGNED`, so the minus key is absent on most
 * IMEs. The tint field therefore uses the text keyboard (the only layout that can always produce a
 * `-`), and this parser normalises the ASCII `-`/`+` together with the Unicode minus `−` (U+2212)
 * that some IMEs emit. One parser serves the dialog's OK-enablement check and [StudioScreen]'s
 * confirm path.
 */
internal fun parseSignedDecimal(text: String): Float? =
    text.trim().replace('\u2212', '-').toFloatOrNull()

/**
 * White-balance input dialog: the two orthogonal axes of white balance in one place, each with its
 * **own switch** — the switch is the reset control, not a special value typed into the field.
 *
 * * **Temperature** — the blue↔yellow (Kelvin) axis. The title carries the as-shot CCT estimated
 *   from the decoded multipliers; the field lets the user enter any target Kelvin, projected to
 *   camera multipliers by the caller. Switch OFF clears the field, reports `null` to the caller and
 *   short-circuits the native temperature projection, so the render stays on the as-shot path.
 * * **Tint** — the green↔magenta axis, orthogonal to temperature: signed stops of R/B gain
 *   (±4, positive magenta/redder, negative greener). Its own switch OFF reports `null`, short-
 *   circuits the native action matrix, and restores the as-shot reference value in the field —
 *   displayed but not applied. ON applies the entered value on whichever base the temperature
 *   selects, with or without a Kelvin override.
 *
 * The two switches are independent: either, both, or neither can be on. OK is disabled while a
 * field whose switch is on is unparseable (Kelvin must also be `> 0`, since it is a temperature),
 * and only the caller writes when a value is confirmed (`setWhiteBalance` clamps the tint band).
 */
@Composable
internal fun WhiteBalanceDialog(
    value: String,
    onValueChange: (String) -> Unit,
    kelvinEnabled: Boolean,
    onKelvinEnabledChange: (Boolean) -> Unit,
    tint: String,
    onTintChange: (String) -> Unit,
    tintEnabled: Boolean,
    onTintEnabledChange: (Boolean) -> Unit,
    asShotKelvin: Float,
    asShotTint: Float,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val asShotLabel = if (asShotKelvin > 0f) asShotKelvin.roundToInt().toString() else "–"
    val confirmEnabled = (!kelvinEnabled ||
        value.trim().toFloatOrNull()?.let { it > 0f } == true) &&
        (!tintEnabled || (tint.isBlank() || parseSignedDecimal(tint) != null))
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(enabled = confirmEnabled, onClick = onConfirm) {
                Text(text = stringResource(id = R.string.common_action_ok))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(id = R.string.common_action_cancel))
            }
        },
        title = { Text(text = stringResource(id = R.string.studio_wb_title, asShotLabel)) },
        text = {
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(text = stringResource(id = R.string.studio_wb_kelvin_label))
                    Spacer(modifier = Modifier.weight(1f))
                    Switch(
                        checked = kelvinEnabled,
                        onCheckedChange = { on ->
                            onKelvinEnabledChange(on)
                            // The switch is the reset: turning it off drops the entered value so
                            // the dialog cannot come back with a stale temperature, and turning it
                            // on seeds the as-shot estimate so the field is not left empty.
                            onValueChange(
                                when {
                                    !on -> ""
                                    value.isNotBlank() -> value
                                    asShotKelvin > 0f -> asShotKelvin.roundToInt().toString()
                                    else -> ""
                                },
                            )
                        },
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                TextField(
                    value = value,
                    onValueChange = onValueChange,
                    enabled = kelvinEnabled,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text(text = stringResource(id = R.string.studio_wb_hint)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
                Spacer(modifier = Modifier.height(12.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(text = stringResource(id = R.string.studio_wb_tint_label))
                    Spacer(modifier = Modifier.weight(1f))
                    Switch(
                        checked = tintEnabled,
                        onCheckedChange = { on ->
                            onTintEnabledChange(on)
                            // Turning the switch off restores the camera's decoded tint as a
                            // reference value instead of emptying the field; the engine still
                            // receives null, so the value is displayed but never applied.
                            onTintChange(
                                when {
                                    !on -> asShotTint.toString()
                                    tint.isNotBlank() -> tint
                                    else -> asShotTint.toString()
                                },
                            )
                        },
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                TextField(
                    value = tint,
                    onValueChange = onTintChange,
                    enabled = tintEnabled,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text(text = stringResource(id = R.string.studio_wb_tint_hint)) },
                    // Text, not Decimal: the tint is signed and only a text layout guarantees a
                    // minus key on every IME (see parseSignedDecimal).
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text),
                )
            }
        },
    )
}

/**
 * Denoise dialog. The enable switch has priority over the strength value — when OFF the stage is
 * skipped regardless of the field; when ON the parsed sensitivity multiplier is applied. OK is
 * disabled unless the switch is ON with a parseable number.
 */
@Composable
internal fun DenoiseDialog(
    enabled: Boolean,
    onEnabledChange: (Boolean) -> Unit,
    strength: String,
    onStrengthChange: (String) -> Unit,
    bm3dEnabled: Boolean,
    onBm3dEnabledChange: (Boolean) -> Unit,
    bm3dStrength: String,
    onBm3dStrengthChange: (String) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val confirmEnabled = (!enabled || strength.toFloatOrNull() != null) &&
        (!bm3dEnabled || bm3dStrength.toFloatOrNull() != null)
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(enabled = confirmEnabled, onClick = onConfirm) {
                Text(text = stringResource(id = R.string.common_action_ok))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(id = R.string.common_action_cancel))
            }
        },
        title = { Text(text = stringResource(id = R.string.studio_denoise_title)) },
        text = {
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(text = stringResource(id = R.string.studio_enable_stage))
                    Spacer(modifier = Modifier.weight(1f))
                    Switch(checked = enabled, onCheckedChange = onEnabledChange)
                }
                Spacer(modifier = Modifier.height(8.dp))
                TextField(
                    value = strength,
                    onValueChange = onStrengthChange,
                    enabled = enabled,
                    singleLine = true,
                    placeholder = { Text(text = stringResource(id = R.string.studio_denoise_hint)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                )
                Spacer(modifier = Modifier.height(12.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(text = stringResource(id = R.string.studio_denoise_bm3d_label))
                    Spacer(modifier = Modifier.weight(1f))
                    Switch(checked = bm3dEnabled, onCheckedChange = onBm3dEnabledChange)
                }
                Spacer(modifier = Modifier.height(8.dp))
                TextField(
                    value = bm3dStrength,
                    onValueChange = onBm3dStrengthChange,
                    enabled = bm3dEnabled,
                    singleLine = true,
                    placeholder = { Text(text = stringResource(id = R.string.studio_denoise_bm3d_hint)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                )
            }
        },
    )
}

/**
 * Dehaze dialog. The enable switch has priority over the strength / percentile values; when OFF the
 * stage is skipped regardless of the fields; when ON both the blend and the haze-floor percentile are
 * applied. OK is disabled unless the switch is ON with both fields parseable. The merge mode is a
 * read-only field opening a DropdownMenu of the four modes; the selection is held in [mergeMode].
 */
@Composable
internal fun DehazeDialog(
    enabled: Boolean,
    onEnabledChange: (Boolean) -> Unit,
    strength: String,
    onStrengthChange: (String) -> Unit,
    percentile: String,
    onPercentileChange: (String) -> Unit,
    radiusDark: String,
    onRadiusDarkChange: (String) -> Unit,
    radiusGuide: String,
    onRadiusGuideChange: (String) -> Unit,
    mergeMode: DehazeMergeMode,
    onMergeModeChange: (DehazeMergeMode) -> Unit,
    mergeMenuOpen: Boolean,
    onMergeMenuOpenChange: (Boolean) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val confirmEnabled = !enabled ||
        (strength.toFloatOrNull() != null && percentile.toFloatOrNull() != null)
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(enabled = confirmEnabled, onClick = onConfirm) {
                Text(text = stringResource(id = R.string.common_action_ok))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(id = R.string.common_action_cancel))
            }
        },
        title = { Text(text = stringResource(id = R.string.studio_dehaze_title)) },
        text = {
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(text = stringResource(id = R.string.studio_enable_stage))
                    Spacer(modifier = Modifier.weight(1f))
                    Switch(checked = enabled, onCheckedChange = onEnabledChange)
                }
                Spacer(modifier = Modifier.height(8.dp))
                TextField(
                    value = strength,
                    onValueChange = onStrengthChange,
                    enabled = enabled,
                    singleLine = true,
                    placeholder = { Text(text = stringResource(id = R.string.studio_dehaze_strength_hint)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                )
                Spacer(modifier = Modifier.height(8.dp))
                TextField(
                    value = percentile,
                    onValueChange = onPercentileChange,
                    enabled = enabled,
                    singleLine = true,
                    placeholder = { Text(text = stringResource(id = R.string.studio_dehaze_percentile_hint)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                )
                Spacer(modifier = Modifier.height(8.dp))
                TextField(
                    value = radiusDark,
                    onValueChange = onRadiusDarkChange,
                    enabled = enabled,
                    singleLine = true,
                    placeholder = { Text(text = stringResource(id = R.string.studio_dehaze_radius_dark_hint)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
                Spacer(modifier = Modifier.height(8.dp))
                TextField(
                    value = radiusGuide,
                    onValueChange = onRadiusGuideChange,
                    enabled = enabled,
                    singleLine = true,
                    placeholder = { Text(text = stringResource(id = R.string.studio_dehaze_radius_guide_hint)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
                Spacer(modifier = Modifier.height(8.dp))
                Box {
                    TextField(
                        value = when (mergeMode) {
                            DehazeMergeMode.EACH -> stringResource(id = R.string.studio_dehaze_merge_each)
                            DehazeMergeMode.BLUE -> stringResource(id = R.string.studio_dehaze_merge_blue)
                            DehazeMergeMode.MIN -> stringResource(id = R.string.studio_dehaze_merge_min)
                            DehazeMergeMode.AVG -> stringResource(id = R.string.studio_dehaze_merge_avg)
                        },
                        onValueChange = { },
                        readOnly = true,
                        enabled = enabled,
                        singleLine = true,
                        label = { Text(text = stringResource(id = R.string.studio_dehaze_merge_label)) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = enabled) { onMergeMenuOpenChange(true) },
                    )
                    DropdownMenu(
                        expanded = mergeMenuOpen,
                        onDismissRequest = { onMergeMenuOpenChange(false) },
                    ) {
                        DropdownMenuItem(
                            text = { Text(text = stringResource(id = R.string.studio_dehaze_merge_each)) },
                            onClick = { onMergeModeChange(DehazeMergeMode.EACH); onMergeMenuOpenChange(false) },
                        )
                        DropdownMenuItem(
                            text = { Text(text = stringResource(id = R.string.studio_dehaze_merge_blue)) },
                            onClick = { onMergeModeChange(DehazeMergeMode.BLUE); onMergeMenuOpenChange(false) },
                        )
                        DropdownMenuItem(
                            text = { Text(text = stringResource(id = R.string.studio_dehaze_merge_min)) },
                            onClick = { onMergeModeChange(DehazeMergeMode.MIN); onMergeMenuOpenChange(false) },
                        )
                        DropdownMenuItem(
                            text = { Text(text = stringResource(id = R.string.studio_dehaze_merge_avg)) },
                            onClick = { onMergeModeChange(DehazeMergeMode.AVG); onMergeMenuOpenChange(false) },
                        )
                    }
                }
            }
        },
    )
}

/** Grade-fork error dialog (an unreadable .cube LUT, or a grader failure). */
@Composable
internal fun GradeErrorDialog(
    message: String,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(id = R.string.common_action_ok))
            }
        },
        title = { Text(text = stringResource(id = R.string.studio_grade_error_title)) },
        text = { Text(text = message) },
    )
}
