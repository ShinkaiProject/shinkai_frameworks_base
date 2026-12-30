/*
 * Copyright (C) 2026 The LineageOS Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.systemui.qs.ui.composable

import android.content.ContentResolver
import android.database.ContentObserver
import android.media.AudioManager
import android.os.UserHandle
import android.provider.Settings
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.android.compose.PlatformSliderDefaults
import com.android.compose.theme.LocalAndroidColorScheme
import com.android.settingslib.volume.shared.model.RingerMode
import com.android.systemui.res.R
import com.android.systemui.volume.panel.component.volume.slider.ui.viewmodel.AudioStreamSliderViewModel
import com.android.systemui.volume.panel.component.volume.ui.composable.VolumeSlider
import kotlinx.coroutines.flow.StateFlow

private const val KEY_VOLUME_SLIDER_MODE = "qs_show_volume_slider"
private const val KEY_VOLUME_SLIDER_POSITION = "qs_volume_slider_position"
private const val KEY_SHOW_RINGER_MODE = "qs_show_ringer_mode"
private const val KEY_BRIGHTNESS_SLIDER_MODE = "qs_show_brightness_slider"
private const val KEY_BRIGHTNESS_SLIDER_POSITION = "qs_brightness_slider_position"
private const val KEY_SHOW_AUTO_BRIGHTNESS = "qs_show_auto_brightness"
private const val KEY_MEDIA_PLAYER_POSITION = "qs_media_player_position"
private const val KEY_QS_SINGLE_TONE = "qs_single_tone"
private const val KEY_QS_ONEUI_LAYOUT = "qs_oneui_layout"

internal const val VOLUME_SLIDER_MODE_NEVER = 0
internal const val VOLUME_SLIDER_MODE_EXPANDED = 1
internal const val VOLUME_SLIDER_MODE_ALWAYS = 2

internal const val BRIGHTNESS_SLIDER_MODE_NEVER = 0
internal const val BRIGHTNESS_SLIDER_MODE_EXPANDED = 1
internal const val BRIGHTNESS_SLIDER_MODE_ALWAYS = 2

internal const val MEDIA_PLAYER_POSITION_BOTTOM = 0
internal const val MEDIA_PLAYER_POSITION_ABOVE_SLIDERS = 1
internal const val MEDIA_PLAYER_POSITION_TOP = 2

@Composable
internal fun QsBrightnessSliderRow(
    showAutoBrightness: Boolean,
    modifier: Modifier = Modifier,
    slider: @Composable (Modifier) -> Unit,
) {
    if (!showAutoBrightness) {
        slider(modifier.fillMaxWidth())
        return
    }
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        slider(Modifier.weight(1f))
        Spacer(Modifier.width(8.dp))
        AutoBrightnessButton()
    }
}

@Composable
private fun AutoBrightnessButton() {
    val context = LocalContext.current
    val cr = remember { context.contentResolver }

    fun readAutoBrightness(): Boolean =
        runCatching {
            Settings.System.getIntForUser(
                cr,
                Settings.System.SCREEN_BRIGHTNESS_MODE,
                Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL,
                UserHandle.USER_CURRENT,
            ) == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
        }.getOrElse { false }

    var isAuto by remember { mutableStateOf(readAutoBrightness()) }

    DisposableEffect(Unit) {
        val observer =
            object : ContentObserver(null) {
                override fun onChange(selfChange: Boolean) {
                    context.mainExecutor.execute { isAuto = readAutoBrightness() }
                }
            }
        cr.registerContentObserver(
            Settings.System.getUriFor(Settings.System.SCREEN_BRIGHTNESS_MODE),
            false,
            observer,
            UserHandle.USER_ALL,
        )
        onDispose { cr.unregisterContentObserver(observer) }
    }

    val backgroundColor by
        animateColorAsState(
            targetValue =
                if (isAuto) {
                    MaterialTheme.colorScheme.primary
                } else {
                    LocalAndroidColorScheme.current.surfaceEffect1
                }
        )
    val iconTint by
        animateColorAsState(
            targetValue =
                if (isAuto) {
                    MaterialTheme.colorScheme.onPrimary
                } else {
                    MaterialTheme.colorScheme.onSurface
                }
        )
    val iconRes =
        if (isAuto) {
            R.drawable.ic_qs_autobrightness
        } else {
            R.drawable.ic_qs_autobrightness_off
        }

    IconButton(
        onClick = {
            val nextMode =
                if (isAuto) {
                    Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
                } else {
                    Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
                }
            runCatching {
                Settings.System.putIntForUser(
                    cr,
                    Settings.System.SCREEN_BRIGHTNESS_MODE,
                    nextMode,
                    UserHandle.USER_CURRENT,
                )
            }
            isAuto = !isAuto
        },
        modifier = Modifier.size(52.dp).clip(CircleShape).background(backgroundColor),
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = stringResource(R.string.accessibility_brightness),
            tint = iconTint,
        )
    }
}

@Composable
internal fun QsVolumeSliderRow(
    viewModel: AudioStreamSliderViewModel,
    ringerMode: StateFlow<RingerMode>,
    onRingerModeClicked: () -> Unit,
    showRingerMode: Boolean,
    modifier: Modifier = Modifier,
) {
    val volumeSliderState by viewModel.slider.collectAsStateWithLifecycle()
    val currentRingerMode by ringerMode.collectAsStateWithLifecycle()

    VolumeSlider(
        modifier = modifier,
        showLabel = false,
        state = volumeSliderState,
        onValueChange = { newValue: Float ->
            viewModel.onValueChanged(volumeSliderState, newValue)
        },
        onValueChangeFinished = { viewModel.onValueChangeFinished() },
        onIconTapped = { viewModel.toggleMuted(volumeSliderState) },
        sliderColors = PlatformSliderDefaults.defaultPlatformSliderColors(),
        hapticsViewModelFactory = viewModel.getSliderHapticsViewModelFactory(),
        dimensions = QuickSettingsShade.Dimensions.VolumeSliderDimensions,
        button =
            if (showRingerMode) {
                {
                    RingerModeButton(
                        ringerMode = currentRingerMode.value,
                        onClick = onRingerModeClicked,
                    )
                }
            } else {
                null
            },
    )
}

@Composable
private fun RingerModeButton(
    ringerMode: Int,
    onClick: () -> Unit,
) {
    val isSilent = ringerMode == AudioManager.RINGER_MODE_SILENT
    val backgroundColor by
        animateColorAsState(
            targetValue =
                if (isSilent) {
                    LocalAndroidColorScheme.current.surfaceEffect1
                } else {
                    MaterialTheme.colorScheme.primary
                }
        )
    val iconTint by
        animateColorAsState(
            targetValue =
                if (isSilent) {
                    MaterialTheme.colorScheme.onSurface
                } else {
                    MaterialTheme.colorScheme.onPrimary
                }
        )
    val (painterRes, contentDescriptionRes) =
        when (ringerMode) {
            AudioManager.RINGER_MODE_VIBRATE ->
                R.drawable.ic_volume_ringer_vibrate to R.string.accessibility_ringer_vibrate
            AudioManager.RINGER_MODE_SILENT ->
                R.drawable.ic_speaker_mute to R.string.accessibility_ringer_silent
            else -> R.drawable.ic_speaker_on to R.string.stream_ring
        }

    IconButton(
        onClick = onClick,
        modifier = Modifier.size(52.dp).clip(CircleShape).background(backgroundColor),
    ) {
        Icon(
            painter = painterResource(painterRes),
            contentDescription = stringResource(contentDescriptionRes),
            tint = iconTint,
        )
    }
}

@Composable
internal fun rememberQsVolumeSettings(): QsVolumeSettings {
    val context = LocalContext.current
    val cr = remember { context.contentResolver }

    fun readCurrent() =
        QsVolumeSettings(
            volumeMode =
                cr.readIntSetting(KEY_VOLUME_SLIDER_MODE, VOLUME_SLIDER_MODE_NEVER)
                    .coerceIn(VOLUME_SLIDER_MODE_NEVER, VOLUME_SLIDER_MODE_ALWAYS),
            sliderAtTop = cr.readIntSetting(KEY_VOLUME_SLIDER_POSITION, 0) == 0,
            showRingerMode = cr.readIntSetting(KEY_SHOW_RINGER_MODE, 0) != 0,
        )

    var state by remember { mutableStateOf(readCurrent()) }

    DisposableEffect(Unit) {
        val observer =
            object : ContentObserver(null) {
                override fun onChange(selfChange: Boolean) {
                    context.mainExecutor.execute { state = readCurrent() }
                }
            }

        cr.registerContentObserver(
            Settings.System.getUriFor(KEY_VOLUME_SLIDER_MODE),
            false,
            observer,
            UserHandle.USER_ALL,
        )
        cr.registerContentObserver(
            Settings.System.getUriFor(KEY_VOLUME_SLIDER_POSITION),
            false,
            observer,
            UserHandle.USER_ALL,
        )
        cr.registerContentObserver(
            Settings.System.getUriFor(KEY_SHOW_RINGER_MODE),
            false,
            observer,
            UserHandle.USER_ALL,
        )

        onDispose { cr.unregisterContentObserver(observer) }
    }

    return state
}

@Composable
internal fun rememberQsBrightnessSettings(): QsBrightnessSettings {
    val context = LocalContext.current
    val cr = remember { context.contentResolver }

    fun readCurrent() =
        QsBrightnessSettings(
            showSlider =
                cr.readIntSetting(KEY_BRIGHTNESS_SLIDER_MODE, BRIGHTNESS_SLIDER_MODE_EXPANDED)
                    .coerceIn(BRIGHTNESS_SLIDER_MODE_NEVER, BRIGHTNESS_SLIDER_MODE_ALWAYS),
            sliderAtTop = cr.readIntSetting(KEY_BRIGHTNESS_SLIDER_POSITION, 0) == 0,
            showAutoBrightness = cr.readIntSetting(KEY_SHOW_AUTO_BRIGHTNESS, 0) != 0,
        )

    var state by remember { mutableStateOf(readCurrent()) }

    DisposableEffect(Unit) {
        val observer =
            object : ContentObserver(null) {
                override fun onChange(selfChange: Boolean) {
                    context.mainExecutor.execute { state = readCurrent() }
                }
            }

        cr.registerContentObserver(
            Settings.System.getUriFor(KEY_BRIGHTNESS_SLIDER_MODE),
            false,
            observer,
            UserHandle.USER_ALL,
        )
        cr.registerContentObserver(
            Settings.System.getUriFor(KEY_BRIGHTNESS_SLIDER_POSITION),
            false,
            observer,
            UserHandle.USER_ALL,
        )
        cr.registerContentObserver(
            Settings.System.getUriFor(KEY_SHOW_AUTO_BRIGHTNESS),
            false,
            observer,
            UserHandle.USER_ALL,
        )

        onDispose { cr.unregisterContentObserver(observer) }
    }

    return state
}

@Composable
internal fun rememberQsMediaPlayerPosition(): Int {
    val context = LocalContext.current
    val cr = remember { context.contentResolver }

    fun readCurrent() =
        cr.readIntSetting(KEY_MEDIA_PLAYER_POSITION, MEDIA_PLAYER_POSITION_BOTTOM)
            .coerceIn(MEDIA_PLAYER_POSITION_BOTTOM, MEDIA_PLAYER_POSITION_TOP)

    var state by remember { mutableStateOf(readCurrent()) }

    DisposableEffect(Unit) {
        val observer =
            object : ContentObserver(null) {
                override fun onChange(selfChange: Boolean) {
                    context.mainExecutor.execute { state = readCurrent() }
                }
            }

        cr.registerContentObserver(
            Settings.System.getUriFor(KEY_MEDIA_PLAYER_POSITION),
            false,
            observer,
            UserHandle.USER_ALL,
        )

        onDispose { cr.unregisterContentObserver(observer) }
    }

    return state
}

@Composable
internal fun rememberQsSingleTone(): Boolean {
    val context = LocalContext.current
    val cr = remember { context.contentResolver }

    fun readCurrent() =
        cr.readIntSetting(KEY_QS_SINGLE_TONE, 0) != 0 ||
            cr.readIntSetting(KEY_QS_ONEUI_LAYOUT, 0) != 0

    var state by remember { mutableStateOf(readCurrent()) }

    DisposableEffect(Unit) {
        val observer =
            object : ContentObserver(null) {
                override fun onChange(selfChange: Boolean) {
                    context.mainExecutor.execute { state = readCurrent() }
                }
            }

        runCatching {
            cr.registerContentObserver(
                Settings.System.getUriFor(KEY_QS_SINGLE_TONE),
                false,
                observer,
                UserHandle.USER_ALL,
            )
            cr.registerContentObserver(
                Settings.System.getUriFor(KEY_QS_ONEUI_LAYOUT),
                false,
                observer,
                UserHandle.USER_ALL,
            )
        }

        onDispose { runCatching { cr.unregisterContentObserver(observer) } }
    }

    return state
}

@Composable
internal fun rememberQsOneUiLayout(): Boolean {
    val context = LocalContext.current
    val cr = remember { context.contentResolver }

    fun readCurrent() = cr.readIntSetting(KEY_QS_ONEUI_LAYOUT, 0) != 0

    var state by remember { mutableStateOf(readCurrent()) }

    DisposableEffect(Unit) {
        val observer =
            object : ContentObserver(null) {
                override fun onChange(selfChange: Boolean) {
                    context.mainExecutor.execute { state = readCurrent() }
                }
            }

        runCatching {
            cr.registerContentObserver(
                Settings.System.getUriFor(KEY_QS_ONEUI_LAYOUT),
                false,
                observer,
                UserHandle.USER_ALL,
            )
        }

        onDispose { runCatching { cr.unregisterContentObserver(observer) } }
    }

    return state
}

private fun ContentResolver.readIntSetting(key: String, defaultValue: Int): Int =
    runCatching { Settings.System.getIntForUser(this, key, defaultValue, UserHandle.USER_CURRENT) }
        .getOrElse { defaultValue }

internal data class QsVolumeSettings(
    val volumeMode: Int,
    val sliderAtTop: Boolean,
    val showRingerMode: Boolean,
)

internal data class QsBrightnessSettings(
    val showSlider: Int,
    val sliderAtTop: Boolean,
    val showAutoBrightness: Boolean,
)
