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
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.UserHandle
import android.text.TextUtils
import android.util.Log
import com.android.systemui.CoreStartable
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Application
import com.android.systemui.dagger.qualifiers.Main
import javax.inject.Inject

/**
 * Receives Pixel Now Playing / Ambient Indication broadcasts from Android System Intelligence
 * (`com.google.android.as`) or compatible apps (e.g. Ambient Music Mod) and updates
 * [AmbientIndicationRepository].
 */
@SysUISingleton
class AmbientIndicationService
@Inject
constructor(
    @Application private val context: Context,
    @Main private val mainHandler: Handler,
    private val repository: AmbientIndicationRepository,
) : CoreStartable {

    private val hideRunnable = Runnable { repository.clear() }

    private val receiver =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    ACTION_SHOW, ACTION_PIXEL_NOW_PLAYING_SHOW -> handleShow(intent)
                    ACTION_HIDE, ACTION_PIXEL_NOW_PLAYING_HIDE -> handleHide(intent)
                    Intent.ACTION_USER_SWITCHED -> {
                        mainHandler.removeCallbacks(hideRunnable)
                        repository.clear()
                    }
                }
            }
        }

    override fun start() {
        val indicationFilter =
            IntentFilter().apply {
                addAction(ACTION_SHOW)
                addAction(ACTION_HIDE)
            }
        context.registerReceiverAsUser(
            receiver,
            UserHandle.ALL,
            indicationFilter,
            PERMISSION_AMBIENT_INDICATION,
            mainHandler,
            Context.RECEIVER_EXPORTED,
        )

        val pixelAppFilter =
            IntentFilter().apply {
                addAction(ACTION_PIXEL_NOW_PLAYING_SHOW)
                addAction(ACTION_PIXEL_NOW_PLAYING_HIDE)
            }
        context.registerReceiverAsUser(
            receiver,
            UserHandle.ALL,
            pixelAppFilter,
            null,
            mainHandler,
            Context.RECEIVER_EXPORTED,
        )

        val userFilter = IntentFilter(Intent.ACTION_USER_SWITCHED)
        context.registerReceiverAsUser(
            receiver,
            UserHandle.ALL,
            userFilter,
            null,
            mainHandler,
            Context.RECEIVER_NOT_EXPORTED,
        )
    }

    private fun handleShow(intent: Intent) {
        val version = intent.getIntExtra(EXTRA_VERSION, 0)
        if (version != 1) {
            Log.w(TAG, "Ignoring ambient indication with unsupported version: $version")
            return
        }

        val text = intent.getCharSequenceExtra(EXTRA_TEXT)
        val openIntent = intent.getParcelableExtra(EXTRA_OPEN_INTENT, PendingIntent::class.java)
        val favoritingIntent =
            intent.getParcelableExtra(EXTRA_FAVORITING_INTENT, PendingIntent::class.java)
        val iconOverride = intent.getIntExtra(EXTRA_ICON_OVERRIDE, ICON_OVERRIDE_NONE)
        val skipUnlock = intent.getBooleanExtra(EXTRA_SKIP_UNLOCK, false)
        val iconDescription = intent.getStringExtra(EXTRA_ICON_DESCRIPTION)
        val ttlMillis =
            intent.getLongExtra(EXTRA_TTL_MILLIS, DEFAULT_TTL_MILLIS).coerceIn(0L, MAX_TTL_MILLIS)

        if (TextUtils.isEmpty(text)) {
            mainHandler.removeCallbacks(hideRunnable)
            repository.clear()
            return
        }

        val (title, subtitle) = parseTrackText(text!!, iconOverride)
        repository.setState(
            AmbientIndicationState(
                text = title,
                subtitle = subtitle,
                openIntent = openIntent,
                favoritingIntent = favoritingIntent,
                iconOverride = iconOverride,
                skipUnlock = skipUnlock,
                iconDescription = iconDescription ?: text.toString(),
            )
        )

        mainHandler.removeCallbacks(hideRunnable)
        if (ttlMillis > 0L) {
            mainHandler.postDelayed(hideRunnable, ttlMillis)
        }
    }

    private fun handleHide(intent: Intent) {
        val version = intent.getIntExtra(EXTRA_VERSION, 0)
        if (version != 1 && version != 0) {
            return
        }
        mainHandler.removeCallbacks(hideRunnable)
        repository.clear()
    }

    private fun parseTrackText(
        rawText: CharSequence,
        iconOverride: Int,
    ): Pair<CharSequence, CharSequence?> {
        val textStr = rawText.toString()
        val newlineIndex = textStr.indexOf('\n')
        if (newlineIndex > 0 && newlineIndex < textStr.lastIndex) {
            val title = textStr.substring(0, newlineIndex).trim()
            val artist = textStr.substring(newlineIndex + 1).trim()
            if (title.isNotEmpty() && artist.isNotEmpty()) {
                return title to artist
            }
        }
        if (iconOverride != ICON_OVERRIDE_SEARCH) {
            val sep = " by "
            val sepIndex = textStr.lastIndexOf(sep)
            if (sepIndex > 0 && sepIndex + sep.length < textStr.length) {
                val title = textStr.substring(0, sepIndex).trim()
                val artist = textStr.substring(sepIndex + sep.length).trim()
                if (title.isNotEmpty() && artist.isNotEmpty()) {
                    return title to artist
                }
            }
        }
        return rawText to null
    }

    companion object {
        private const val TAG = "AmbientIndicationService"

        const val PERMISSION_AMBIENT_INDICATION =
            "com.google.android.ambientindication.permission.AMBIENT_INDICATION"
        const val ACTION_SHOW =
            "com.google.android.ambientindication.action.AMBIENT_INDICATION_SHOW"
        const val ACTION_HIDE =
            "com.google.android.ambientindication.action.AMBIENT_INDICATION_HIDE"
        const val ACTION_PIXEL_NOW_PLAYING_SHOW =
            "com.google.android.apps.pixel.nowplaying.ACTION_AMBIENT_SHOW"
        const val ACTION_PIXEL_NOW_PLAYING_HIDE =
            "com.google.android.apps.pixel.nowplaying.ACTION_AMBIENT_HIDE"

        const val EXTRA_VERSION = "com.google.android.ambientindication.extra.VERSION"
        const val EXTRA_TEXT = "com.google.android.ambientindication.extra.TEXT"
        const val EXTRA_OPEN_INTENT = "com.google.android.ambientindication.extra.OPEN_INTENT"
        const val EXTRA_FAVORITING_INTENT =
            "com.google.android.ambientindication.extra.FAVORITING_INTENT"
        const val EXTRA_TTL_MILLIS = "com.google.android.ambientindication.extra.TTL_MILLIS"
        const val EXTRA_SKIP_UNLOCK = "com.google.android.ambientindication.extra.SKIP_UNLOCK"
        const val EXTRA_ICON_OVERRIDE = "com.google.android.ambientindication.extra.ICON_OVERRIDE"
        const val EXTRA_ICON_DESCRIPTION =
            "com.google.android.ambientindication.extra.ICON_DESCRIPTION"

        const val ICON_OVERRIDE_NONE = 0
        const val ICON_OVERRIDE_FAVORITE = 1
        const val ICON_OVERRIDE_FAVORITE_BORDER = 2
        const val ICON_OVERRIDE_SEARCH = 3

        private const val DEFAULT_TTL_MILLIS = 180_000L
        private const val MAX_TTL_MILLIS = 180_000L
    }
}
