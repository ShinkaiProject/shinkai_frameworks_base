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

import android.util.Base64
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sin

/**
 * Generates a Shazam-compatible acoustic fingerprint signature (`data:audio/vnd.shazam.sig;base64,...`)
 * from 16 kHz mono 16-bit PCM audio samples entirely on-device.
 */
internal object ShazamSignatureGenerator {

    const val SAMPLE_RATE = 16000
    private const val SAMPLE_RATE_CODE = 3 // 16000 Hz
    private const val FFT_SIZE = 2048
    private const val HOP_SIZE = 128
    private const val NUM_BINS = FFT_SIZE / 2 + 1 // 1025
    private const val RING_SIZE = 256
    private const val MAX_TIME_SECONDS = 3.1
    private const val MAX_PEAKS = 255

    private val HANNING_WINDOW =
        DoubleArray(FFT_SIZE) { i -> 0.5 * (1.0 - cos(2.0 * PI * (i + 1) / (FFT_SIZE + 1))) }

    private val FORMER_SPREAD_OFFSETS = intArrayOf(-1, -3, -6)
    private val NEIGHBOR_OFFSETS = intArrayOf(-10, -7, -4, -3, 1, 2, 5, 8)
    private val OTHER_OFFSETS =
        intArrayOf(-53, -45, 165, 172, 179, 186, 193, 200, 214, 221, 228, 235, 242, 249)

    data class SignatureResult(
        val uri: String,
        val sampleMs: Int,
    )

    private data class FrequencyPeak(
        val fftPassNumber: Int,
        val peakMagnitude: Int,
        val correctedPeakFrequencyBin: Int,
    )

