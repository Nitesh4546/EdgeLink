/*
 * Copyright 2026 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.ai.edge.gallery.server

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import com.google.ai.edge.gallery.data.DataStoreRepository
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent

private const val TAG = "AGServerBootStarter"

// EdgeLink targets API 35 or higher, so dataSync cannot start from BOOT_COMPLETED on Android 15+.
internal fun supportsServerBootAutoStart(sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
  sdkInt < Build.VERSION_CODES.VANILLA_ICE_CREAM

@EntryPoint
@InstallIn(SingletonComponent::class)
interface ServerBootEntryPoint {
  fun dataStoreRepository(): DataStoreRepository

  fun sessionManager(): ServerSessionManager
}

object ServerBootStarter {
  fun onBootCompleted(context: Context) {
    try {
      val appContext = context.applicationContext
      val entryPoint = EntryPointAccessors.fromApplication(appContext, ServerBootEntryPoint::class.java)
      val autoStart = entryPoint.dataStoreRepository().readAutoStartDesktopServer()
      val hasPermission =
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
          true
        } else {
          ContextCompat.checkSelfPermission(appContext, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        }
      handleBootCompleted(
        autoStartEnabled = autoStart,
        hasNotificationPermission = hasPermission,
        sessionManager = entryPoint.sessionManager(),
        startForegroundService = {
          ContextCompat.startForegroundService(appContext, Intent(appContext, ServerService::class.java))
        },
      )
    } catch (t: Throwable) {
      Log.e(TAG, "Failed evaluating desktop server boot auto-start", t)
    }
  }

  internal fun handleBootCompleted(
    autoStartEnabled: Boolean,
    hasNotificationPermission: Boolean,
    sessionManager: ServerSessionManager,
    sdkInt: Int = Build.VERSION.SDK_INT,
    startForegroundService: () -> Unit,
  ) {
    if (!autoStartEnabled) return
    if (!supportsServerBootAutoStart(sdkInt)) {
      safeLogI("Skipping desktop server boot auto-start on Android 15 or later")
      return
    }
    if (!hasNotificationPermission) {
      safeLogW("Skipping desktop server boot auto-start: POST_NOTIFICATIONS not granted")
      sessionManager.markServiceStartFailed(
        "Boot auto-start skipped: grant notification permission on Android 13+ and tap Start Desktop Connection."
      )
      return
    }
    if (!sessionManager.markServiceStarting()) return
    try {
      safeLogI("Auto-starting ServerService after boot")
      startForegroundService()
    } catch (t: Throwable) {
      safeLogW("Boot auto-start of ServerService blocked: ${t.message}", t)
      sessionManager.markServiceStartFailed(
        "Boot auto-start blocked by Android (${t.message ?: t.javaClass.simpleName}). Tap Start Desktop Connection manually."
      )
    }
  }

  private fun safeLogI(message: String) {
    try {
      Log.i(TAG, message)
    } catch (_: Throwable) {}
  }

  private fun safeLogW(message: String, t: Throwable? = null) {
    try {
      if (t != null) Log.w(TAG, message, t) else Log.w(TAG, message)
    } catch (_: Throwable) {}
  }
}
