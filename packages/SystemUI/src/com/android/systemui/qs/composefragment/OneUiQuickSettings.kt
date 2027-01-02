/*
 * Copyright (C) 2026 Shinkai Project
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

package com.android.systemui.qs.composefragment

import android.content.Context
import android.content.res.Configuration
import android.service.quicksettings.Tile
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.android.compose.animation.Expandable
import com.android.compose.animation.scene.ContentScope
import com.android.compose.modifiers.thenIf
import com.android.compose.theme.LocalAndroidColorScheme
import com.android.systemui.common.shared.model.Icon as SysUiIcon
import com.android.systemui.common.ui.compose.Icon as SysUiComposeIcon
import com.android.systemui.plugins.qs.QSTile
import com.android.systemui.qs.composefragment.ui.GridAnchor
import com.android.systemui.qs.footer.ui.viewmodel.FooterActionsButtonViewModel
import com.android.systemui.qs.footer.ui.viewmodel.FooterActionsViewModel
import com.android.systemui.qs.panels.ui.compose.infinitegrid.SmallTileContent
import com.android.systemui.qs.panels.ui.viewmodel.TileViewModel
import com.android.systemui.qs.shared.ui.QuickSettings.Elements
import com.android.systemui.qs.tileimpl.QSTileImpl
import com.android.systemui.res.R

private const val ONE_UI_GRID_COLUMNS = 4
private const val ONE_UI_GRID_ROWS = 2
private const val ONE_UI_LANDSCAPE_GRID_ROWS = 3

private val WIFI_SPECS = setOf("internet", "wifi")
private val BT_SPECS = setOf("bt", "bluetooth")

@Composable
internal fun ContentScope.OneUiQuickSettingsContent(
    tiles: List<TileViewModel>,
    listening: () -> Boolean,
    footerActionsViewModel: FooterActionsViewModel,
    onEditClicked: () -> Unit,
    brightnessSlider: @Composable () -> Unit,
    volumeSlider: @Composable () -> Unit,
    showMedia: Boolean,
    enableRevealEffect: Boolean = false,
    modifier: Modifier = Modifier,
) {
    // Partition tiles: pinned Wi-Fi & Bluetooth pills at top, rest in the 4x2 circular grid card.
    val (pinnedTiles, gridTiles) =
        remember(tiles) {
            val wifiTile = tiles.firstOrNull { it.spec.spec in WIFI_SPECS }
            val btTile = tiles.firstOrNull { it.spec.spec in BT_SPECS && it !== wifiTile }
            val pinned = listOfNotNull(wifiTile, btTile)
            val effectivePinned =
                if (pinned.size == 2) {
                    pinned
                } else {
                    (pinned + tiles.filter { it !in pinned }).take(2)
                }
            val remaining = tiles.filter { it !in effectivePinned }
            effectivePinned to remaining
        }

    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val isMediaAnimating: () -> Boolean = { isAlwaysComposedContentVisible() }

    Box(modifier = modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(if (isLandscape) 8.dp else 12.dp),
        ) {
            // 1. Top-right action icons row (Edit, Settings, Power)
            OneUiTopActionRow(
                footerActionsViewModel = footerActionsViewModel,
                onEditClicked = onEditClicked,
            )

            Box(modifier = Modifier.fillMaxWidth()) {
                GridAnchor()

                if (isLandscape) {
                    // Landscape 2-column One UI layout:
                    // left = Wi-Fi & Bluetooth pills + circular tiles card,
                    // right = brightness/volume sliders card + media player card
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            if (pinnedTiles.isNotEmpty()) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    pinnedTiles.forEach { tileViewModel ->
                                        key(tileViewModel.spec) {
                                            OneUiPinnedPillTile(
                                                tileViewModel = tileViewModel,
                                                listening = listening,
                                                modifier = Modifier.weight(1f),
                                            )
                                        }
                                    }
                                }
                            }

                            if (gridTiles.isNotEmpty()) {
                                OneUiCircularTilesCard(
                                    tiles = gridTiles,
                                    listening = listening,
                                    rows = ONE_UI_LANDSCAPE_GRID_ROWS,
                                    allowExpand = false,
                                    modifier = Modifier.element(Elements.QuickSettingsTiles),
                                )
                            }
                        }

                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            OneUiSlidersCard(
                                brightnessSlider = brightnessSlider,
                                volumeSlider = volumeSlider,
                            )
                            OneUiMediaCard(animate = isMediaAnimating)
                        }
                    }
                } else {
                    // Portrait single-column One UI layout
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        if (pinnedTiles.isNotEmpty()) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                pinnedTiles.forEach { tileViewModel ->
                                    key(tileViewModel.spec) {
                                        OneUiPinnedPillTile(
                                            tileViewModel = tileViewModel,
                                            listening = listening,
                                            modifier = Modifier.weight(1f),
                                        )
                                    }
                                }
                            }
                        }

                        if (gridTiles.isNotEmpty()) {
                            OneUiCircularTilesCard(
                                tiles = gridTiles,
                                listening = listening,
                                allowExpand = true,
                                modifier = Modifier.element(Elements.QuickSettingsTiles),
                            )
                        }

                        OneUiSlidersCard(
                            brightnessSlider = brightnessSlider,
                            volumeSlider = volumeSlider,
                        )
                        OneUiMediaCard(animate = isMediaAnimating)
                    }
                }
            }
        }
    }
}

@Composable
private fun OneUiSlidersCard(
    brightnessSlider: @Composable () -> Unit,
    volumeSlider: @Composable () -> Unit,
    modifier: Modifier = Modifier,
) {
    val cardColor = LocalAndroidColorScheme.current.surfaceEffect1
    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(28.dp))
                .background(cardColor)
                .padding(horizontal = 14.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        brightnessSlider()
        volumeSlider()
    }
}

@Composable
private fun OneUiTopActionRow(
    footerActionsViewModel: FooterActionsViewModel,
    onEditClicked: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val settingsButton by
        footerActionsViewModel.settings.collectAsStateWithLifecycle(initialValue = null)
    val powerButton = footerActionsViewModel.power
    val iconTint = MaterialTheme.colorScheme.onSurface

    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.End,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(
            onClick = onEditClicked,
            modifier = Modifier.size(40.dp),
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_edit),
                contentDescription = stringResource(R.string.accessibility_quick_settings_edit),
                tint = iconTint,
                modifier = Modifier.size(20.dp),
            )
        }

        Spacer(Modifier.width(4.dp))

        settingsButton?.let { button ->
            OneUiFooterActionIcon(button = button, tint = iconTint)
            Spacer(Modifier.width(4.dp))
        }

        powerButton?.let { button ->
            OneUiFooterActionIcon(button = button, tint = iconTint)
        }
    }
}

@Composable
private fun OneUiFooterActionIcon(
    button: FooterActionsButtonViewModel,
    tint: Color,
) {
    Expandable(
        color = Color.Transparent,
        contentColor = tint,
        shape = CircleShape,
        onClick = { button.onClick(it) },
        modifier = Modifier.size(40.dp),
    ) {
        Box(
            modifier = Modifier.size(40.dp),
            contentAlignment = Alignment.Center,
        ) {
            SysUiComposeIcon(
                icon = button.icon,
                tint = tint,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun OneUiPinnedPillTile(
    tileViewModel: TileViewModel,
    listening: () -> Boolean,
    modifier: Modifier = Modifier,
) {
    BindTileListening(tileViewModel, listening)
    val state by tileViewModel.state.collectAsStateWithLifecycle(tileViewModel.currentState)
    val isActive = state.state == Tile.STATE_ACTIVE
    val cardColor = LocalAndroidColorScheme.current.surfaceEffect1
    val onSurface = MaterialTheme.colorScheme.onSurface
    val onSurfaceVariant = MaterialTheme.colorScheme.onSurfaceVariant

    val circleBgState =
        animateColorAsState(
            targetValue =
                if (isActive) {
                    MaterialTheme.colorScheme.primary
                } else {
                    onSurface.copy(alpha = 0.12f)
                },
            label = "OneUiPinnedCircleBg",
        )
    val iconColor =
        if (isActive) {
            MaterialTheme.colorScheme.onPrimary
        } else {
            onSurface
        }
    val onClick = remember(tileViewModel) { { tileViewModel.mainClick(tileViewModel.expandable) } }
    val onLongClick =
        remember(tileViewModel) { { tileViewModel.settingsClick(tileViewModel.expandable) } }
    val iconProvider: Context.() -> SysUiIcon =
        remember(state.icon, state.iconSupplier) { { resolveTileIcon(state) } }

    Row(
        modifier =
            modifier
                .height(70.dp)
                .clip(RoundedCornerShape(35.dp))
                .background(cardColor)
                .combinedClickable(
                    onClick = onClick,
                    onLongClick = onLongClick,
                )
                .padding(start = 12.dp, end = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            modifier =
                Modifier.size(46.dp).drawBehind { drawCircle(color = circleBgState.value) },
            contentAlignment = Alignment.Center,
        ) {
            SmallTileContent(
                iconProvider = iconProvider,
                color = iconColor,
                size = { 22.dp },
            )
        }

        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = state.label?.toString().orEmpty(),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Medium,
                color = onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val secondary = state.secondaryLabel?.toString().orEmpty()
            if (secondary.isNotEmpty()) {
                Text(
                    text = secondary,
                    style = MaterialTheme.typography.bodySmall,
                    color = onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun ContentScope.OneUiCircularTilesCard(
    tiles: List<TileViewModel>,
    listening: () -> Boolean,
    rows: Int = ONE_UI_GRID_ROWS,
    allowExpand: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val pageSize = ONE_UI_GRID_COLUMNS * rows
    val pages = remember(tiles, pageSize) { tiles.chunked(pageSize) }
    val allRows = remember(tiles) { tiles.chunked(ONE_UI_GRID_COLUMNS) }
    val canExpand = allowExpand && tiles.size > pageSize
    var isExpanded by remember(allowExpand) { mutableStateOf(false) }
    val pagerState = rememberPagerState(initialPage = 0) { pages.size.coerceAtLeast(1) }
    val isCompactRows = rows > ONE_UI_GRID_ROWS

    LaunchedEffect(listening, pagerState, allowExpand) {
        snapshotFlow { listening() }.collect { isListening ->
            if (isListening) {
                isExpanded = false
                if (pagerState.currentPage != 0) {
                    pagerState.scrollToPage(0)
                }
            }
        }
    }

    val cardColor = LocalAndroidColorScheme.current.surfaceEffect1
    val onSurface = MaterialTheme.colorScheme.onSurface
    val dragThresholdPx = with(LocalDensity.current) { 20.dp.toPx() }

    val handleDragModifier =
        Modifier.pointerInput(canExpand) {
            var accumulatedDragY = 0f
            detectVerticalDragGestures(
                onDragStart = { accumulatedDragY = 0f },
                onVerticalDrag = { _, dragAmount ->
                    accumulatedDragY += dragAmount
                    if (!isExpanded && accumulatedDragY >= dragThresholdPx) {
                        isExpanded = true
                        accumulatedDragY = 0f
                    } else if (isExpanded && accumulatedDragY <= -dragThresholdPx) {
                        isExpanded = false
                        accumulatedDragY = 0f
                    }
                },
                onDragEnd = { accumulatedDragY = 0f },
                onDragCancel = { accumulatedDragY = 0f },
            )
        }

    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(28.dp))
                .background(cardColor)
                .thenIf(canExpand && layoutState.isIdle(contentKey)) {
                    Modifier.animateContentSize(
                        animationSpec =
                            spring(
                                dampingRatio = Spring.DampingRatioNoBouncy,
                                stiffness = Spring.StiffnessMediumLow,
                            )
                    )
                }
                .padding(
                    top = if (isCompactRows) 12.dp else 18.dp,
                    bottom =
                        when {
                            canExpand -> 8.dp
                            pages.size > 1 -> if (isCompactRows) 10.dp else 12.dp
                            else -> if (isCompactRows) 12.dp else 18.dp
                        },
                ),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(if (isCompactRows) 8.dp else if (canExpand) 10.dp else 12.dp),
    ) {
        if (isExpanded && canExpand) {
            // Expanded state (portrait only): show all tiles in a multi-row 4-column circular grid
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                allRows.forEach { rowTiles ->
                    OneUiTileRow(
                        rowTiles = rowTiles,
                        listening = listening,
                    )
                }
            }
        } else {
            // Collapsed / landscape state: 4xN paginated grid
            HorizontalPager(
                state = pagerState,
                beyondViewportPageCount = 0,
                contentPadding = PaddingValues(horizontal = 12.dp),
                pageSpacing = 12.dp,
                key = { it },
                modifier = Modifier.fillMaxWidth(),
            ) { pageIndex ->
                val pageTiles = pages.getOrElse(pageIndex) { emptyList() }
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(if (isCompactRows) 10.dp else 16.dp),
                ) {
                    val tileSize = if (isCompactRows) 52.dp else 56.dp
                    for (rowIdx in 0 until rows) {
                        val start = rowIdx * ONE_UI_GRID_COLUMNS
                        val rowTiles =
                            if (start < pageTiles.size) {
                                pageTiles.subList(
                                    start,
                                    (start + ONE_UI_GRID_COLUMNS).coerceAtMost(pageTiles.size),
                                )
                            } else {
                                emptyList()
                            }
                        OneUiTileRow(
                            rowTiles = rowTiles,
                            listening = listening,
                            tileSize = tileSize,
                        )
                    }
                }
            }
        }

        if (canExpand) {
            // Portrait: expand/collapse trigger on the bottom pill handle (drag or tap)
            Box(
                modifier =
                    Modifier.fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .then(handleDragModifier)
                        .clickable { isExpanded = !isExpanded }
                        .padding(vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier =
                        Modifier.width(if (isExpanded) 42.dp else 32.dp)
                            .height(4.dp)
                            .clip(CircleShape)
                            .background(onSurface.copy(alpha = 0.32f))
                )
            }
        } else if (pages.size > 1) {
            // Landscape (expand locked): subtle page indicator dots for HorizontalPager
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                for (index in pages.indices) {
                    val isCurrent = pagerState.currentPage == index
                    Box(
                        modifier =
                            Modifier.size(if (isCurrent) 6.dp else 5.dp)
                                .clip(CircleShape)
                                .background(
                                    onSurface.copy(alpha = if (isCurrent) 0.72f else 0.25f)
                                )
                    )
                }
            }
        }
    }
}

@Composable
private fun OneUiTileRow(
    rowTiles: List<TileViewModel>,
    listening: () -> Boolean,
    tileSize: androidx.compose.ui.unit.Dp = 56.dp,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        for (colIdx in 0 until ONE_UI_GRID_COLUMNS) {
            val tile = rowTiles.getOrNull(colIdx)
            Box(
                modifier = Modifier.weight(1f),
                contentAlignment = Alignment.Center,
            ) {
                if (tile != null) {
                    key(tile.spec) {
                        OneUiCircularTileButton(
                            tileViewModel = tile,
                            listening = listening,
                            tileSize = tileSize,
                        )
                    }
                } else {
                    Spacer(Modifier.size(tileSize))
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun OneUiCircularTileButton(
    tileViewModel: TileViewModel,
    listening: () -> Boolean,
    tileSize: androidx.compose.ui.unit.Dp = 56.dp,
    modifier: Modifier = Modifier,
) {
    BindTileListening(tileViewModel, listening)
    val state by tileViewModel.state.collectAsStateWithLifecycle(tileViewModel.currentState)
    val isActive = state.state == Tile.STATE_ACTIVE
    val isUnavailable = state.state == Tile.STATE_UNAVAILABLE
    val onSurface = MaterialTheme.colorScheme.onSurface

    val bgColorState =
        animateColorAsState(
            targetValue =
                when {
                    isActive -> MaterialTheme.colorScheme.primary
                    isUnavailable -> onSurface.copy(alpha = 0.06f)
                    else -> onSurface.copy(alpha = 0.14f)
                },
            label = "OneUiCircleTileBg",
        )
    val iconColor =
        when {
            isActive -> MaterialTheme.colorScheme.onPrimary
            isUnavailable -> onSurface.copy(alpha = 0.38f)
            else -> onSurface
        }
    val onClick =
        remember(tileViewModel, state.handlesSecondaryClick) {
            {
                if (state.handlesSecondaryClick) {
                    tileViewModel.toggleClick()
                } else {
                    tileViewModel.mainClick(tileViewModel.expandable)
                }
            }
        }
    val onLongClick =
        remember(tileViewModel) { { tileViewModel.settingsClick(tileViewModel.expandable) } }
    val iconProvider: Context.() -> SysUiIcon =
        remember(state.icon, state.iconSupplier) { { resolveTileIcon(state) } }

    Box(
        modifier =
            modifier
                .size(tileSize)
                .clip(CircleShape)
                .drawBehind { drawCircle(color = bgColorState.value) }
                .combinedClickable(
                    onClick = onClick,
                    onLongClick = onLongClick,
                ),
        contentAlignment = Alignment.Center,
    ) {
        SmallTileContent(
            iconProvider = iconProvider,
            color = iconColor,
            size = { 24.dp },
        )
    }
}

@Composable
private fun BindTileListening(
    tileViewModel: TileViewModel,
    listening: () -> Boolean,
) {
    val token = remember { Any() }
    LaunchedEffect(tileViewModel, listening) {
        try {
            snapshotFlow { listening() }.collect { isListening ->
                if (isListening) {
                    tileViewModel.startListening(token)
                } else {
                    tileViewModel.stopListening(token)
                }
            }
        } finally {
            tileViewModel.stopListening(token)
        }
    }
}

private fun Context.resolveTileIcon(state: QSTile.State): SysUiIcon {
    val qsIcon = state.icon ?: state.iconSupplier?.get()
    return qsIcon?.let {
        if (it is QSTileImpl.ResourceIcon) {
            SysUiIcon.Resource(it.resId, null)
        } else {
            SysUiIcon.Loaded(it.getDrawable(this), null)
        }
    } ?: SysUiIcon.Resource(R.drawable.ic_error_outline, null)
}
