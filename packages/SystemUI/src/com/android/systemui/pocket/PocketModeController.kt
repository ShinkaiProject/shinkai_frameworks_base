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

package com.android.systemui.pocket

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.provider.Settings
import android.telecom.TelecomManager
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.android.systemui.CoreStartable
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Application
import com.android.systemui.dagger.qualifiers.Main
import com.android.systemui.keyguard.WakefulnessLifecycle
import com.android.systemui.res.R
import com.android.systemui.shared.settings.data.repository.SecureSettingsRepository
import com.android.systemui.statusbar.policy.KeyguardStateController
import com.android.systemui.util.sensors.ProximitySensor
import com.android.systemui.util.sensors.ThresholdSensor
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Prevents accidental touches on the lock screen when the proximity sensor is covered (e.g. inside
 * a pocket or bag). Only listens to the proximity sensor while the screen is awake on the lock
 * screen so it has zero battery overhead when unlocked or asleep.
 */
@SysUISingleton
class PocketModeController
@Inject
constructor(
    @Application private val context: Context,
    @Application private val scope: CoroutineScope,
    @Main private val mainHandler: Handler,
    private val proximitySensor: ProximitySensor,
    private val keyguardStateController: KeyguardStateController,
    private val wakefulnessLifecycle: WakefulnessLifecycle,
    private val secureSettingsRepository: SecureSettingsRepository,
) : CoreStartable {

    private val windowManager: WindowManager? =
        context.getSystemService(WindowManager::class.java)
    private val telecomManager: TelecomManager? =
        context.getSystemService(TelecomManager::class.java)

    private var featureEnabled = false
    private var sensorRegistered = false
    private var dismissedForCurrentWake = false
    private var overlayView: View? = null

    private val dismissOnVolumeUpRunnable = Runnable {
        Log.i(TAG, "Pocket mode manually dismissed via Volume Up long press")
        dismissedForCurrentWake = true
        updateSensorRegistration()
    }

    private val proximityListener =
        ThresholdSensor.Listener { event ->
            mainHandler.post {
                if (!shouldMonitorProximity()) {
                    hideOverlay()
                    return@post
                }
                if (event.below) {
                    showOverlay()
                } else {
                    hideOverlay()
                }
            }
        }

    private val wakefulnessObserver =
        object : WakefulnessLifecycle.Observer {
            override fun onStartedWakingUp() {
                dismissedForCurrentWake = false
                updateSensorRegistration()
            }

            override fun onFinishedWakingUp() {
                updateSensorRegistration()
            }

            override fun onStartedGoingToSleep() {
                dismissedForCurrentWake = false
                updateSensorRegistration()
            }

            override fun onFinishedGoingToSleep() {
                dismissedForCurrentWake = false
                updateSensorRegistration()
            }
        }

    private val keyguardCallback =
        object : KeyguardStateController.Callback {
            override fun onKeyguardShowingChanged() {
                updateSensorRegistration()
            }
        }

    override fun start() {
        proximitySensor.setTag(TAG)
        wakefulnessLifecycle.addObserver(wakefulnessObserver)
        keyguardStateController.addCallback(keyguardCallback)

        scope.launch {
            secureSettingsRepository
                .boolSetting(Settings.Secure.POCKET_MODE_ENABLED, defaultValue = false)
                .collect { enabled ->
                    mainHandler.post {
                        featureEnabled = enabled
                        if (!enabled) {
                            dismissedForCurrentWake = false
                        }
                        updateSensorRegistration()
                    }
                }
        }
    }

    private fun shouldMonitorProximity(): Boolean {
        if (!featureEnabled || dismissedForCurrentWake || !proximitySensor.isLoaded) {
            return false
        }
        val wakefulness = wakefulnessLifecycle.wakefulness
        val isAwake =
            wakefulness == WakefulnessLifecycle.WAKEFULNESS_WAKING ||
                wakefulness == WakefulnessLifecycle.WAKEFULNESS_AWAKE
        if (!isAwake || !keyguardStateController.isShowing) {
            return false
        }
        val inCall =
            try {
                telecomManager?.isInCall == true
            } catch (e: SecurityException) {
                false
            }
        return !inCall
    }

    private fun updateSensorRegistration() {
        val shouldMonitor = shouldMonitorProximity()
        if (shouldMonitor && !sensorRegistered) {
            sensorRegistered = true
            proximitySensor.register(proximityListener)
            if (proximitySensor.isNear == true) {
                showOverlay()
            }
        } else if (!shouldMonitor && sensorRegistered) {
            sensorRegistered = false
            proximitySensor.unregister(proximityListener)
            hideOverlay()
        } else if (!shouldMonitor) {
            hideOverlay()
        }
    }

    private fun showOverlay() {
        if (overlayView != null || windowManager == null) {
            return
        }
        val view = createOverlayView()
        val params =
            WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_KEYGUARD_DIALOG,
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                        WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS or
                        WindowManager.LayoutParams.FLAG_FULLSCREEN or
                        WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED,
                    PixelFormat.TRANSLUCENT,
                )
                .apply {
                    title = TAG
                    fitInsetsTypes = 0
                    gravity = Gravity.TOP or Gravity.START
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                    privateFlags =
                        WindowManager.LayoutParams.PRIVATE_FLAG_TRUSTED_OVERLAY or
                            WindowManager.LayoutParams.PRIVATE_FLAG_NO_MOVE_ANIMATION
                }
        try {
            view.alpha = 0f
            windowManager.addView(view, params)
            overlayView = view
            view.animate().alpha(1f).setDuration(FADE_IN_DURATION_MS).start()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to show pocket mode overlay", e)
            overlayView = null
        }
    }

    private fun hideOverlay() {
        mainHandler.removeCallbacks(dismissOnVolumeUpRunnable)
        val view = overlayView ?: return
        overlayView = null
        view.animate().cancel()
        try {
            windowManager?.removeViewImmediate(view)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to remove pocket mode overlay", e)
        }
    }

    private fun createOverlayView(): View {
        val density = context.resources.displayMetrics.density
        fun dp(value: Int): Int = Math.round(value * density)

        val root =
            object : FrameLayout(context) {
                override fun dispatchTouchEvent(ev: MotionEvent): Boolean = true

                override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                    if (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
                        when (event.action) {
                            KeyEvent.ACTION_DOWN -> {
                                if (event.repeatCount == 0) {
                                    mainHandler.removeCallbacks(dismissOnVolumeUpRunnable)
                                    mainHandler.postDelayed(
                                        dismissOnVolumeUpRunnable,
                                        VOLUME_UP_DISMISS_HOLD_MS,
                                    )
                                }
                            }
                            KeyEvent.ACTION_UP -> {
                                mainHandler.removeCallbacks(dismissOnVolumeUpRunnable)
                            }
                        }
                        return true
                    }
                    return super.dispatchKeyEvent(event)
                }
            }
        root.setBackgroundColor(Color.argb(242, 0, 0, 0))
        root.isClickable = true
        root.isFocusable = true
        root.isFocusableInTouchMode = true

        val content =
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(32), dp(32), dp(32), dp(32))
            }

        val iconContainer =
            FrameLayout(context).apply {
                val bg =
                    GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(Color.argb(40, 255, 255, 255))
                    }
                background = bg
            }
        val iconView =
            ImageView(context).apply {
                setImageResource(R.drawable.ic_pocket_mode)
                scaleType = ImageView.ScaleType.CENTER_INSIDE
            }
        iconContainer.addView(
            iconView,
            FrameLayout.LayoutParams(dp(36), dp(36), Gravity.CENTER),
        )
        content.addView(
            iconContainer,
            LinearLayout.LayoutParams(dp(76), dp(76)).apply { bottomMargin = dp(24) },
        )

        val titleView =
            TextView(context).apply {
                text = context.getString(R.string.pocket_mode_title)
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                gravity = Gravity.CENTER
            }
        content.addView(
            titleView,
            LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
                .apply { bottomMargin = dp(10) },
        )

        val subtitleView =
            TextView(context).apply {
                text = context.getString(R.string.pocket_mode_subtitle)
                setTextColor(Color.argb(200, 255, 255, 255))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                gravity = Gravity.CENTER
            }
        content.addView(
            subtitleView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )

        root.addView(
            content,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            ),
        )

        val hintView =
            TextView(context).apply {
                text = context.getString(R.string.pocket_mode_dismiss_hint)
                setTextColor(Color.argb(140, 255, 255, 255))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                gravity = Gravity.CENTER
                setPadding(dp(24), dp(16), dp(24), dp(48))
            }
        root.addView(
            hintView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
            ),
        )

        return root
    }

    private companion object {
        const val TAG = "PocketModeController"
        const val FADE_IN_DURATION_MS = 180L
        const val VOLUME_UP_DISMISS_HOLD_MS = 700L
    }
}
