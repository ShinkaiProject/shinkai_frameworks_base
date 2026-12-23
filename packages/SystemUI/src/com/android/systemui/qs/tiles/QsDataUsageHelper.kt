/*
 * Copyright (C) 2026 The LineageOS Project
 *
 * Adapted from Lunaris-AOSP:
 *  - "SystemUI: Show daily data usage in Cellular and WiFi tiles" by
 *    Ghosuto <clash.raja10@gmail.com>
 *  - "SystemUI: Show daily data usage in QS footer" by
 *    Adithya <gh0strider.2k18.reborn@gmail.com>,
 *    AnkitGourav <Ankitgourav035@gmail.com>,
 *    Anushek Prasal <anushekprasal@gmail.com>,
 *    Jyotiraditya Panda <jyotiraditya@aospa.co> and
 *    Pranav Vashi <neobuddy89@gmail.com>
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

package com.android.systemui.qs.tiles

import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.SystemClock
import android.os.UserHandle
import android.provider.Settings
import android.text.format.Formatter
import android.util.Log
import com.android.settingslib.net.DataUsageController
import com.android.systemui.res.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Loads and formats the data usage shown in a network Quick Settings tile.
 *
 * Network stats are queried off the main thread and cached briefly so tile updates do not block
 * the UI. Changes to the visibility or reset cycle settings reload the usage immediately.
 */
class QsDataUsageHelper(
    private val context: Context,
    private val scope: CoroutineScope,
    private val handler: Handler,
    private val isWifi: Boolean,
    private val onUsageChanged: () -> Unit,
) {
    private companion object {
        const val TAG = "QsDataUsageHelper"
        const val REFRESH_INTERVAL_MS = 30_000L
        const val DEFAULT_SHOW_DATA_USAGE = 0
        const val DEFAULT_CYCLE = DataUsageController.DATA_USAGE_CYCLE_1_DAY
        const val KEY_SHOW_DATA_USAGE = "qs_show_data_usage_tile"
        const val KEY_DATA_USAGE_CYCLE = "qs_data_usage_cycle"
    }

    private val dataController = DataUsageController(context)
    private val lock = Any()

    private var showDataUsage = false
    private var cycle = DEFAULT_CYCLE
    private var listening = false
    private var loading = false
    private var pendingReload = false
    private var lastLoadedAt = 0L

    @Volatile
    var isEnabled: Boolean = false
        private set

    @Volatile
    var usageText: String = ""
        private set

    private val observer = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean, uri: Uri?) {
            val changed = synchronized(lock) {
                val previousShow = showDataUsage
                val previousCycle = cycle
                readSettingsLocked()
                val changed = previousShow != showDataUsage || previousCycle != cycle
                if (changed) {
                    isEnabled = showDataUsage
                    usageText = ""
                    if (listening && showDataUsage) {
                        loadLocked(force = true)
                    }
                }
                changed
            }
            if (changed) {
                onUsageChanged()
            }
        }
    }

    fun start() {
        synchronized(lock) {
            listening = true
            readSettingsLocked()
            isEnabled = showDataUsage
            if (showDataUsage) {
                loadLocked(force = true)
            } else {
                usageText = ""
            }
        }
        context.contentResolver.registerContentObserver(
            Settings.System.getUriFor(KEY_SHOW_DATA_USAGE),
            false,
            observer,
            UserHandle.USER_ALL,
        )
        context.contentResolver.registerContentObserver(
            Settings.System.getUriFor(KEY_DATA_USAGE_CYCLE),
            false,
            observer,
            UserHandle.USER_ALL,
        )
    }

    fun stop() {
        context.contentResolver.unregisterContentObserver(observer)
        synchronized(lock) {
            listening = false
        }
    }

    fun refresh() {
        synchronized(lock) {
            val previousShow = showDataUsage
            val previousCycle = cycle
            readSettingsLocked()
            if (previousShow != showDataUsage || previousCycle != cycle) {
                isEnabled = showDataUsage
                usageText = ""
                if (showDataUsage) {
                    loadLocked(force = true)
                }
            } else if (showDataUsage) {
                loadLocked(force = false)
            } else {
                usageText = ""
            }
        }
    }

    private fun readSettingsLocked() {
        val cr = context.contentResolver
        showDataUsage = Settings.System.getIntForUser(
            cr,
            KEY_SHOW_DATA_USAGE,
            DEFAULT_SHOW_DATA_USAGE,
            UserHandle.USER_CURRENT,
        ) != 0
        cycle = Settings.System.getIntForUser(
            cr,
            KEY_DATA_USAGE_CYCLE,
            DEFAULT_CYCLE,
            UserHandle.USER_CURRENT,
        )
    }

    private fun loadLocked(force: Boolean) {
        if (loading) {
            if (force) {
                pendingReload = true
            }
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastLoadedAt < REFRESH_INTERVAL_MS) {
            return
        }
        loading = true
        pendingReload = false
        val requestedCycle = cycle
        scope.launch {
            val text = withContext(Dispatchers.IO) {
                queryUsage(requestedCycle)
            }
            var shouldNotify = false
            var reload = false
            synchronized(lock) {
                loading = false
                lastLoadedAt = SystemClock.elapsedRealtime()
                shouldNotify = listening && showDataUsage && cycle == requestedCycle
                if (shouldNotify) {
                    usageText = text
                } else if (listening && showDataUsage) {
                    reload = true
                }
                if (pendingReload) {
                    pendingReload = false
                    if (listening && showDataUsage) {
                        reload = true
                    }
                }
                if (reload) {
                    loadLocked(force = true)
                }
            }
            if (shouldNotify) {
                onUsageChanged()
            }
        }
    }

    private fun queryUsage(requestedCycle: Int): String {
        return try {
            val info = if (isWifi) {
                dataController.getWifiDataUsageInfo(requestedCycle)
            } else {
                dataController.getMobileDataUsageInfo(requestedCycle)
            }
            if (info != null && info.usageLevel >= 0) {
                val size = Formatter.formatFileSize(
                    context,
                    info.usageLevel,
                    Formatter.FLAG_IEC_UNITS,
                )
                context.getString(R.string.quick_settings_cellular_detail_data_used, size)
            } else {
                ""
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to query ${if (isWifi) "Wi-Fi" else "mobile"} data usage", e)
            ""
        }
    }
}
