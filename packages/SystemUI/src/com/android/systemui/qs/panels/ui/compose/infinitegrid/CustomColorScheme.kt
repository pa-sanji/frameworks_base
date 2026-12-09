/*
 * Copyright (C) 2021 The Android Open Source Project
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
package com.android.systemui.qs.panels.ui.compose.infinitegrid

import android.app.ActivityManager
import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.os.SystemProperties
import android.os.UserHandle
import android.provider.Settings
import android.view.CrossWindowBlurListeners
import android.view.CrossWindowBlurListeners.CROSS_WINDOW_BLUR_SUPPORTED
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import java.util.concurrent.atomic.AtomicBoolean

private object BlurSupportState {
    private val blurEnabled = mutableStateOf(false)
    private val registered = AtomicBoolean(false)

    fun isBlurSupported(context: Context): Boolean {
        if (
            !CROSS_WINDOW_BLUR_SUPPORTED ||
                !ActivityManager.isHighEndGfx() ||
                SystemProperties.getBoolean("persist.sysui.disableBlur", false)
        ) {
            return false
        }
        if (registered.compareAndSet(false, true)) {
            try {
                val appContext = context.applicationContext ?: context
                val listeners = CrossWindowBlurListeners.getInstance()
                blurEnabled.value = listeners.isCrossWindowBlurEnabled
                listeners.addListener(appContext.mainExecutor) { enabled ->
                    blurEnabled.value = enabled
                }
            } catch (_: Throwable) {
                blurEnabled.value = false
            }
        }
        return blurEnabled.value
    }
}

private object AlternateColorState {
    private val alternateEnabled = mutableStateOf(false)
    private val registered = AtomicBoolean(false)

    fun isAlternateColorEnabled(context: Context): Boolean {
        if (registered.compareAndSet(false, true)) {
            val appContext = context.applicationContext ?: context
            val resolver = appContext.contentResolver
            val readValue = {
                Settings.System.getIntForUser(
                    resolver,
                    Settings.System.QS_TILE_ALTERNATE_COLOR,
                    0,
                    UserHandle.USER_CURRENT,
                ) == 1
            }
            alternateEnabled.value = readValue()
            try {
                resolver.registerContentObserver(
                    Settings.System.getUriFor(Settings.System.QS_TILE_ALTERNATE_COLOR),
                    false,
                    object : ContentObserver(Handler(Looper.getMainLooper())) {
                        override fun onChange(selfChange: Boolean) {
                            alternateEnabled.value = readValue()
                        }
                    },
                    UserHandle.USER_ALL,
                )
            } catch (_: Throwable) {}
        }
        return alternateEnabled.value
    }
}

class CustomColorScheme(private val context: Context) {

    private fun supportsBlursOnWindows(): Boolean {
        return BlurSupportState.isBlurSupported(context)
    }

    val qsTileColor: Color
        get() {
            val colorRes =
                if (supportsBlursOnWindows()) {
                    if (AlternateColorState.isAlternateColorEnabled(context)) {
                        com.android.internal.R.color.customColorSurfaceEffect2
                    } else {
                        com.android.internal.R.color.customColorSurfaceEffect1
                    }
                } else {
                    com.android.internal.R.color.materialColorSurfaceBright
                }
            return Color(context.resources.getColor(colorRes, context.theme))
        }

    companion object {
        val current: CustomColorScheme
            @Composable
            @ReadOnlyComposable
            get() = CustomColorScheme(LocalContext.current)
    }
}
