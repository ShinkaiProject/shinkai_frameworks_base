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
import android.net.Uri
import android.os.Handler
import android.os.SystemClock
import android.os.UserHandle
import android.provider.Settings
import android.telecom.TelecomManager
import android.util.Log
import com.android.systemui.CoreStartable
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Application
import com.android.systemui.dagger.qualifiers.Main
import com.android.systemui.keyguard.WakefulnessLifecycle
import com.android.systemui.res.R
import com.android.systemui.shared.settings.data.repository.SecureSettingsRepository
import com.android.systemui.statusbar.policy.KeyguardStateController
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Built-in Now Playing song recognition controller for non-Pixel devices. Requires no root or
 * Shizuku: captures a short audio clip on-demand (or optionally on lock screen wake), identifies
 * the song, shows it via [AmbientIndicationRepository], and saves it to
 * [Settings.Secure.NOW_PLAYING_HISTORY].
 */
@SysUISingleton
class NowPlayingController
@Inject
constructor(
    @Application private val context: Context,
    @Application private val scope: CoroutineScope,
    @Main private val mainHandler: Handler,
    private val repository: AmbientIndicationRepository,
    private val keyguardStateController: KeyguardStateController,
    private val wakefulnessLifecycle: WakefulnessLifecycle,
    private val secureSettingsRepository: SecureSettingsRepository,
) : CoreStartable {

    private val telecomManager: TelecomManager? =
        context.getSystemService(TelecomManager::class.java)

    private var enabled = false
    private var autoDetect = false
    private var lockscreenButton = true
    private var lastAutoDetectElapsedMs = 0L
    private val recognizing = AtomicBoolean(false)

    private val restoreIdleRunnable = Runnable { showIdleStateIfEnabled() }
    private val autoDetectRunnable = Runnable {
        if (enabled && autoDetect && keyguardStateController.isShowing && !isInCall()) {
            triggerRecognition(isAuto = true)
        }
    }

    private val recognizeReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                if (intent.action == ACTION_RECOGNIZE) {
                    if (enabled) {
                        triggerRecognition(isAuto = false)
                    }
                }
            }
        }

    private val wakefulnessObserver =
        object : WakefulnessLifecycle.Observer {
            override fun onFinishedWakingUp() {
                if (!enabled || !autoDetect || !keyguardStateController.isShowing || isInCall()) {
                    return
                }
                val now = SystemClock.elapsedRealtime()
                if (now - lastAutoDetectElapsedMs < AUTO_DETECT_COOLDOWN_MS) {
                    return
                }
                mainHandler.removeCallbacks(autoDetectRunnable)
                mainHandler.postDelayed(autoDetectRunnable, AUTO_DETECT_DELAY_MS)
            }

            override fun onStartedGoingToSleep() {
                mainHandler.removeCallbacks(autoDetectRunnable)
            }
        }

    override fun start() {
        val filter = IntentFilter(ACTION_RECOGNIZE)
        context.registerReceiverAsUser(
            recognizeReceiver,
            UserHandle.ALL,
            filter,
            null,
            mainHandler,
            Context.RECEIVER_EXPORTED,
        )
        wakefulnessLifecycle.addObserver(wakefulnessObserver)

        scope.launch {
            secureSettingsRepository
                .boolSetting(Settings.Secure.NOW_PLAYING_ENABLED, defaultValue = false)
                .collect { value ->
                    mainHandler.post {
                        enabled = value
                        if (!value) {
                            mainHandler.removeCallbacks(restoreIdleRunnable)
                            mainHandler.removeCallbacks(autoDetectRunnable)
                            repository.clear()
                        } else {
                            showIdleStateIfEnabled()
                        }
                    }
                }
        }

        scope.launch {
            secureSettingsRepository
                .boolSetting(Settings.Secure.NOW_PLAYING_AUTO_DETECT, defaultValue = false)
                .collect { value -> mainHandler.post { autoDetect = value } }
        }

        scope.launch {
            secureSettingsRepository
                .boolSetting(Settings.Secure.NOW_PLAYING_LOCKSCREEN_BUTTON, defaultValue = true)
                .collect { value ->
                    mainHandler.post {
                        lockscreenButton = value
                        if (!recognizing.get()) {
                            showIdleStateIfEnabled()
                        }
                    }
                }
        }
    }

    fun triggerRecognition(isAuto: Boolean) {
        if (isInCall() || !recognizing.compareAndSet(false, true)) {
            return
        }
        if (isAuto) {
            lastAutoDetectElapsedMs = SystemClock.elapsedRealtime()
        }
        mainHandler.removeCallbacks(restoreIdleRunnable)
        repository.setState(
            AmbientIndicationState(
                text = context.getString(R.string.now_playing_listening),
                openIntent = null,
                favoritingIntent = null,
                iconOverride = AmbientIndicationService.ICON_OVERRIDE_SEARCH,
                skipUnlock = true,
                iconDescription = context.getString(R.string.now_playing_listening),
            )
        )

        scope.launch {
            val song = withContext(Dispatchers.IO) { ShazamRecognizer.recordAndRecognize() }
            recognizing.set(false)
            mainHandler.post {
                if (!enabled) {
                    repository.clear()
                    return@post
                }
                if (song != null) {
                    val label =
                        context.getString(R.string.now_playing_song_format, song.title, song.artist)
                    val openUrl =
                        song.url
                            ?: ("https://www.google.com/search?q=" +
                                Uri.encode("${song.title} ${song.artist}"))
                    val viewIntent =
                        Intent(Intent.ACTION_VIEW, Uri.parse(openUrl)).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                    val openPendingIntent =
                        PendingIntent.getActivity(
                            context,
                            REQUEST_CODE_OPEN_SONG,
                            viewIntent,
                            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                        )
                    repository.setState(
                        AmbientIndicationState(
                            text = song.title,
                            subtitle = song.artist.takeIf { it.isNotBlank() },
                            openIntent = openPendingIntent,
                            favoritingIntent = null,
                            iconOverride = AmbientIndicationService.ICON_OVERRIDE_NONE,
                            skipUnlock = false,
                            iconDescription = label,
                        )
                    )
                    saveToHistory(song)
                    mainHandler.removeCallbacks(restoreIdleRunnable)
                    mainHandler.postDelayed(restoreIdleRunnable, RESULT_TTL_MS)
                } else {
                    if (!isAuto) {
                        repository.setState(
                            AmbientIndicationState(
                                text = context.getString(R.string.now_playing_no_song_found),
                                openIntent = createRecognizePendingIntent(),
                                favoritingIntent = null,
                                iconOverride = AmbientIndicationService.ICON_OVERRIDE_SEARCH,
                                skipUnlock = true,
                                iconDescription =
                                    context.getString(R.string.now_playing_no_song_found),
                            )
                        )
                        mainHandler.removeCallbacks(restoreIdleRunnable)
                        mainHandler.postDelayed(restoreIdleRunnable, NO_MATCH_TTL_MS)
                    } else {
                        showIdleStateIfEnabled()
                    }
                }
            }
        }
    }

    private fun showIdleStateIfEnabled() {
        if (!enabled || !lockscreenButton) {
            repository.clear()
            return
        }
        val prompt = context.getString(R.string.now_playing_tap_to_identify)
        repository.setState(
            AmbientIndicationState(
                text = prompt,
                openIntent = createRecognizePendingIntent(),
                favoritingIntent = null,
                iconOverride = AmbientIndicationService.ICON_OVERRIDE_SEARCH,
                skipUnlock = true,
                iconDescription = prompt,
            )
        )
    }

    private fun createRecognizePendingIntent(): PendingIntent {
        val intent = Intent(ACTION_RECOGNIZE).setPackage(context.packageName)
        return PendingIntent.getBroadcast(
            context,
            REQUEST_CODE_RECOGNIZE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun saveToHistory(song: RecognizedSong) {
        scope.launch(Dispatchers.IO) {
            try {
                val resolver = context.contentResolver
                val existing =
                    Settings.Secure.getStringForUser(
                        resolver,
                        Settings.Secure.NOW_PLAYING_HISTORY,
                        UserHandle.USER_CURRENT,
                    )
                val oldArray =
                    if (!existing.isNullOrBlank()) {
                        try {
                            JSONArray(existing)
                        } catch (_: Exception) {
                            JSONArray()
                        }
                    } else {
                        JSONArray()
                    }

                val newArray = JSONArray()
                val newEntry =
                    JSONObject()
                        .put("title", song.title)
                        .put("artist", song.artist)
                        .put("url", song.url ?: "")
                        .put("timestamp", System.currentTimeMillis())
                newArray.put(newEntry)

                for (i in 0 until oldArray.length()) {
                    if (newArray.length() >= MAX_HISTORY_ITEMS) break
                    val item = oldArray.optJSONObject(i) ?: continue
                    if (
                        i == 0 &&
                            item.optString("title") == song.title &&
                            item.optString("artist") == song.artist
                    ) {
                        continue
                    }
                    newArray.put(item)
                }

                Settings.Secure.putStringForUser(
                    resolver,
                    Settings.Secure.NOW_PLAYING_HISTORY,
                    newArray.toString(),
                    UserHandle.USER_CURRENT,
                )
            } catch (e: Exception) {
                Log.w(TAG, "Failed to save Now Playing history", e)
            }
        }
    }

    private fun isInCall(): Boolean =
        try {
            telecomManager?.isInCall == true
        } catch (_: SecurityException) {
            false
        }

    companion object {
        private const val TAG = "NowPlayingController"
        const val ACTION_RECOGNIZE = "com.android.systemui.nowplaying.ACTION_RECOGNIZE"

        private const val REQUEST_CODE_RECOGNIZE = 9101
        private const val REQUEST_CODE_OPEN_SONG = 9102
        private const val RESULT_TTL_MS = 180_000L
        private const val NO_MATCH_TTL_MS = 3_500L
        private const val AUTO_DETECT_DELAY_MS = 800L
        private const val AUTO_DETECT_COOLDOWN_MS = 60_000L
        private const val MAX_HISTORY_ITEMS = 50
    }
}
