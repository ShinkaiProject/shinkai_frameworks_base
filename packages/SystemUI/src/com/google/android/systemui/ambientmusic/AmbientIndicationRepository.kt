/*
 * Copyright (C) 2026 The Android Open Source Project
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

package com.google.android.systemui.ambientmusic

import android.app.PendingIntent
import com.android.systemui.dagger.SysUISingleton
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Current state of the Pixel Now Playing / Ambient Indication shown on the lock screen / AOD. */
data class AmbientIndicationState(
    val text: CharSequence,
    val subtitle: CharSequence? = null,
    val openIntent: PendingIntent?,
    val favoritingIntent: PendingIntent?,
    val iconOverride: Int,
    val skipUnlock: Boolean,
    val iconDescription: String?,
)

@SysUISingleton
class AmbientIndicationRepository @Inject constructor() {
    private val _state = MutableStateFlow<AmbientIndicationState?>(null)
    val state: StateFlow<AmbientIndicationState?> = _state.asStateFlow()

    private val _offsetXDp = MutableStateFlow(0)
    val offsetXDp: StateFlow<Int> = _offsetXDp.asStateFlow()

    private val _offsetYDp = MutableStateFlow(0)
    val offsetYDp: StateFlow<Int> = _offsetYDp.asStateFlow()

    fun setState(newState: AmbientIndicationState?) {
        _state.value = newState
    }

    fun setOffsetX(xDp: Int) {
        _offsetXDp.value = xDp
    }

    fun setOffsetY(yDp: Int) {
        _offsetYDp.value = yDp
    }

    fun clear() {
        _state.value = null
    }
}