    fun generateSignature(samples: ShortArray): SignatureResult? {
        if (samples.size < FFT_SIZE) return null

        val fftOutputs = Array(RING_SIZE) { DoubleArray(NUM_BINS) }
        var fftPos = 0
        val spreadFftOutputs = Array(RING_SIZE) { DoubleArray(NUM_BINS) }
        var spreadPos = 0
        var spreadWritten = 0

        val peaksByBand = Array(4) { ArrayList<FrequencyPeak>() }
        var totalPeaks = 0

        val real = DoubleArray(FFT_SIZE)
        val imag = DoubleArray(FFT_SIZE)
        val ringBuffer = ShortArray(FFT_SIZE)
        var ringPos = 0

        var offset = 0
        var numSamples = 0
        while (
            offset + HOP_SIZE <= samples.size &&
                (numSamples.toDouble() / SAMPLE_RATE < MAX_TIME_SECONDS || totalPeaks < MAX_PEAKS)
        ) {
            for (i in 0 until HOP_SIZE) {
                ringBuffer[(ringPos + i) and (FFT_SIZE - 1)] = samples[offset + i]
            }
            ringPos = (ringPos + HOP_SIZE) and (FFT_SIZE - 1)
            offset += HOP_SIZE
            numSamples += HOP_SIZE

            for (i in 0 until FFT_SIZE) {
                real[i] = ringBuffer[(ringPos + i) and (FFT_SIZE - 1)] * HANNING_WINDOW[i]
                imag[i] = 0.0
            }

            fft(real, imag)

            val fftOut = fftOutputs[fftPos]
            for (i in 0 until NUM_BINS) {
                val magSq = (real[i] * real[i] + imag[i] * imag[i]) / (1 shl 17)
                fftOut[i] = max(magSq, 1e-10)
            }
            fftPos = (fftPos + 1) and (RING_SIZE - 1)

            // Peak spreading in frequency and backward across time
            val spreadLast = fftOut.clone()
            for (pos in 0 until NUM_BINS) {
                if (pos < NUM_BINS - 2) {
                    spreadLast[pos] =
                        max(spreadLast[pos], max(spreadLast[pos + 1], spreadLast[pos + 2]))
                }
                var maxValue = spreadLast[pos]
                for (formerOffset in FORMER_SPREAD_OFFSETS) {
                    val formerOutput = spreadFftOutputs[(spreadPos + formerOffset) and (RING_SIZE - 1)]
                    if (formerOutput[pos] > maxValue) {
                        maxValue = formerOutput[pos]
                    }
                    formerOutput[pos] = maxValue
                }
            }
            spreadFftOutputs[spreadPos] = spreadLast
            spreadPos = (spreadPos + 1) and (RING_SIZE - 1)
            spreadWritten++

            // Peak recognition once enough spread history is available
            if (spreadWritten >= 46) {
                val fftMinus46 = fftOutputs[(fftPos - 46) and (RING_SIZE - 1)]
                val fftMinus49 = spreadFftOutputs[(spreadPos - 49) and (RING_SIZE - 1)]

                for (binPos in 10 until 1015) {
                    val peakVal = fftMinus46[binPos]
                    if (peakVal >= 1.0 / 64.0 && peakVal >= fftMinus49[binPos - 1]) {
                        var maxNeighbor = 0.0
                        for (neighborOffset in NEIGHBOR_OFFSETS) {
                            val neighborVal = fftMinus49[binPos + neighborOffset]
                            if (neighborVal > maxNeighbor) {
                                maxNeighbor = neighborVal
                            }
                        }

                        if (peakVal > maxNeighbor) {
                            var maxAdjacent = maxNeighbor
                            for (otherOffset in OTHER_OFFSETS) {
                                val adjVal =
                                    spreadFftOutputs[(spreadPos + otherOffset) and (RING_SIZE - 1)][
                                        binPos - 1
                                    ]
                                if (adjVal > maxAdjacent) {
                                    maxAdjacent = adjVal
                                }
                            }

                            if (peakVal > maxAdjacent) {
                                val fftNumber = spreadWritten - 46
                                val peakMag = ln(max(1.0 / 64.0, peakVal)) * 1477.3 + 6144.0
                                val peakMagBefore =
                                    ln(max(1.0 / 64.0, fftMinus46[binPos - 1])) * 1477.3 + 6144.0
                                val peakMagAfter =
                                    ln(max(1.0 / 64.0, fftMinus46[binPos + 1])) * 1477.3 + 6144.0

                                val peakVar1 = peakMag * 2.0 - peakMagBefore - peakMagAfter
                                if (peakVar1 > 0.0) {
                                    val peakVar2 = (peakMagAfter - peakMagBefore) * 32.0 / peakVar1
                                    val correctedBin = (binPos * 64 + peakVar2).toInt()
                                    val freqHz =
                                        correctedBin * (SAMPLE_RATE / 2.0 / 1024.0 / 64.0)

                                    val band =
                                        when {
                                            freqHz >= 250.0 && freqHz < 520.0 -> 0
                                            freqHz >= 520.0 && freqHz < 1450.0 -> 1
                                            freqHz >= 1450.0 && freqHz < 3500.0 -> 2
                                            freqHz >= 3500.0 && freqHz <= 5500.0 -> 3
                                            else -> -1
                                        }

                                    if (band >= 0) {
                                        peaksByBand[band].add(
                                            FrequencyPeak(
                                                fftPassNumber = fftNumber,
                                                peakMagnitude = peakMag.toInt().coerceIn(0, 65535),
                                                correctedPeakFrequencyBin =
                                                    correctedBin.coerceIn(0, 65535),
                                            )
                                        )
                                        totalPeaks++
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        if (totalPeaks < 8) return null

        val rawBytes = encodeSignature(numSamples, peaksByBand)
        val b64 = Base64.encodeToString(rawBytes, Base64.NO_WRAP)
        return SignatureResult(
            uri = "data:audio/vnd.shazam.sig;base64,$b64",
            sampleMs = (numSamples * 1000L / SAMPLE_RATE).toInt(),
        )
    }

    private fun encodeSignature(
        numSamples: Int,
        peaksByBand: Array<ArrayList<FrequencyPeak>>,
    ): ByteArray {
        val contents = ByteArrayOutputStream()

        for (band in 0 until 4) {
            val peaks = peaksByBand[band]
            if (peaks.isEmpty()) continue

            val bandBuf = ByteArrayOutputStream()
            var lastPass = 0
            for (peak in peaks) {
                if (peak.fftPassNumber - lastPass >= 255) {
                    bandBuf.write(0xFF)
                    writeIntLE(bandBuf, peak.fftPassNumber)
                    lastPass = peak.fftPassNumber
                }
                bandBuf.write((peak.fftPassNumber - lastPass) and 0xFF)
                writeShortLE(bandBuf, peak.peakMagnitude)
                writeShortLE(bandBuf, peak.correctedPeakFrequencyBin)
                lastPass = peak.fftPassNumber
            }

            val bandBytes = bandBuf.toByteArray()
            writeIntLE(contents, 0x60030040 + band)
            writeIntLE(contents, bandBytes.size)
            contents.write(bandBytes)
            val pad = (4 - (bandBytes.size % 4)) % 4
            for (i in 0 until pad) contents.write(0)
        }

        val contentBytes = contents.toByteArray()
        val bodySize = contentBytes.size + 8

        val headerAndBody = ByteBuffer.allocate(48 + bodySize).order(ByteOrder.LITTLE_ENDIAN)
        headerAndBody.putInt(0xcafe2580.toInt()) // magic1
        headerAndBody.putInt(0) // crc32 placeholder
        headerAndBody.putInt(bodySize) // size_minus_header
        headerAndBody.putInt(0x94119c00.toInt()) // magic2
        headerAndBody.putInt(0)
        headerAndBody.putInt(0)
        headerAndBody.putInt(0)
        headerAndBody.putInt(SAMPLE_RATE_CODE shl 27)
        headerAndBody.putInt(0)
        headerAndBody.putInt(0)
        headerAndBody.putInt(numSamples + (SAMPLE_RATE * 0.24).toInt())
        headerAndBody.putInt((15 shl 19) + 0x40000)

        // Body TLV header (size includes the 8-byte TLV header itself)
        headerAndBody.putInt(0x40000000)
        headerAndBody.putInt(bodySize)
        headerAndBody.put(contentBytes)

        val result = headerAndBody.array()
        val crc = CRC32()
        crc.update(result, 8, result.size - 8)
        ByteBuffer.wrap(result, 4, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(crc.value.toInt())

        return result
    }

    private fun writeIntLE(out: ByteArrayOutputStream, value: Int) {
        out.write(value and 0xFF)
        out.write((value ushr 8) and 0xFF)
        out.write((value ushr 16) and 0xFF)
        out.write((value ushr 24) and 0xFF)
    }

    private fun writeShortLE(out: ByteArrayOutputStream, value: Int) {
        out.write(value and 0xFF)
        out.write((value ushr 8) and 0xFF)
    }

    /** In-place iterative radix-2 Cooley-Tukey FFT. */
    private fun fft(real: DoubleArray, imag: DoubleArray) {
        val n = real.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = real[i]
                real[i] = real[j]
                real[j] = tr
                val ti = imag[i]
                imag[i] = imag[j]
                imag[j] = ti
            }
        }

        var len = 2
        while (len <= n) {
            val halfLen = len shr 1
            val angle = -2.0 * PI / len
            val wLenR = cos(angle)
            val wLenI = sin(angle)
            var i = 0
            while (i < n) {
                var wR = 1.0
                var wI = 0.0
                for (k in 0 until halfLen) {
                    val uR = real[i + k]
                    val uI = imag[i + k]
                    val vR = real[i + k + halfLen] * wR - imag[i + k + halfLen] * wI
                    val vI = real[i + k + halfLen] * wI + imag[i + k + halfLen] * wR
                    real[i + k] = uR + vR
                    imag[i + k] = uI + vI
                    real[i + k + halfLen] = uR - vR
                    imag[i + k + halfLen] = uI - vI
                    val nextWR = wR * wLenR - wI * wLenI
                    wI = wR * wLenI + wI * wLenR
                    wR = nextWR
                }
                i += len
            }
            len = len shl 1
        }
    }
}
