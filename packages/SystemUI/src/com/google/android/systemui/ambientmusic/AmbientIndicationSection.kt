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

import android.content.Context
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.constraintlayout.widget.ConstraintSet
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.android.systemui.keyguard.shared.model.KeyguardSection
import com.android.systemui.keyguard.ui.viewmodel.DeviceEntryIconViewModel
import com.android.systemui.keyguard.ui.viewmodel.KeyguardIndicationAreaViewModel
import com.android.systemui.lifecycle.repeatWhenAttached
import com.android.systemui.plugins.ActivityStarter
import com.android.systemui.res.R
import com.android.systemui.shade.ShadeDisplayAware
import dagger.Lazy
import javax.inject.Inject
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Keyguard blueprint section that hosts [AmbientIndicationContainer] directly above the standard
 * keyguard indication area and applies AOD burn-in offsets automatically.
 */
class AmbientIndicationSection
@Inject
constructor(
    @ShadeDisplayAware private val context: Context,
    private val repository: AmbientIndicationRepository,
    private val keyguardIndicationAreaViewModel: KeyguardIndicationAreaViewModel,
    private val deviceEntryIconViewModel: Lazy<DeviceEntryIconViewModel>,
    private val activityStarter: ActivityStarter,
) : KeyguardSection() {

    private var bindHandle: DisposableHandle? = null

    override fun addViews(constraintLayout: ConstraintLayout) {
        if (constraintLayout.findViewById<AmbientIndicationContainer>(VIEW_ID) != null) {
            return
        }
        val view = AmbientIndicationContainer(context).apply { setActivityStarter(activityStarter) }
        constraintLayout.addView(view)
    }

    override fun bindData(constraintLayout: ConstraintLayout) {
        val view =
            constraintLayout.findViewById<AmbientIndicationContainer>(VIEW_ID) ?: return
        val defaultBurnInOffsetY =
            context.resources.getDimensionPixelSize(R.dimen.default_burn_in_prevention_offset)
        val density = context.resources.displayMetrics.density

        bindHandle?.dispose()
        bindHandle =
            view.repeatWhenAttached {
                repeatOnLifecycle(Lifecycle.State.STARTED) {
                    launch {
                        combine(repository.state, keyguardIndicationAreaViewModel.visible) {
                                state,
                                visible ->
                                state to visible
                            }
                            .collect { (state, visible) -> view.updateState(state, visible) }
                    }
                    launch {
                        combine(
                                keyguardIndicationAreaViewModel.indicationAreaTranslationX,
                                repository.offsetXDp,
                            ) { burnInTx, offsetXDp ->
                                burnInTx + offsetXDp * density
                            }
                            .collect { tx -> view.translationX = tx }
                    }
                    launch {
                        combine(
                                keyguardIndicationAreaViewModel.indicationAreaTranslationY(
                                    defaultBurnInOffsetY
                                ),
                                repository.offsetYDp,
                            ) { burnInTy, offsetYDp ->
                                burnInTy + offsetYDp * density
                            }
                            .collect { ty -> view.translationY = ty }
                    }
                }
            }
    }

    override fun applyConstraints(constraintSet: ConstraintSet) {
        val isUdfpsSupported = deviceEntryIconViewModel.get().isUdfpsSupported.value
        val nonUdfpsBottomMarginPx =
            TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_DIP,
                    NON_UDFPS_BOTTOM_MARGIN_DP,
                    context.resources.displayMetrics,
                )
                .toInt()
        constraintSet.apply {
            constrainWidth(VIEW_ID, ViewGroup.LayoutParams.MATCH_PARENT)
            constrainHeight(VIEW_ID, ViewGroup.LayoutParams.WRAP_CONTENT)
            clear(VIEW_ID, ConstraintSet.TOP)
            clear(VIEW_ID, ConstraintSet.BOTTOM)
            if (isUdfpsSupported) {
                connect(
                    VIEW_ID,
                    ConstraintSet.TOP,
                    R.id.device_entry_icon_view,
                    ConstraintSet.BOTTOM,
                )
                connect(
                    VIEW_ID,
                    ConstraintSet.BOTTOM,
                    R.id.keyguard_indication_area,
                    ConstraintSet.TOP,
                )
                setVerticalBias(VIEW_ID, 0.5f)
            } else {
                connect(
                    VIEW_ID,
                    ConstraintSet.BOTTOM,
                    R.id.device_entry_icon_view,
                    ConstraintSet.TOP,
                    nonUdfpsBottomMarginPx,
                )
            }
            connect(VIEW_ID, ConstraintSet.START, ConstraintSet.PARENT_ID, ConstraintSet.START)
            connect(VIEW_ID, ConstraintSet.END, ConstraintSet.PARENT_ID, ConstraintSet.END)
        }
    }

    override fun removeViews(constraintLayout: ConstraintLayout) {
        bindHandle?.dispose()
        bindHandle = null
        constraintLayout.findViewById<View>(VIEW_ID)?.let { constraintLayout.removeView(it) }
    }

    private companion object {
        val VIEW_ID = R.id.ambient_indication_container
        const val NON_UDFPS_BOTTOM_MARGIN_DP = 12f
    }
}
