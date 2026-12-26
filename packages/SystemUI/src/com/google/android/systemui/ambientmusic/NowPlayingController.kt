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

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.SearchManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Handler
import android.os.PowerManager
import android.os.SystemClock
import android.os.UserHandle
import android.provider.MediaStore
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
    private val alarmManager: AlarmManager? =
        context.getSystemService(AlarmManager::class.java)
    private val powerManager: PowerManager? =
        context.getSystemService(PowerManager::class.java)
    private val connectivityManager: ConnectivityManager? =
        context.getSystemService(ConnectivityManager::class.java)
    private val sensorManager: SensorManager? =
        context.getSystemService(SensorManager::class.java)
    private val mediaSessionManager: MediaSessionManager? =
        context.getSystemService(MediaSessionManager::class.java)

    private var enabled = false
    private var autoDetect = false
    private var screenOffAutoDetect = false
    private var lockscreenButton = true
    private var isSleeping = false
    private var consecutiveScreenOffMisses = 0
    private var activeProximityListener: SensorEventListener? = null
    private var proximityTimeoutRunnable: Runnable? = null
    private var mediaListenerRegistered = false
    private val trackedControllers = mutableMapOf<MediaSession.Token, MediaController>()
    private var activeLocalTrackKey: String? = null
    private var displayedLocalDisplayKey: String? = null
    private var lastSavedLocalTrackKey: String? = null
    private var pendingLocalTrack: PendingLocalTrack? = null
    private var lastAutoDetectElapsedMs = 0L
    private val recognizing = AtomicBoolean(false)

    private val saveLocalTrackRunnable = Runnable {
        val pending = pendingLocalTrack ?: return@Runnable
        pendingLocalTrack = null
        if (
            !enabled ||
                !(autoDetect || screenOffAutoDetect) ||
                activeLocalTrackKey != pending.trackKey
        ) {
            return@Runnable
        }
        if (pending.trackKey == lastSavedLocalTrackKey) {
            return@Runnable
        }
        lastSavedLocalTrackKey = pending.trackKey
        val now = System.currentTimeMillis()
        saveToHistory(pending.song, pending.displayTitle, now)
        broadcastState(
            state = STATE_FOUND,
            title = pending.displayTitle,
            rawTitle = pending.song.title,
            artist = pending.song.artist,
            album = pending.song.album,
            coverArtUrl = null,
            url = pending.openUrl,
            timestamp = now,
        )
    }

    private val restoreIdleRunnable = Runnable {
        if (activeLocalTrackKey != null) {
            displayedLocalDisplayKey = null
            refreshActiveMedia()
        } else {
            showIdleStateIfEnabled()
        }
    }
    private val autoDetectRunnable = Runnable {
        if (
            enabled &&
                autoDetect &&
                activeLocalTrackKey == null &&
                keyguardStateController.isShowing &&
                !isInCall()
        ) {
            triggerRecognition(isAuto = true)
        }
    }

    private val sessionsChangedListener =
        MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
            updateTrackedControllers(controllers)
        }

    private val mediaCallback =
        object : MediaController.Callback() {
            override fun onPlaybackStateChanged(state: PlaybackState?) {
                refreshActiveMedia()
            }

            override fun onMetadataChanged(metadata: MediaMetadata?) {
                refreshActiveMedia()
            }

            override fun onSessionDestroyed() {
                refreshActiveMedia()
            }
        }

    private val recognizeReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                when (intent.action) {
                    ACTION_RECOGNIZE -> {
                        if (enabled) {
                            triggerRecognition(isAuto = false)
                        }
                    }
                    ACTION_SCREEN_OFF_POLL -> {
                        handleScreenOffPoll()
                    }
                    ACTION_UPDATE_SETTINGS -> {
                        val resolver = context.contentResolver
                        if (intent.hasExtra(EXTRA_SETTING_ENABLED)) {
                            val v = intent.getBooleanExtra(EXTRA_SETTING_ENABLED, true)
                            Settings.Secure.putIntForUser(
                                resolver,
                                Settings.Secure.NOW_PLAYING_ENABLED,
                                if (v) 1 else 0,
                                UserHandle.USER_CURRENT,
                            )
                        }
                        if (intent.hasExtra(EXTRA_SETTING_LOCKSCREEN_BUTTON)) {
                            val v = intent.getBooleanExtra(EXTRA_SETTING_LOCKSCREEN_BUTTON, true)
                            Settings.Secure.putIntForUser(
                                resolver,
                                Settings.Secure.NOW_PLAYING_LOCKSCREEN_BUTTON,
                                if (v) 1 else 0,
                                UserHandle.USER_CURRENT,
                            )
                        }
                        if (intent.hasExtra(EXTRA_SETTING_AUTO_DETECT)) {
                            val v = intent.getBooleanExtra(EXTRA_SETTING_AUTO_DETECT, false)
                            Settings.Secure.putIntForUser(
                                resolver,
                                Settings.Secure.NOW_PLAYING_AUTO_DETECT,
                                if (v) 1 else 0,
                                UserHandle.USER_CURRENT,
                            )
                        }
                        if (intent.hasExtra(EXTRA_SETTING_SCREEN_OFF_AUTO_DETECT)) {
                            val v =
                                intent.getBooleanExtra(EXTRA_SETTING_SCREEN_OFF_AUTO_DETECT, false)
                            Settings.Secure.putIntForUser(
                                resolver,
                                Settings.Secure.NOW_PLAYING_SCREEN_OFF_AUTO_DETECT,
                                if (v) 1 else 0,
                                UserHandle.USER_CURRENT,
                            )
                        }
                        if (intent.hasExtra(EXTRA_SETTING_MUSIC_APP)) {
                            val app = intent.getStringExtra(EXTRA_SETTING_MUSIC_APP).orEmpty()
                            Settings.Secure.putStringForUser(
                                resolver,
                                Settings.Secure.NOW_PLAYING_MUSIC_APP,
                                app,
                                UserHandle.USER_CURRENT,
                            )
                        }
                        if (intent.hasExtra(EXTRA_SETTING_OFFSET_X)) {
                            val xDp =
                                intent
                                    .getIntExtra(EXTRA_SETTING_OFFSET_X, 0)
                                    .coerceIn(MIN_OFFSET_X_DP, MAX_OFFSET_X_DP)
                            Settings.Secure.putIntForUser(
                                resolver,
                                Settings.Secure.NOW_PLAYING_OFFSET_X,
                                xDp,
                                UserHandle.USER_CURRENT,
                            )
                        }
                        if (intent.hasExtra(EXTRA_SETTING_OFFSET_Y)) {
                            val yDp =
                                intent
                                    .getIntExtra(EXTRA_SETTING_OFFSET_Y, 0)
                                    .coerceIn(MIN_OFFSET_Y_DP, MAX_OFFSET_Y_DP)
                            Settings.Secure.putIntForUser(
                                resolver,
                                Settings.Secure.NOW_PLAYING_OFFSET_Y,
                                yDp,
                                UserHandle.USER_CURRENT,
                            )
                        }
                        if (intent.getBooleanExtra(EXTRA_SETTING_CLEAR_HISTORY, false)) {
                            lastSavedLocalTrackKey = null
                            Settings.Secure.putStringForUser(
                                resolver,
                                Settings.Secure.NOW_PLAYING_HISTORY,
                                "",
                                UserHandle.USER_CURRENT,
                            )
                        } else if (intent.hasExtra(EXTRA_SETTING_REMOVE_HISTORY_TIMESTAMPS)) {
                            val removed =
                                intent.getLongArrayExtra(EXTRA_SETTING_REMOVE_HISTORY_TIMESTAMPS)
                            if (removed != null && removed.isNotEmpty()) {
                                removeHistoryByTimestamps(removed)
                            }
                        }
                    }
                }
            }
        }

    private val wakefulnessObserver =
        object : WakefulnessLifecycle.Observer {
            override fun onFinishedWakingUp() {
                isSleeping = false
                consecutiveScreenOffMisses = 0
                cancelScreenOffPoll()
                cancelPendingProximityCheck()
                if (
                    !enabled ||
                        !autoDetect ||
                        activeLocalTrackKey != null ||
                        !keyguardStateController.isShowing ||
                        isInCall()
                ) {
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
                isSleeping = true
                consecutiveScreenOffMisses = 0
                mainHandler.removeCallbacks(autoDetectRunnable)
                if (enabled && screenOffAutoDetect && !isInCall()) {
                    scheduleScreenOffPoll(SCREEN_OFF_INITIAL_DELAY_MS)
                }
            }
        }

    override fun start() {
        val filter =
            IntentFilter().apply {
                addAction(ACTION_RECOGNIZE)
                addAction(ACTION_SCREEN_OFF_POLL)
                addAction(ACTION_UPDATE_SETTINGS)
            }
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
                .boolSetting(Settings.Secure.NOW_PLAYING_ENABLED, defaultValue = true)
                .collect { value ->
                    mainHandler.post {
                        enabled = value
                        syncMediaSessionListener()
                        if (!value) {
                            mainHandler.removeCallbacks(restoreIdleRunnable)
                            mainHandler.removeCallbacks(autoDetectRunnable)
                            cancelScreenOffPoll()
                            cancelPendingProximityCheck()
                            consecutiveScreenOffMisses = 0
                            repository.clear()
                        } else {
                            if (activeLocalTrackKey == null) {
                                showIdleStateIfEnabled()
                            }
                            if (isSleeping && screenOffAutoDetect && !isInCall()) {
                                consecutiveScreenOffMisses = 0
                                scheduleScreenOffPoll(SCREEN_OFF_INITIAL_DELAY_MS)
                            }
                        }
                    }
                }
        }

        scope.launch {
            var initialized = false
            secureSettingsRepository
                .boolSetting(Settings.Secure.NOW_PLAYING_AUTO_DETECT, defaultValue = false)
                .collect { value ->
                    mainHandler.post {
                        autoDetect = value
                        if (initialized && value && !enabled) {
                            Settings.Secure.putIntForUser(
                                context.contentResolver,
                                Settings.Secure.NOW_PLAYING_ENABLED,
                                1,
                                UserHandle.USER_CURRENT,
                            )
                        }
                        if (!value) {
                            mainHandler.removeCallbacks(autoDetectRunnable)
                        }
                        syncMediaSessionListener()
                        if (!value && !screenOffAutoDetect && !recognizing.get() && activeLocalTrackKey == null) {
                            showIdleStateIfEnabled()
                        }
                        initialized = true
                    }
                }
        }

        scope.launch {
            var initialized = false
            secureSettingsRepository
                .boolSetting(
                    Settings.Secure.NOW_PLAYING_SCREEN_OFF_AUTO_DETECT,
                    defaultValue = false,
                )
                .collect { value ->
                    mainHandler.post {
                        screenOffAutoDetect = value
                        if (initialized && value && !enabled) {
                            Settings.Secure.putIntForUser(
                                context.contentResolver,
                                Settings.Secure.NOW_PLAYING_ENABLED,
                                1,
                                UserHandle.USER_CURRENT,
                            )
                        }
                        if (!value) {
                            cancelScreenOffPoll()
                            cancelPendingProximityCheck()
                            consecutiveScreenOffMisses = 0
                        } else if (isSleeping && enabled && !isInCall()) {
                            consecutiveScreenOffMisses = 0
                            scheduleScreenOffPoll(SCREEN_OFF_INITIAL_DELAY_MS)
                        }
                        syncMediaSessionListener()
                        if (
                            !value &&
                                !autoDetect &&
                                !recognizing.get() &&
                                activeLocalTrackKey == null
                        ) {
                            showIdleStateIfEnabled()
                        }
                        initialized = true
                    }
                }
        }

        scope.launch {
            var initialized = false
            secureSettingsRepository
                .boolSetting(Settings.Secure.NOW_PLAYING_LOCKSCREEN_BUTTON, defaultValue = true)
                .collect { value ->
                    mainHandler.post {
                        lockscreenButton = value
                        if (initialized && value && !enabled) {
                            Settings.Secure.putIntForUser(
                                context.contentResolver,
                                Settings.Secure.NOW_PLAYING_ENABLED,
                                1,
                                UserHandle.USER_CURRENT,
                            )
                        }
                        initialized = true
                        if (!recognizing.get() && activeLocalTrackKey == null) {
                            showIdleStateIfEnabled()
                        }
                    }
                }
        }

        scope.launch {
            secureSettingsRepository
                .intSetting(Settings.Secure.NOW_PLAYING_OFFSET_X, defaultValue = 0)
                .collect { value ->
                    val clamped = value.coerceIn(MIN_OFFSET_X_DP, MAX_OFFSET_X_DP)
                    mainHandler.post { repository.setOffsetX(clamped) }
                }
        }

        scope.launch {
            secureSettingsRepository
                .intSetting(Settings.Secure.NOW_PLAYING_OFFSET_Y, defaultValue = 0)
                .collect { value ->
                    val clamped = value.coerceIn(MIN_OFFSET_Y_DP, MAX_OFFSET_Y_DP)
                    mainHandler.post { repository.setOffsetY(clamped) }
                }
        }
    }

    fun triggerRecognition(isAuto: Boolean, isScreenOff: Boolean = false) {
        if (isInCall() || !recognizing.compareAndSet(false, true)) {
            if (isScreenOff) {
                scheduleNextScreenOffPoll(matched = false)
            }
            return
        }
        if (isAuto && !isScreenOff) {
            lastAutoDetectElapsedMs = SystemClock.elapsedRealtime()
        }
        if (!isScreenOff) {
            mainHandler.removeCallbacks(restoreIdleRunnable)
            broadcastState(STATE_LISTENING)
            repository.setState(
                AmbientIndicationState(
                    text = context.getString(R.string.now_playing_listening),
                    openIntent = null,
                    favoritingIntent = null,
                    iconOverride = AmbientIndicationService.ICON_OVERRIDE_NONE,
                    skipUnlock = true,
                    iconDescription = context.getString(R.string.now_playing_listening),
                )
            )
        }

        val wakeLock =
            if (isScreenOff) {
                try {
                    powerManager
                        ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SystemUI:NowPlayingScreenOff")
                        ?.apply {
                            setReferenceCounted(false)
                            acquire(WAKELOCK_TIMEOUT_MS)
                        }
                } catch (_: Exception) {
                    null
                }
            } else {
                null
            }

        scope.launch {
            val song =
                try {
                    withContext(Dispatchers.IO) {
                        ShazamRecognizer.recordAndRecognize(earlySilenceExit = isScreenOff)
                    }
                } finally {
                    try {
                        if (wakeLock?.isHeld == true) wakeLock.release()
                    } catch (_: Exception) {}
                }
            recognizing.set(false)
            mainHandler.post {
                if (!enabled) {
                    repository.clear()
                    broadcastState(STATE_IDLE)
                    return@post
                }
                if (song != null) {
                    val displayTitle = formatDisplayTitle(song.title, song.album)
                    val label =
                        context.getString(R.string.now_playing_song_format, displayTitle, song.artist)
                    val openUrl =
                        song.url
                            ?: ("https://www.google.com/search?q=" +
                                Uri.encode("${song.title} ${song.artist}"))
                    val viewIntent = buildOpenSongIntent(song.title, song.artist, openUrl)
                    val openPendingIntent =
                        PendingIntent.getActivity(
                            context,
                            REQUEST_CODE_OPEN_SONG,
                            viewIntent,
                            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                        )
                    repository.setState(
                        AmbientIndicationState(
                            text = displayTitle,
                            subtitle = song.artist.takeIf { it.isNotBlank() },
                            openIntent = openPendingIntent,
                            favoritingIntent = null,
                            iconOverride = AmbientIndicationService.ICON_OVERRIDE_NONE,
                            skipUnlock = false,
                            iconDescription = label,
                        )
                    )
                    val now = System.currentTimeMillis()
                    saveToHistory(song, displayTitle, now)
                    broadcastState(
                        state = STATE_FOUND,
                        title = displayTitle,
                        rawTitle = song.title,
                        artist = song.artist,
                        album = song.album,
                        coverArtUrl = song.coverArtUrl,
                        url = openUrl,
                        timestamp = now,
                    )
                    mainHandler.removeCallbacks(restoreIdleRunnable)
                    if (activeLocalTrackKey == null) {
                        mainHandler.postDelayed(restoreIdleRunnable, RESULT_TTL_MS)
                    }
                    if (isScreenOff) {
                        scheduleNextScreenOffPoll(matched = true)
                    }
                } else {
                    broadcastState(STATE_NOT_FOUND)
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
                    } else if (isScreenOff) {
                        scheduleNextScreenOffPoll(matched = false)
                    } else if (activeLocalTrackKey != null) {
                        displayedLocalDisplayKey = null
                        refreshActiveMedia()
                    } else {
                        showIdleStateIfEnabled()
                    }
                }
            }
        }
    }

    private fun handleScreenOffPoll() {
        if (!enabled || !screenOffAutoDetect || !isSleeping) {
            return
        }
        if (
            isInCall() ||
                activeLocalTrackKey != null ||
                powerManager?.isPowerSaveMode == true ||
                !hasValidatedInternet()
        ) {
            scheduleNextScreenOffPoll(matched = false)
            return
        }
        checkProximityNotNear { isFar ->
            if (!enabled || !screenOffAutoDetect || !isSleeping) {
                return@checkProximityNotNear
            }
            if (
                !isFar ||
                    isInCall() ||
                    activeLocalTrackKey != null ||
                    powerManager?.isPowerSaveMode == true ||
                    !hasValidatedInternet()
            ) {
                scheduleNextScreenOffPoll(matched = false)
                return@checkProximityNotNear
            }
            triggerRecognition(isAuto = true, isScreenOff = true)
        }
    }

    private fun scheduleNextScreenOffPoll(matched: Boolean) {
        if (!enabled || !screenOffAutoDetect || !isSleeping) {
            cancelScreenOffPoll()
            return
        }
        if (matched) {
            consecutiveScreenOffMisses = 0
            scheduleScreenOffPoll(SCREEN_OFF_BACKOFF_STEPS_MS[0])
            return
        }
        consecutiveScreenOffMisses++
        if (consecutiveScreenOffMisses > SCREEN_OFF_BACKOFF_STEPS_MS.size) {
            Log.d(TAG, "Screen-off polling paused after quiet backoff; waiting for wake")
            cancelScreenOffPoll()
            return
        }
        scheduleScreenOffPoll(SCREEN_OFF_BACKOFF_STEPS_MS[consecutiveScreenOffMisses - 1])
    }

    private fun scheduleScreenOffPoll(delayMs: Long) {
        val am = alarmManager ?: return
        val triggerAt = SystemClock.elapsedRealtime() + delayMs
        try {
            // Use Doze-respecting set() instead of setAndAllowWhileIdle() to avoid waking deep sleep.
            am.set(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                triggerAt,
                createScreenOffPollPendingIntent(),
            )
        } catch (e: Exception) {
            Log.w(TAG, "Failed to schedule screen-off Now Playing poll", e)
        }
    }

    private fun cancelScreenOffPoll() {
        try {
            alarmManager?.cancel(createScreenOffPollPendingIntent())
        } catch (_: Exception) {}
    }

    private fun createScreenOffPollPendingIntent(): PendingIntent {
        val intent = Intent(ACTION_SCREEN_OFF_POLL).setPackage(context.packageName)
        return PendingIntent.getBroadcast(
            context,
            REQUEST_CODE_SCREEN_OFF_POLL,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun hasValidatedInternet(): Boolean {
        val cm = connectivityManager ?: return true
        return try {
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        } catch (_: Exception) {
            false
        }
    }

    private fun cancelPendingProximityCheck() {
        proximityTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        proximityTimeoutRunnable = null
        activeProximityListener?.let { listener ->
            try {
                sensorManager?.unregisterListener(listener)
            } catch (_: Exception) {}
        }
        activeProximityListener = null
    }

    private fun checkProximityNotNear(onResult: (Boolean) -> Unit) {
        cancelPendingProximityCheck()
        val sm = sensorManager
        val sensor = sm?.getDefaultSensor(Sensor.TYPE_PROXIMITY)
        if (sm == null || sensor == null) {
            onResult(true)
            return
        }
        val completed = AtomicBoolean(false)
        val listener =
            object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent) {
                    if (!completed.compareAndSet(false, true)) return
                    cancelPendingProximityCheck()
                    val isFar = event.values.isEmpty() || event.values[0] >= sensor.maximumRange
                    onResult(isFar)
                }

                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
            }
        val timeout = Runnable {
            if (!completed.compareAndSet(false, true)) return@Runnable
            cancelPendingProximityCheck()
            onResult(true)
        }
        activeProximityListener = listener
        proximityTimeoutRunnable = timeout
        val registered =
            try {
                sm.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_FASTEST, mainHandler)
            } catch (_: Exception) {
                false
            }
        if (!registered) {
            if (completed.compareAndSet(false, true)) {
                cancelPendingProximityCheck()
                onResult(true)
            }
            return
        }
        mainHandler.postDelayed(timeout, PROXIMITY_CHECK_TIMEOUT_MS)
    }

    private fun syncMediaSessionListener() {
        val msm = mediaSessionManager ?: return
        val shouldListen = enabled && (autoDetect || screenOffAutoDetect)
        if (shouldListen && !mediaListenerRegistered) {
            try {
                msm.addOnActiveSessionsChangedListener(sessionsChangedListener, null, mainHandler)
                mediaListenerRegistered = true
                updateTrackedControllers(msm.getActiveSessions(null))
            } catch (e: SecurityException) {
                Log.w(TAG, "Unable to observe active media sessions", e)
                mediaListenerRegistered = false
            }
        } else if (!shouldListen && mediaListenerRegistered) {
            try {
                msm.removeOnActiveSessionsChangedListener(sessionsChangedListener)
            } catch (_: Exception) {}
            mediaListenerRegistered = false
            clearTrackedControllers()
            cancelPendingLocalTrackSave()
            activeLocalTrackKey = null
            displayedLocalDisplayKey = null
            lastSavedLocalTrackKey = null
        }
    }

    private fun updateTrackedControllers(controllers: List<MediaController>?) {
        val incoming = controllers.orEmpty()
        val incomingTokens = incoming.mapTo(HashSet()) { it.sessionToken }
        val iterator = trackedControllers.entries.iterator()
        while (iterator.hasNext()) {
            val (token, controller) = iterator.next()
            if (token !in incomingTokens) {
                try {
                    controller.unregisterCallback(mediaCallback)
                } catch (_: Exception) {}
                iterator.remove()
            }
        }
        for (controller in incoming) {
            val token = controller.sessionToken
            if (!trackedControllers.containsKey(token)) {
                try {
                    controller.registerCallback(mediaCallback, mainHandler)
                    trackedControllers[token] = controller
                } catch (_: Exception) {}
            }
        }
        refreshActiveMedia()
    }

    private fun clearTrackedControllers() {
        for (controller in trackedControllers.values) {
            try {
                controller.unregisterCallback(mediaCallback)
            } catch (_: Exception) {}
        }
        trackedControllers.clear()
    }

    private fun refreshActiveMedia() {
        if (!enabled || !(autoDetect || screenOffAutoDetect)) {
            return
        }
        var playingController: MediaController? = null
        var playingMetadata: MediaMetadata? = null
        for (controller in trackedControllers.values) {
            val state = controller.playbackState?.state ?: continue
            if (state != PlaybackState.STATE_PLAYING) continue
            val metadata = controller.metadata ?: continue
            val title = metadata.getString(MediaMetadata.METADATA_KEY_TITLE)?.trim().orEmpty()
            if (title.isNotEmpty()) {
                playingController = controller
                playingMetadata = metadata
                break
            }
        }

        if (playingController == null || playingMetadata == null) {
            if (activeLocalTrackKey != null || pendingLocalTrack != null) {
                cancelPendingLocalTrackSave()
                activeLocalTrackKey = null
                displayedLocalDisplayKey = null
                if (!recognizing.get()) {
                    mainHandler.removeCallbacks(restoreIdleRunnable)
                    mainHandler.postDelayed(restoreIdleRunnable, RESULT_TTL_MS)
                }
            }
            return
        }

        val title = playingMetadata.getString(MediaMetadata.METADATA_KEY_TITLE)?.trim().orEmpty()
        val artist =
            playingMetadata
                .getString(MediaMetadata.METADATA_KEY_ARTIST)
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: playingMetadata
                    .getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
                    ?.trim()
                    .orEmpty()
        val album =
            playingMetadata
                .getString(MediaMetadata.METADATA_KEY_ALBUM)
                ?.trim()
                ?.takeIf { it.isNotEmpty() }

        val trackKey = "${title.lowercase()}|${artist.lowercase()}"
        val displayKey = "$trackKey|${album.orEmpty().lowercase()}"
        activeLocalTrackKey = trackKey
        mainHandler.removeCallbacks(autoDetectRunnable)
        mainHandler.removeCallbacks(restoreIdleRunnable)

        if (recognizing.get() || displayKey == displayedLocalDisplayKey) {
            return
        }
        displayedLocalDisplayKey = displayKey

        val displayTitle = formatDisplayTitle(title, album)
        val displayArtist = artist.ifBlank { "" }
        val label =
            if (displayArtist.isNotEmpty()) {
                context.getString(R.string.now_playing_song_format, displayTitle, displayArtist)
            } else {
                displayTitle
            }
        val openUrl = "https://www.google.com/search?q=" + Uri.encode("$title $displayArtist".trim())
        val viewIntent = buildOpenSongIntent(title, displayArtist, openUrl)
        val openPendingIntent =
            PendingIntent.getActivity(
                context,
                REQUEST_CODE_OPEN_SONG,
                viewIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        repository.setState(
            AmbientIndicationState(
                text = displayTitle,
                subtitle = displayArtist.takeIf { it.isNotBlank() },
                openIntent = openPendingIntent,
                favoritingIntent = null,
                iconOverride = AmbientIndicationService.ICON_OVERRIDE_NONE,
                skipUnlock = false,
                iconDescription = label,
            )
        )

        if (trackKey != lastSavedLocalTrackKey) {
            val song =
                RecognizedSong(
                    title = title,
                    artist = displayArtist.ifBlank { "Unknown Artist" },
                    album = album,
                    coverArtUrl = null,
                    url = openUrl,
                )
            cancelPendingLocalTrackSave()
            pendingLocalTrack = PendingLocalTrack(trackKey, song, displayTitle, openUrl)
            mainHandler.postDelayed(saveLocalTrackRunnable, MEDIA_HISTORY_DEBOUNCE_MS)
        } else {
            cancelPendingLocalTrackSave()
        }
    }

    private fun cancelPendingLocalTrackSave() {
        mainHandler.removeCallbacks(saveLocalTrackRunnable)
        pendingLocalTrack = null
    }

    private data class PendingLocalTrack(
        val trackKey: String,
        val song: RecognizedSong,
        val displayTitle: String,
        val openUrl: String,
    )

    private fun showIdleStateIfEnabled() {
        if (!enabled || !lockscreenButton) {
            repository.clear()
            return
        }
        val prompt = context.getString(R.string.now_playing_tap_to_identify)
        repository.setState(
            AmbientIndicationState(
                text = "",
                openIntent = createRecognizePendingIntent(),
                favoritingIntent = null,
                iconOverride = AmbientIndicationService.ICON_OVERRIDE_NONE,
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

    private fun formatDisplayTitle(title: String, album: String?): String {
        val cleanAlbum = album?.trim().orEmpty()
        if (cleanAlbum.isEmpty()) return title
        if (title.contains("(From ", ignoreCase = true) || cleanAlbum.equals(title, ignoreCase = true)) {
            return title
        }
        return "$title (From \"$cleanAlbum\")"
    }

    private fun buildOpenSongIntent(title: String, artist: String, fallbackUrl: String): Intent {
        if (isPackageInstalled(PIXEL_NOW_PLAYING_PACKAGE)) {
            val historyIntent =
                Intent(ACTION_PIXEL_NOW_PLAYING_HISTORY).apply {
                    setPackage(PIXEL_NOW_PLAYING_PACKAGE)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            if (historyIntent.resolveActivity(context.packageManager) != null) {
                return historyIntent
            }
            context.packageManager.getLaunchIntentForPackage(PIXEL_NOW_PLAYING_PACKAGE)?.let {
                it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                return it
            }
        }

        val searchTerm = "$title $artist".trim()
        val query = Uri.encode(searchTerm)
        val rawPreferred =
            Settings.Secure.getStringForUser(
                    context.contentResolver,
                    Settings.Secure.NOW_PLAYING_MUSIC_APP,
                    UserHandle.USER_CURRENT,
                )
                .orEmpty()
                .trim()

        val targetPkg =
            when (rawPreferred.lowercase()) {
                "spotify" -> "com.spotify.music"
                "ytmusic" -> "com.google.android.apps.youtube.music"
                "applemusic" -> "com.apple.android.music"
                "youtube" -> "com.google.android.youtube"
                "" ->
                    when {
                        isPackageInstalled("com.spotify.music") -> "com.spotify.music"
                        isPackageInstalled("com.google.android.apps.youtube.music") ->
                            "com.google.android.apps.youtube.music"
                        isPackageInstalled("com.apple.android.music") -> "com.apple.android.music"
                        else -> ""
                    }
                else -> rawPreferred
            }

        if (targetPkg.isNotEmpty()) {
            buildIntentForPackage(targetPkg, title, artist, searchTerm, query)?.let { return it }
        }

        return Intent(Intent.ACTION_VIEW, Uri.parse(fallbackUrl)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    private fun buildIntentForPackage(
        pkg: String,
        title: String,
        artist: String,
        searchTerm: String,
        encodedQuery: String,
    ): Intent? {
        val pm = context.packageManager
        val knownUri =
            when (pkg) {
                "com.spotify.music" -> Uri.parse("https://open.spotify.com/search/$encodedQuery")
                "com.google.android.apps.youtube.music" ->
                    Uri.parse("https://music.youtube.com/search?q=$encodedQuery")
                "com.apple.android.music" ->
                    Uri.parse("https://music.apple.com/search?term=$encodedQuery")
                "com.google.android.youtube" ->
                    Uri.parse("https://www.youtube.com/results?search_query=$encodedQuery")
                "com.soundcloud.android" ->
                    Uri.parse("https://soundcloud.com/search?q=$encodedQuery")
                "deezer.android.app" -> Uri.parse("https://www.deezer.com/search/$encodedQuery")
                "com.amazon.mp3" -> Uri.parse("https://music.amazon.com/search/$encodedQuery")
                "com.aspiro.tidal" -> Uri.parse("https://listen.tidal.com/search?q=$encodedQuery")
                else -> null
            }

        if (knownUri != null) {
            val viewIntent =
                Intent(Intent.ACTION_VIEW, knownUri).apply {
                    setPackage(pkg)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            if (isPackageInstalled(pkg) && viewIntent.resolveActivity(pm) != null) {
                return viewIntent
            }
        }

        if (isPackageInstalled(pkg)) {
            // 1. Standard Android music search intent (supported by most music players)
            val mediaSearch =
                Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
                    setPackage(pkg)
                    putExtra(
                        MediaStore.EXTRA_MEDIA_FOCUS,
                        MediaStore.Audio.Media.ENTRY_CONTENT_TYPE,
                    )
                    putExtra(MediaStore.EXTRA_MEDIA_TITLE, title)
                    putExtra(MediaStore.EXTRA_MEDIA_ARTIST, artist)
                    putExtra(SearchManager.QUERY, searchTerm)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            if (mediaSearch.resolveActivity(pm) != null) return mediaSearch

            // 2. Standard ACTION_SEARCH intent
            val actionSearch =
                Intent(Intent.ACTION_SEARCH).apply {
                    setPackage(pkg)
                    putExtra(SearchManager.QUERY, searchTerm)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            if (actionSearch.resolveActivity(pm) != null) return actionSearch

            // 3. YouTube Music URL handler (for YTM clients like RiMusic/Metrolist/OuterTune/RVX)
            val ytmView =
                Intent(
                        Intent.ACTION_VIEW,
                        Uri.parse("https://music.youtube.com/search?q=$encodedQuery"),
                    )
                    .apply {
                        setPackage(pkg)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
            if (ytmView.resolveActivity(pm) != null) return ytmView

            // 4. Fallback: launch the selected app directly
            pm.getLaunchIntentForPackage(pkg)?.let { launch ->
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                launch.putExtra(SearchManager.QUERY, searchTerm)
                return launch
            }
        }

        if (knownUri != null) {
            return Intent(Intent.ACTION_VIEW, knownUri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        return null
    }

    private fun isPackageInstalled(packageName: String): Boolean =
        try {
            context.packageManager.getPackageInfo(packageName, 0)
            true
        } catch (_: Exception) {
            false
        }

    private fun broadcastState(
        state: String,
        title: String? = null,
        rawTitle: String? = null,
        artist: String? = null,
        album: String? = null,
        coverArtUrl: String? = null,
        url: String? = null,
        timestamp: Long = 0L,
    ) {
        val intent =
            Intent(ACTION_STATE_CHANGED).apply {
                setPackage("com.android.settings")
                putExtra(EXTRA_STATE, state)
                if (title != null) putExtra(EXTRA_TITLE, title)
                if (rawTitle != null) putExtra(EXTRA_RAW_TITLE, rawTitle)
                if (artist != null) putExtra(EXTRA_ARTIST, artist)
                if (album != null) putExtra(EXTRA_ALBUM, album)
                if (coverArtUrl != null) putExtra(EXTRA_COVER_ART, coverArtUrl)
                if (url != null) putExtra(EXTRA_URL, url)
                if (timestamp > 0L) putExtra(EXTRA_TIMESTAMP, timestamp)
            }
        context.sendBroadcastAsUser(intent, UserHandle.ALL)
    }

    private fun removeHistoryByTimestamps(timestamps: LongArray) {
        val removeSet = timestamps.toHashSet()
        scope.launch(Dispatchers.IO) {
            try {
                val resolver = context.contentResolver
                val existing =
                    Settings.Secure.getStringForUser(
                        resolver,
                        Settings.Secure.NOW_PLAYING_HISTORY,
                        UserHandle.USER_CURRENT,
                    )
                if (existing.isNullOrBlank()) return@launch
                val oldArray =
                    try {
                        JSONArray(existing)
                    } catch (_: Exception) {
                        return@launch
                    }
                val newArray = JSONArray()
                for (i in 0 until oldArray.length()) {
                    val item = oldArray.optJSONObject(i) ?: continue
                    val ts = item.optLong("timestamp", -1L)
                    if (ts !in removeSet) {
                        newArray.put(item)
                    }
                }
                Settings.Secure.putStringForUser(
                    resolver,
                    Settings.Secure.NOW_PLAYING_HISTORY,
                    if (newArray.length() == 0) "" else newArray.toString(),
                    UserHandle.USER_CURRENT,
                )
            } catch (e: Exception) {
                Log.w(TAG, "Failed to prune Now Playing history", e)
            }
        }
    }

    private fun saveToHistory(song: RecognizedSong, displayTitle: String, timestamp: Long) {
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

                var wasFavorite = false
                for (i in 0 until oldArray.length()) {
                    val item = oldArray.optJSONObject(i) ?: continue
                    if (
                        (item.optString("title") == displayTitle ||
                            item.optString("title") == song.title) &&
                            item.optString("artist") == song.artist
                    ) {
                        wasFavorite = item.optBoolean("favorite", false)
                        break
                    }
                }

                val newArray = JSONArray()
                val newEntry =
                    JSONObject()
                        .put("title", displayTitle)
                        .put("rawTitle", song.title)
                        .put("artist", song.artist)
                        .put("album", song.album ?: "")
                        .put("coverArt", song.coverArtUrl ?: "")
                        .put("url", song.url ?: "")
                        .put("favorite", wasFavorite)
                        .put("timestamp", timestamp)
                newArray.put(newEntry)

                for (i in 0 until oldArray.length()) {
                    if (newArray.length() >= MAX_HISTORY_ITEMS) break
                    val item = oldArray.optJSONObject(i) ?: continue
                    if (
                        i == 0 &&
                            (item.optString("title") == displayTitle ||
                                item.optString("title") == song.title) &&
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
        private const val PIXEL_NOW_PLAYING_PACKAGE = "com.google.android.apps.pixel.nowplaying"
        private const val ACTION_PIXEL_NOW_PLAYING_HISTORY =
            "com.google.android.apps.pixel.nowplaying.NOW_PLAYING_HISTORY"
        const val ACTION_RECOGNIZE = "com.android.systemui.nowplaying.ACTION_RECOGNIZE"
        const val ACTION_SCREEN_OFF_POLL = "com.android.systemui.nowplaying.ACTION_SCREEN_OFF_POLL"
        const val ACTION_UPDATE_SETTINGS = "com.android.systemui.nowplaying.ACTION_UPDATE_SETTINGS"
        const val ACTION_STATE_CHANGED = "com.android.systemui.nowplaying.ACTION_STATE_CHANGED"

        const val EXTRA_SETTING_ENABLED = "enabled"
        const val EXTRA_SETTING_LOCKSCREEN_BUTTON = "lockscreen_button"
        const val EXTRA_SETTING_AUTO_DETECT = "auto_detect"
        const val EXTRA_SETTING_SCREEN_OFF_AUTO_DETECT = "screen_off_auto_detect"
        const val EXTRA_SETTING_MUSIC_APP = "music_app"
        const val EXTRA_SETTING_OFFSET_X = "offset_x"
        const val EXTRA_SETTING_OFFSET_Y = "offset_y"
        const val EXTRA_SETTING_CLEAR_HISTORY = "clear_history"
        const val EXTRA_SETTING_REMOVE_HISTORY_TIMESTAMPS = "remove_history_timestamps"

        private const val MIN_OFFSET_X_DP = -120
        private const val MAX_OFFSET_X_DP = 120
        private const val MIN_OFFSET_Y_DP = -240
        private const val MAX_OFFSET_Y_DP = 160

        const val EXTRA_STATE = "state"
        const val EXTRA_TITLE = "title"
        const val EXTRA_RAW_TITLE = "raw_title"
        const val EXTRA_ARTIST = "artist"
        const val EXTRA_ALBUM = "album"
        const val EXTRA_COVER_ART = "cover_art"
        const val EXTRA_URL = "url"
        const val EXTRA_TIMESTAMP = "timestamp"

        const val STATE_IDLE = "idle"
        const val STATE_LISTENING = "listening"
        const val STATE_FOUND = "found"
        const val STATE_NOT_FOUND = "not_found"

        private const val REQUEST_CODE_RECOGNIZE = 9101
        private const val REQUEST_CODE_OPEN_SONG = 9102
        private const val REQUEST_CODE_SCREEN_OFF_POLL = 9103
        private const val RESULT_TTL_MS = 7_000L
        private const val NO_MATCH_TTL_MS = 3_500L
        private const val AUTO_DETECT_DELAY_MS = 800L
        private const val AUTO_DETECT_COOLDOWN_MS = 60_000L
        private const val MEDIA_HISTORY_DEBOUNCE_MS = 1_500L
        private const val SCREEN_OFF_INITIAL_DELAY_MS = 30_000L
        private const val WAKELOCK_TIMEOUT_MS = 10_000L
        private const val PROXIMITY_CHECK_TIMEOUT_MS = 400L
        private val SCREEN_OFF_BACKOFF_STEPS_MS =
            longArrayOf(90_000L, 90_000L, 180_000L, 180_000L, 300_000L, 300_000L)
        private const val MAX_HISTORY_ITEMS = 50
    }
}
