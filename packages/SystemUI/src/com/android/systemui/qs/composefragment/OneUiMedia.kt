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

import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.UserHandle
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import com.android.compose.theme.LocalAndroidColorScheme
import com.android.systemui.Dependency
import com.android.systemui.plugins.ActivityStarter
import com.android.systemui.res.R
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.coroutines.delay

private val appLabelCache = ConcurrentHashMap<String, String>()
private val customActionIconCache = ConcurrentHashMap<String, ImageBitmap>()

@Immutable
private data class OneUiMediaAction(
    val action: String,
    val name: CharSequence?,
    val iconBitmap: ImageBitmap,
    val extras: android.os.Bundle?,
)

@Immutable
private data class OneUiMediaState(
    val controller: MediaController,
    val title: String,
    val subtitle: String,
    val artwork: Bitmap?,
    val isPlaying: Boolean,
    val positionMs: Long,
    val durationMs: Long,
    val speed: Float,
    val lastUpdateTimeMs: Long,
    val customActions: List<OneUiMediaAction>,
)

@Composable
internal fun OneUiMediaCard(
    animate: () -> Boolean = { true },
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val mediaState = rememberActiveOneUiMediaState(context)

    val cardColor = LocalAndroidColorScheme.current.surfaceEffect1
    val accentColor = MaterialTheme.colorScheme.primary
    val onAccentColor = MaterialTheme.colorScheme.onPrimary
    val onSurface = MaterialTheme.colorScheme.onSurface
    val onSurfaceVariant = MaterialTheme.colorScheme.onSurfaceVariant

    var isScrubbing by remember { mutableStateOf(false) }
    var scrubFraction by remember { mutableFloatStateOf(0f) }
    var livePositionMs by
        remember(mediaState?.controller) { mutableLongStateOf(mediaState?.positionMs ?: 0L) }
    var isAnimating by remember { mutableStateOf(animate()) }

    LaunchedEffect(animate) {
        snapshotFlow { animate() }.collect { isAnimating = it }
    }

    LaunchedEffect(
        isAnimating,
        mediaState?.isPlaying,
        mediaState?.positionMs,
        mediaState?.lastUpdateTimeMs,
        mediaState?.speed,
        mediaState?.durationMs,
    ) {
        if (mediaState == null) {
            isScrubbing = false
            livePositionMs = 0L
            return@LaunchedEffect
        }
        livePositionMs = mediaState.currentPositionMs()
        if (!isAnimating) return@LaunchedEffect
        while (mediaState.isPlaying && mediaState.durationMs > 0L) {
            delay(500L)
            if (!isScrubbing) {
                livePositionMs = mediaState.currentPositionMs()
            }
        }
    }

    val durationMs = mediaState?.durationMs ?: 0L
    val isPlaying = mediaState?.isPlaying == true
    val progressProvider: () -> Float = {
        if (mediaState == null) {
            0f
        } else if (isScrubbing) {
            scrubFraction
        } else if (durationMs > 0L) {
            (livePositionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
        } else {
            0f
        }
    }

    val onCardClick =
        remember(mediaState?.controller, context) {
            {
                mediaState?.controller?.let { launchMediaApp(context, it) }
                Unit
            }
        }

    val cardInteractionSource = remember { MutableInteractionSource() }

    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(26.dp))
                .background(cardColor)
                .clickable(
                    interactionSource = cardInteractionSource,
                    indication = null,
                    enabled = mediaState != null,
                    onClick = onCardClick,
                )
                .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Top row: artwork + title/artist + mint pill play/pause button
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier =
                    Modifier.size(46.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(onSurface.copy(alpha = 0.12f)),
                contentAlignment = Alignment.Center,
            ) {
                val artBitmap =
                    remember(mediaState?.artwork) { mediaState?.artwork?.asImageBitmap() }
                if (artBitmap != null) {
                    Image(
                        bitmap = artBitmap,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Icon(
                        painter = painterResource(R.drawable.ic_volume_media),
                        contentDescription = null,
                        tint = onSurfaceVariant,
                        modifier = Modifier.size(22.dp),
                    )
                }
            }

            Spacer(Modifier.width(12.dp))

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = mediaState?.title ?: "No media playing",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = if (mediaState != null) onSurface else onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val subtitle = mediaState?.subtitle.orEmpty()
                if (subtitle.isNotEmpty()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            Spacer(Modifier.width(12.dp))

            Box(
                modifier =
                    Modifier.width(54.dp)
                        .height(38.dp)
                        .clip(RoundedCornerShape(19.dp))
                        .background(
                            if (mediaState != null) accentColor else onSurface.copy(alpha = 0.14f)
                        )
                        .clickable(enabled = mediaState != null) {
                            val controls = mediaState?.controller?.transportControls ?: return@clickable
                            if (isPlaying) {
                                controls.pause()
                            } else {
                                controls.play()
                            }
                        },
                contentAlignment = Alignment.Center,
            ) {
                OneUiPlayPauseIcon(
                    isPlaying = isPlaying,
                    tint = if (mediaState != null) onAccentColor else onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
        }

        // Bottom row: Prev + Squiggly progress bar + Next + optional custom actions (Favorite / Repeat)
        Row(
            modifier = Modifier.fillMaxWidth().height(32.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            IconButton(
                onClick = { mediaState?.controller?.transportControls?.skipToPrevious() },
                enabled = mediaState != null,
                modifier = Modifier.size(32.dp),
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_media_prev),
                    contentDescription = null,
                    tint = if (mediaState != null) onSurface else onSurfaceVariant.copy(alpha = 0.5f),
                    modifier = Modifier.size(14.dp),
                )
            }

            OneUiSquigglyProgressBar(
                progressProvider = progressProvider,
                isPlaying = isPlaying,
                animateWave = isAnimating,
                activeColor = accentColor,
                inactiveColor = onSurface.copy(alpha = 0.28f),
                thumbColor = if (mediaState != null) onSurface else onSurfaceVariant.copy(alpha = 0.5f),
                enabled = mediaState != null && durationMs > 0L,
                onScrubStart = { fraction ->
                    isScrubbing = true
                    scrubFraction = fraction
                },
                onScrubChange = { fraction -> scrubFraction = fraction },
                onScrubEnd = { fraction ->
                    isScrubbing = false
                    if (mediaState != null && durationMs > 0L) {
                        val targetMs = (fraction * durationMs).toLong()
                        livePositionMs = targetMs
                        mediaState.controller.transportControls.seekTo(targetMs)
                    }
                },
                modifier = Modifier.weight(1f).height(28.dp),
            )

            IconButton(
                onClick = { mediaState?.controller?.transportControls?.skipToNext() },
                enabled = mediaState != null,
                modifier = Modifier.size(32.dp),
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_media_next),
                    contentDescription = null,
                    tint = if (mediaState != null) onSurface else onSurfaceVariant.copy(alpha = 0.5f),
                    modifier = Modifier.size(14.dp),
                )
            }

            mediaState?.customActions?.take(2)?.forEach { customAction ->
                IconButton(
                    onClick = {
                        mediaState.controller.transportControls.sendCustomAction(
                            customAction.action,
                            customAction.extras,
                        )
                    },
                    modifier = Modifier.size(32.dp),
                ) {
                    Icon(
                        bitmap = customAction.iconBitmap,
                        contentDescription = customAction.name?.toString(),
                        tint = onSurface.copy(alpha = 0.85f),
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun OneUiPlayPauseIcon(
    isPlaying: Boolean,
    tint: Color,
    modifier: Modifier = Modifier,
) {
    val playPath = remember { Path() }
    Canvas(modifier = modifier) {
        if (isPlaying) {
            val barWidth = size.width * 0.24f
            val barHeight = size.height * 0.72f
            val top = (size.height - barHeight) / 2f
            val corner = CornerRadius(barWidth * 0.35f, barWidth * 0.35f)
            val leftX = size.width * 0.20f
            val rightX = size.width - leftX - barWidth
            drawRoundRect(
                color = tint,
                topLeft = Offset(leftX, top),
                size = Size(barWidth, barHeight),
                cornerRadius = corner,
            )
            drawRoundRect(
                color = tint,
                topLeft = Offset(rightX, top),
                size = Size(barWidth, barHeight),
                cornerRadius = corner,
            )
        } else {
            playPath.rewind()
            playPath.moveTo(size.width * 0.24f, size.height * 0.14f)
            playPath.lineTo(size.width * 0.84f, size.height * 0.50f)
            playPath.lineTo(size.width * 0.24f, size.height * 0.86f)
            playPath.close()
            drawPath(path = playPath, color = tint)
        }
    }
}

@Composable
private fun OneUiSquigglyProgressBar(
    progressProvider: () -> Float,
    isPlaying: Boolean,
    animateWave: Boolean,
    activeColor: Color,
    inactiveColor: Color,
    thumbColor: Color,
    enabled: Boolean,
    onScrubStart: (Float) -> Unit,
    onScrubChange: (Float) -> Unit,
    onScrubEnd: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    val amplitudeFractionState =
        animateFloatAsState(
            targetValue = if (isPlaying) 1f else 0f,
            label = "OneUiSquigglyAmplitude",
        )
    var phase by remember { mutableFloatStateOf(0f) }
    val wavePath = remember { Path() }

    LaunchedEffect(isPlaying, animateWave) {
        if (!isPlaying || !animateWave) return@LaunchedEffect
        var lastFrameNs = 0L
        while (true) {
            withFrameNanos { frameNs ->
                if (lastFrameNs != 0L) {
                    val dtSec = (frameNs - lastFrameNs) / 1_000_000_000f
                    phase = (phase + dtSec * 4.2f) % (2f * PI.toFloat())
                }
                lastFrameNs = frameNs
            }
        }
    }

    var latestFraction by remember { mutableFloatStateOf(0f) }
    val gestureModifier =
        if (enabled) {
            Modifier.pointerInput(enabled) {
                    detectTapGestures { offset ->
                        val frac = (offset.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                        onScrubStart(frac)
                        onScrubEnd(frac)
                    }
                }
                .pointerInput(enabled) {
                    detectHorizontalDragGestures(
                        onDragStart = { offset ->
                            val frac = (offset.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                            latestFraction = frac
                            onScrubStart(frac)
                        },
                        onHorizontalDrag = { change, _ ->
                            val frac =
                                (change.position.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                            latestFraction = frac
                            onScrubChange(frac)
                        },
                        onDragEnd = { onScrubEnd(latestFraction) },
                        onDragCancel = { onScrubEnd(latestFraction) },
                    )
                }
        } else {
            Modifier
        }

    Canvas(modifier = modifier.then(gestureModifier)) {
        val currentProgress = progressProvider().coerceIn(0f, 1f)
        val centerY = size.height / 2f
        val thumbWidth = 3.dp.toPx()
        val thumbHeight = 14.dp.toPx()
        val strokeWidth = 2.5.dp.toPx()
        val waveLength = 22.dp.toPx()
        val maxAmplitude = 3.2.dp.toPx() * amplitudeFractionState.value
        val usableWidth = (size.width - thumbWidth).coerceAtLeast(0f)
        val thumbCenterX = (thumbWidth / 2f) + usableWidth * currentProgress
        val gap = 4.dp.toPx()

        // Active squiggly segment (left of thumb)
        val activeEndX = (thumbCenterX - gap).coerceAtLeast(0f)
        if (activeEndX > 1f) {
            wavePath.rewind()
            val stepPx = 3.dp.toPx()
            var x = 0f
            var first = true
            while (x <= activeEndX) {
                val edgeFade =
                    ((activeEndX - x) / (waveLength * 0.5f)).coerceIn(0f, 1f)
                val y =
                    centerY +
                        sin((x / waveLength) * 2f * PI.toFloat() - phase) *
                            maxAmplitude *
                            edgeFade
                if (first) {
                    wavePath.moveTo(x, y)
                    first = false
                } else {
                    wavePath.lineTo(x, y)
                }
                x += stepPx
            }
            wavePath.lineTo(activeEndX, centerY)
            drawPath(
                path = wavePath,
                color = activeColor,
                style =
                    Stroke(
                        width = strokeWidth,
                        cap = StrokeCap.Round,
                        join = StrokeJoin.Round,
                    ),
            )
        }

        // Inactive straight line (right of thumb)
        val inactiveStartX = (thumbCenterX + gap).coerceAtMost(size.width)
        if (inactiveStartX < size.width - 1f) {
            drawLine(
                color = inactiveColor,
                start = Offset(inactiveStartX, centerY),
                end = Offset(size.width, centerY),
                strokeWidth = 2.dp.toPx(),
                cap = StrokeCap.Round,
            )
        }

        // Vertical pill thumb handle
        drawRoundRect(
            color = thumbColor,
            topLeft = Offset(thumbCenterX - thumbWidth / 2f, centerY - thumbHeight / 2f),
            size = Size(thumbWidth, thumbHeight),
            cornerRadius = CornerRadius(thumbWidth / 2f, thumbWidth / 2f),
        )
    }
}

private fun launchMediaApp(context: Context, controller: MediaController) {
    val activityStarter = runCatching { Dependency.get(ActivityStarter::class.java) }.getOrNull()
    val sessionActivity = runCatching { controller.sessionActivity }.getOrNull()
    if (sessionActivity != null) {
        if (activityStarter != null) {
            activityStarter.postStartActivityDismissingKeyguard(sessionActivity)
            return
        }
        val sent =
            runCatching {
                    val options =
                        ActivityOptions.makeBasic()
                            .setPendingIntentBackgroundActivityStartMode(
                                ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                            )
                    sessionActivity.send(options.toBundle())
                    true
                }
                .getOrDefault(false)
        if (sent) return
    }

    val launchIntent =
        runCatching { context.packageManager.getLaunchIntentForPackage(controller.packageName) }
            .getOrNull()
            ?.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            } ?: return

    if (activityStarter != null) {
        activityStarter.postStartActivityDismissingKeyguard(launchIntent, 0)
    } else {
        runCatching { context.startActivityAsUser(launchIntent, UserHandle.CURRENT) }
    }
}

private fun OneUiMediaState.currentPositionMs(): Long {
    if (!isPlaying || lastUpdateTimeMs <= 0L) return positionMs.coerceAtLeast(0L)
    val elapsed = (SystemClock.elapsedRealtime() - lastUpdateTimeMs).coerceAtLeast(0L)
    val computed = positionMs + (elapsed * speed).toLong()
    return if (durationMs > 0L) computed.coerceIn(0L, durationMs) else computed.coerceAtLeast(0L)
}

@Composable
private fun rememberActiveOneUiMediaState(context: Context): OneUiMediaState? {
    val sessionManager =
        remember(context) { context.getSystemService(MediaSessionManager::class.java) }
    var activeState by remember { mutableStateOf<OneUiMediaState?>(null) }

    DisposableEffect(sessionManager) {
        if (sessionManager == null) {
            return@DisposableEffect onDispose {}
        }

        val mainHandler = Handler(Looper.getMainLooper())
        val trackedCallbacks = mutableMapOf<MediaController, MediaController.Callback>()
        var currentControllers: List<MediaController> = emptyList()

        fun refreshActiveState() {
            val chosen =
                currentControllers.firstOrNull {
                    it.playbackState?.state == PlaybackState.STATE_PLAYING ||
                        it.playbackState?.state == PlaybackState.STATE_BUFFERING
                }
                    ?: currentControllers.firstOrNull { it.metadata != null }
                    ?: currentControllers.firstOrNull()
            activeState = chosen?.toOneUiMediaState(context)
        }

        fun updateControllers(controllers: List<MediaController>?) {
            val nextList = controllers.orEmpty()
            val nextTokens = nextList.map { it.sessionToken }.toSet()

            // Unregister callbacks for sessions that are no longer active
            val iterator = trackedCallbacks.entries.iterator()
            while (iterator.hasNext()) {
                val (ctrl, cb) = iterator.next()
                if (ctrl.sessionToken !in nextTokens) {
                    runCatching { ctrl.unregisterCallback(cb) }
                    iterator.remove()
                }
            }

            // Register callbacks for any newly active sessions
            val existingTokens = trackedCallbacks.keys.map { it.sessionToken }.toSet()
            nextList.forEach { ctrl ->
                if (ctrl.sessionToken !in existingTokens) {
                    val cb =
                        object : MediaController.Callback() {
                            override fun onPlaybackStateChanged(state: PlaybackState?) {
                                refreshActiveState()
                            }

                            override fun onMetadataChanged(metadata: MediaMetadata?) {
                                refreshActiveState()
                            }

                            override fun onSessionDestroyed() {
                                currentControllers =
                                    currentControllers.filterNot {
                                        it.sessionToken == ctrl.sessionToken
                                    }
                                trackedCallbacks.remove(ctrl)
                                refreshActiveState()
                            }
                        }
                    runCatching { ctrl.registerCallback(cb, mainHandler) }
                    trackedCallbacks[ctrl] = cb
                }
            }

            currentControllers = nextList
            refreshActiveState()
        }

        val sessionsListener =
            MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
                mainHandler.post { updateControllers(controllers) }
            }

        val userHandle = UserHandle.of(UserHandle.myUserId())
        val registered =
            runCatching {
                    sessionManager.addOnActiveSessionsChangedListener(
                        null,
                        UserHandle.ALL,
                        context.mainExecutor,
                        sessionsListener,
                    )
                    updateControllers(sessionManager.getActiveSessionsForUser(null, UserHandle.ALL))
                    true
                }
                .getOrDefault(false)

        if (!registered) {
            runCatching {
                sessionManager.addOnActiveSessionsChangedListener(
                    null,
                    userHandle,
                    context.mainExecutor,
                    sessionsListener,
                )
                updateControllers(sessionManager.getActiveSessionsForUser(null, userHandle))
            }
        }

        onDispose {
            trackedCallbacks.forEach { (ctrl, cb) -> runCatching { ctrl.unregisterCallback(cb) } }
            trackedCallbacks.clear()
            runCatching { sessionManager.removeOnActiveSessionsChangedListener(sessionsListener) }
        }
    }

    return activeState
}

private fun MediaController.toOneUiMediaState(context: Context): OneUiMediaState {
    val meta = metadata
    val appLabel =
        appLabelCache.getOrPut(packageName) {
            runCatching {
                    val appInfo = context.packageManager.getApplicationInfo(packageName, 0)
                    context.packageManager.getApplicationLabel(appInfo).toString()
                }
                .getOrDefault("")
        }
    val title =
        meta?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)?.takeIf { it.isNotBlank() }
            ?: meta?.getString(MediaMetadata.METADATA_KEY_TITLE)?.takeIf { it.isNotBlank() }
            ?: appLabel.takeIf { it.isNotBlank() }
            ?: "Media"
    val subtitle =
        meta?.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)?.takeIf { it.isNotBlank() }
            ?: meta?.getString(MediaMetadata.METADATA_KEY_ARTIST)?.takeIf { it.isNotBlank() }
            ?: meta?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)?.takeIf { it.isNotBlank() }
            ?: meta?.getString(MediaMetadata.METADATA_KEY_ALBUM)?.takeIf { it.isNotBlank() }
            ?: ""
    val artwork =
        meta?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: meta?.getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: meta?.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
    val duration = (meta?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L).coerceAtLeast(0L)
    val pb = playbackState
    val isPlaying = pb?.state == PlaybackState.STATE_PLAYING
    val customActions =
        pb?.customActions?.take(2)?.mapNotNull { ca ->
            val cacheKey = "$packageName:${ca.icon}"
            val iconBitmap =
                customActionIconCache[cacheKey]
                    ?: runCatching {
                            val pkgRes =
                                context.packageManager.getResourcesForApplication(packageName)
                            pkgRes.getDrawable(ca.icon, null)?.mutate()?.toBitmap(48, 48)
                                ?.asImageBitmap()
                        }
                        .getOrNull()
                        ?.also { customActionIconCache[cacheKey] = it }
            if (iconBitmap != null) {
                OneUiMediaAction(
                    action = ca.action,
                    name = ca.name,
                    iconBitmap = iconBitmap,
                    extras = ca.extras,
                )
            } else {
                null
            }
        } ?: emptyList()

    return OneUiMediaState(
        controller = this,
        title = title,
        subtitle = subtitle,
        artwork = artwork,
        isPlaying = isPlaying,
        positionMs = pb?.position ?: 0L,
        durationMs = duration,
        speed = pb?.playbackSpeed ?: 1f,
        lastUpdateTimeMs = pb?.lastPositionUpdateTime ?: 0L,
        customActions = customActions,
    )
}
