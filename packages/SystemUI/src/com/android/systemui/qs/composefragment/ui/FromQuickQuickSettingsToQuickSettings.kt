/*
 * Copyright (C) 2024 The Android Open Source Project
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

package com.android.systemui.qs.composefragment.ui

import com.android.compose.animation.scene.TransitionBuilder
import com.android.systemui.qs.composefragment.SceneKeys
import com.android.systemui.qs.shared.ui.QuickSettings.Elements

fun TransitionBuilder.quickQuickSettingsToQuickSettings(
    animateTilesExpansion: () -> Boolean = { true },
    isOneUiLayout: () -> Boolean = { false },
) {
    if (isOneUiLayout()) {
        // One UI QS uses a distinct card-based layout (pinned pills, circular tiles,
        // sliders card, media card) that does not match AOSP QQS tiles/sliders.
        // Disable shared-element morphing so QQS tiles/sliders do not flash or snap
        // at expansion boundaries, and crossfade smoothly with anchored motion.
        sharedElement(Elements.TileElementMatcher, enabled = false)
        sharedElement(Elements.BrightnessSlider, enabled = false)
        sharedElement(Elements.VolumeSlider, enabled = false)

        fractionRange(end = 0.30f) {
            fade(Elements.BrightnessSlider)
            fade(Elements.VolumeSlider)
        }

        fractionRange(end = 0.40f) {
            fade(SceneKeys.QuickQuickSettings.rootElementKey)
        }
        anchoredTranslate(SceneKeys.QuickQuickSettings.rootElementKey, Elements.GridAnchor)

        fractionRange(start = 0.35f, end = 0.9f) {
            fade(Elements.QuickSettingsContent)
        }
        anchoredTranslate(Elements.QuickSettingsContent, Elements.GridAnchor)
        return
    }

    fractionRange(start = 0.43f) { fade(Elements.QuickSettingsContent) }

    fractionRange(start = 0.9f) { fade(Elements.FooterActions) }

    anchoredTranslate(Elements.QuickSettingsContent, Elements.GridAnchor)

    sharedElement(Elements.TileElementMatcher, enabled = animateTilesExpansion())
    sharedElement(Elements.BrightnessSlider)
    sharedElement(Elements.VolumeSlider)

    // This will animate between 0f (QQS) and 0.5, fading in the QQS tiles when coming back
    // from non first page QS. The QS content ends fading out at 0.43f, so there's a brief
    // overlap, but because they are really faint, it looks better than complete black without
    // overlap.
    fractionRange(end = 0.5f) { fade(SceneKeys.QqsTileElementMatcher) }
    anchoredTranslate(SceneKeys.QqsTileElementMatcher, Elements.GridAnchor)
}
