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

import android.app.ActivityOptions
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.UserHandle
import android.text.TextUtils
import android.util.AttributeSet
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.android.systemui.plugins.ActivityStarter
import com.android.systemui.res.R
import kotlin.math.hypot

/**
 * Displays the Now Playing / Ambient Indication pill on the lock screen and Always-On Display.
 */
class AmbientIndicationContainer
@JvmOverloads
constructor(context: Context, attrs: AttributeSet? = null) : LinearLayout(context, attrs) {

    private val iconView: ImageView
    private val textContainer: LinearLayout
    private val titleView: TextView
    private val subtitleView: TextView
    private val favoriteView: ImageView
    private val iconMarginEndPx: Int

    private val titleTypeface = Typeface.create("sans-serif", Typeface.BOLD)
    private val promptTypeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val subtitleTypeface = Typeface.create("sans-serif", Typeface.NORMAL)

    private var currentState: AmbientIndicationState? = null
    private var activityStarter: ActivityStarter? = null

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private var downX = 0f
    private var downY = 0f
    private var holdScheduled = false
    private var longHoldTriggered = false

    private val holdRecognizeRunnable = Runnable {
        holdScheduled = false
        if (!canHoldToRecognize()) {
            resetHoldVisuals()
            return@Runnable
        }
        longHoldTriggered = true
        isPressed = false
        resetHoldVisuals()
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        triggerManualRecognize()
    }

    init {
        id = R.id.ambient_indication_container
        orientation = HORIZONTAL
        gravity = Gravity.CENTER
        visibility = View.GONE

        val density = resources.displayMetrics.density
        fun dp(value: Int): Int = Math.round(value * density)
        iconMarginEndPx = dp(12)

        setPadding(dp(24), dp(12), dp(24), dp(0))

        iconView =
            ImageView(context).apply {
                setImageResource(R.drawable.ic_ambient_music_note)
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
        addView(
            iconView,
            LayoutParams(dp(22), dp(22)).apply {
                marginEnd = iconMarginEndPx
                gravity = Gravity.CENTER_VERTICAL
            },
        )

        textContainer =
            LinearLayout(context).apply {
                orientation = VERTICAL
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
            }

        titleView =
            TextView(context).apply {
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                typeface = titleTypeface
                maxLines = 1
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
                maxWidth = dp(172)
                includeFontPadding = false
                gravity = Gravity.START
                setShadowLayer(2f, 0f, 1f, Color.argb(128, 0, 0, 0))
            }
        textContainer.addView(
            titleView,
            LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )

        subtitleView =
            TextView(context).apply {
                setTextColor(Color.argb(230, 255, 255, 255))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                typeface = subtitleTypeface
                maxLines = 1
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
                maxWidth = dp(172)
                includeFontPadding = false
                gravity = Gravity.START
                visibility = View.GONE
                setShadowLayer(2f, 0f, 1f, Color.argb(128, 0, 0, 0))
            }
        textContainer.addView(
            subtitleView,
            LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
                .apply { topMargin = dp(2) },
        )

        addView(
            textContainer,
            LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
                .apply { gravity = Gravity.CENTER_VERTICAL },
        )

        favoriteView =
            ImageView(context).apply {
                setImageResource(R.drawable.ic_ambient_music_favorite_border)
                scaleType = ImageView.ScaleType.FIT_CENTER
                visibility = View.GONE
                setPadding(dp(8), dp(4), dp(4), dp(4))
            }
        addView(
            favoriteView,
            LayoutParams(dp(30), dp(26)).apply {
                marginStart = dp(4)
                gravity = Gravity.CENTER_VERTICAL
            },
        )

        setOnClickListener {
            val state = currentState ?: return@setOnClickListener
            val openIntent = state.openIntent ?: return@setOnClickListener
            launchPendingIntent(openIntent, state.skipUnlock)
        }

        favoriteView.setOnClickListener {
            val favIntent = currentState?.favoritingIntent ?: return@setOnClickListener
            launchPendingIntent(favIntent, skipUnlock = true)
        }
    }

    fun setActivityStarter(starter: ActivityStarter) {
        activityStarter = starter
    }

    fun updateState(state: AmbientIndicationState?, keyguardVisible: Boolean) {
        currentState = state
        if (state == null || !keyguardVisible) {
            cancelHoldRecognize()
            visibility = View.GONE
            return
        }
        if (!canHoldToRecognize()) {
            cancelHoldRecognize()
        }

        val hasText = state.text.isNotBlank()
        val hasSubtitle = !state.subtitle.isNullOrBlank()
        val iconLp = iconView.layoutParams as LayoutParams
        if (hasText) {
            textContainer.visibility = View.VISIBLE
            titleView.text = state.text
            if (hasSubtitle) {
                titleView.typeface = titleTypeface
                subtitleView.text = state.subtitle
                subtitleView.visibility = View.VISIBLE
            } else {
                titleView.typeface = promptTypeface
                subtitleView.visibility = View.GONE
            }
            if (iconLp.marginEnd != iconMarginEndPx) {
                iconLp.marginEnd = iconMarginEndPx
                iconView.layoutParams = iconLp
            }
        } else {
            textContainer.visibility = View.GONE
            if (iconLp.marginEnd != 0) {
                iconLp.marginEnd = 0
                iconView.layoutParams = iconLp
            }
        }
        contentDescription = state.iconDescription ?: state.text

        val iconRes =
            when (state.iconOverride) {
                AmbientIndicationService.ICON_OVERRIDE_FAVORITE ->
                    R.drawable.ic_ambient_music_favorite
                AmbientIndicationService.ICON_OVERRIDE_FAVORITE_BORDER ->
                    R.drawable.ic_ambient_music_favorite_border
                AmbientIndicationService.ICON_OVERRIDE_SEARCH ->
                    R.drawable.ic_ambient_music_search
                else -> R.drawable.ic_ambient_music_note
            }
        iconView.setImageResource(iconRes)

        if (state.favoritingIntent != null) {
            favoriteView.visibility = View.VISIBLE
            favoriteView.setImageResource(
                if (state.iconOverride == AmbientIndicationService.ICON_OVERRIDE_FAVORITE) {
                    R.drawable.ic_ambient_music_favorite
                } else {
                    R.drawable.ic_ambient_music_favorite_border
                }
            )
        } else {
            favoriteView.visibility = View.GONE
        }

        isClickable = state.openIntent != null
        visibility = View.VISIBLE
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled || !isClickable) {
            return super.onTouchEvent(event)
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                longHoldTriggered = false
                downX = event.x
                downY = event.y
                if (canHoldToRecognize()) {
                    holdScheduled = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                    animate().cancel()
                    animate().alpha(HOLD_PRESSED_ALPHA).setDuration(HOLD_FADE_DURATION_MS).start()
                    postDelayed(holdRecognizeRunnable, HOLD_TO_RECOGNIZE_MS)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (holdScheduled) {
                    val distance = hypot(event.x - downX, event.y - downY)
                    if (distance > touchSlop) {
                        cancelHoldRecognize()
                    }
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (holdScheduled) {
                    cancelHoldRecognize()
                }
            }
            MotionEvent.ACTION_UP -> {
                val wasTriggered = longHoldTriggered
                cancelHoldRecognize()
                longHoldTriggered = false
                if (wasTriggered) {
                    isPressed = false
                    return true
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                cancelHoldRecognize()
                longHoldTriggered = false
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDetachedFromWindow() {
        cancelHoldRecognize()
        longHoldTriggered = false
        super.onDetachedFromWindow()
    }

    private fun canHoldToRecognize(): Boolean {
        val state = currentState ?: return false
        return state.text.isNotBlank() && state.openIntent != null
    }

    private fun cancelHoldRecognize() {
        if (holdScheduled) {
            removeCallbacks(holdRecognizeRunnable)
            holdScheduled = false
        }
        parent?.requestDisallowInterceptTouchEvent(false)
        resetHoldVisuals()
    }

    private fun resetHoldVisuals() {
        animate().cancel()
        if (alpha != 1f) {
            alpha = 1f
        }
    }

    private fun triggerManualRecognize() {
        val intent =
            Intent(NowPlayingController.ACTION_RECOGNIZE).setPackage(context.packageName)
        context.sendBroadcastAsUser(intent, UserHandle.CURRENT)
    }

    private fun launchPendingIntent(pendingIntent: PendingIntent, skipUnlock: Boolean) {
        if (!skipUnlock) {
            val starter = activityStarter
            if (starter != null) {
                starter.postStartActivityDismissingKeyguard(pendingIntent)
                return
            }
        }
        try {
            val options =
                ActivityOptions.makeBasic()
                    .setPendingIntentBackgroundActivityStartMode(
                        ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOW_ALWAYS
                    )
                    .toBundle()
            pendingIntent.send(options)
        } catch (e: PendingIntent.CanceledException) {
            Log.w(TAG, "Ambient indication PendingIntent canceled", e)
        }
    }

    private companion object {
        const val TAG = "AmbientIndicationContainer"
        const val HOLD_TO_RECOGNIZE_MS = 5_000L
        const val HOLD_FADE_DURATION_MS = 150L
        const val HOLD_PRESSED_ALPHA = 0.65f
    }
}
