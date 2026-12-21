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

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.TimeZone
import java.util.UUID
import kotlin.math.sqrt
import org.json.JSONObject

/** Result of a song recognition attempt. */
internal data class RecognizedSong(
    val title: String,
    val artist: String,
    val album: String?,
    val coverArtUrl: String?,
    val url: String?,
)

/**
 * Records a short audio clip from the microphone, computes an on-device acoustic signature, and
 * queries Shazam's discovery endpoint without requiring an API key, root, or Shizuku.
 */
internal object ShazamRecognizer {

    private const val TAG = "ShazamRecognizer"
    private const val RECORD_DURATION_MS = 5000
    private const val TOTAL_SAMPLES =
        ShazamSignatureGenerator.SAMPLE_RATE * RECORD_DURATION_MS / 1000
    private const val EARLY_SILENCE_CHECK_SAMPLES = ShazamSignatureGenerator.SAMPLE_RATE
    private const val SILENCE_RMS_THRESHOLD = 15.0
    private const val CONNECT_TIMEOUT_MS = 8000
    private const val READ_TIMEOUT_MS = 8000

    fun recordAndRecognize(earlySilenceExit: Boolean = false): RecognizedSong? {
        val samples = recordAudio(earlySilenceExit) ?: return null
        if (computeRms(samples) < SILENCE_RMS_THRESHOLD) {
            Log.d(TAG, "Audio clip is mostly silence; skipping recognition")
            return null
        }
        val signature = ShazamSignatureGenerator.generateSignature(samples)
        if (signature == null) {
            Log.d(TAG, "Not enough spectral peaks to build signature")
            return null
        }
        return queryShazam(signature)
    }

    private fun recordAudio(earlySilenceExit: Boolean): ShortArray? {
        val minBufBytes =
            AudioRecord.getMinBufferSize(
                ShazamSignatureGenerator.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
        if (minBufBytes <= 0) {
            Log.e(TAG, "Invalid AudioRecord buffer size: $minBufBytes")
            return null
        }
        val bufferSize = maxOf(minBufBytes * 2, ShazamSignatureGenerator.SAMPLE_RATE)

        var recorder: AudioRecord? = null
        try {
            recorder =
                AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    ShazamSignatureGenerator.SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferSize,
                )
            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                Log.e(TAG, "AudioRecord failed to initialize")
                return null
            }

            val samples = ShortArray(TOTAL_SAMPLES)
            var totalRead = 0
            var checkedEarlySilence = false
            recorder.startRecording()
            while (totalRead < TOTAL_SAMPLES) {
                val read = recorder.read(samples, totalRead, minOf(2048, TOTAL_SAMPLES - totalRead))
                if (read < 0) {
                    Log.e(TAG, "AudioRecord read error: $read")
                    return null
                }
                totalRead += read
                if (
                    earlySilenceExit &&
                        !checkedEarlySilence &&
                        totalRead >= EARLY_SILENCE_CHECK_SAMPLES
                ) {
                    checkedEarlySilence = true
                    if (computeRms(samples, totalRead) < SILENCE_RMS_THRESHOLD) {
                        Log.d(TAG, "Early silence detected in first 1s; skipping remaining capture")
                        return null
                    }
                }
            }
            return samples
        } catch (e: SecurityException) {
            Log.e(TAG, "Missing RECORD_AUDIO permission", e)
            return null
        } catch (e: Exception) {
            Log.e(TAG, "Failed to record audio", e)
            return null
        } finally {
            try {
                recorder?.stop()
            } catch (_: Exception) {}
            try {
                recorder?.release()
            } catch (_: Exception) {}
        }
    }

    private fun computeRms(samples: ShortArray, length: Int = samples.size): Double {
        if (length <= 0) return 0.0
        var sum = 0.0
        for (i in 0 until length) {
            val s = samples[i].toDouble()
            sum += s * s
        }
        return sqrt(sum / length)
    }

    private fun queryShazam(signature: ShazamSignatureGenerator.SignatureResult): RecognizedSong? {
        val uuid1 = UUID.randomUUID().toString().uppercase()
        val uuid2 = UUID.randomUUID().toString().uppercase()
        val endpoint =
            "https://amp.shazam.com/discovery/v5/en/US/android/-/tag/$uuid1/$uuid2" +
                "?sync=true&webv3=true&sampling=true&connected=&shazamapiversion=v3" +
                "&sharehub=true&video=v3"

        val now = System.currentTimeMillis()
        val payload =
            JSONObject()
                .put(
                    "geolocation",
                    JSONObject()
                        .put("altitude", 300)
                        .put("latitude", 45)
                        .put("longitude", 2),
                )
                .put(
                    "signature",
                    JSONObject()
                        .put("samplems", signature.sampleMs)
                        .put("timestamp", now)
                        .put("uri", signature.uri),
                )
                .put("timestamp", now)
                .put("timezone", TimeZone.getDefault().id)

        var conn: HttpURLConnection? = null
        try {
            conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Content-Language", "en_US")
                setRequestProperty(
                    "User-Agent",
                    "Dalvik/2.1.0 (Linux; U; Android 14; Pixel 8 Build/UQ1A.240205.004)",
                )
            }
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                writer.write(payload.toString())
            }

            val code = conn.responseCode
            if (code !in 200..299) {
                Log.w(TAG, "Shazam endpoint returned HTTP $code")
                return null
            }

            val responseText =
                BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use {
                    it.readText()
                }
            val json = JSONObject(responseText)
            val track = json.optJSONObject("track") ?: return null
            val title = track.optString("title", "")
            val artist = track.optString("subtitle", "")
            if (title.isBlank()) return null

            val url =
                track.optString("url", "").ifBlank {
                    track.optJSONObject("share")?.optString("href", "") ?: ""
                }
            val images = track.optJSONObject("images")
            val coverArtUrl =
                images?.optString("coverarthq", "")?.ifBlank {
                    images.optString("coverart", "")
                }?.ifBlank { null }

            var album: String? = null
            val sections = track.optJSONArray("sections")
            if (sections != null) {
                for (i in 0 until sections.length()) {
                    val section = sections.optJSONObject(i) ?: continue
                    val metadata = section.optJSONArray("metadata") ?: continue
                    for (j in 0 until metadata.length()) {
                        val item = metadata.optJSONObject(j) ?: continue
                        if (item.optString("title").equals("Album", ignoreCase = true)) {
                            val text = item.optString("text", "").trim()
                            if (text.isNotEmpty()) {
                                album = text
                                break
                            }
                        }
                    }
                    if (album != null) break
                }
            }

            return RecognizedSong(
                title = title,
                artist = artist.ifBlank { "Unknown Artist" },
                album = album,
                coverArtUrl = coverArtUrl,
                url = url.ifBlank { null },
            )
        } catch (e: Exception) {
            Log.e(TAG, "Shazam recognition request failed", e)
            return null
        } finally {
            conn?.disconnect()
        }
    }
}
