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

package com.google.ai.edge.gallery.ui.home

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.google.ai.edge.gallery.data.DataStoreRepository
import com.google.ai.edge.gallery.server.ChatSummaryDto
import com.google.ai.edge.gallery.server.DesktopConnectionPhase
import com.google.ai.edge.gallery.server.DesktopConnectionStatus
import com.google.ai.edge.gallery.server.ServerChatHistoryStore
import com.google.ai.edge.gallery.server.ServerService
import com.google.ai.edge.gallery.server.ServerSessionManager
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

private const val DEFAULT_START_TIMEOUT_MS = 5_000L

@HiltViewModel
class DesktopConnectionViewModel
private constructor(
  private val context: Context,
  private val sessionManager: ServerSessionManager,
  private val dataStoreRepository: DataStoreRepository?,
  private val chatHistoryStore: ServerChatHistoryStore?,
  @Suppress("UNUSED_PARAMETER") forTest: Boolean,
) : ViewModel() {

  @Inject
  constructor(
    @ApplicationContext context: Context,
    sessionManager: ServerSessionManager,
    dataStoreRepository: DataStoreRepository,
    chatHistoryStore: ServerChatHistoryStore,
  ) : this(context, sessionManager, dataStoreRepository, chatHistoryStore, false)

  internal constructor(
    context: Context,
    sessionManager: ServerSessionManager,
  ) : this(context, sessionManager, null, null, true)

  internal var startForegroundServiceFn: (Context) -> Unit = { ctx ->
    ContextCompat.startForegroundService(ctx, Intent(ctx, ServerService::class.java))
  }
  internal var stopServiceFn: (Context) -> Boolean = { ctx ->
    ctx.stopService(Intent(ctx, ServerService::class.java))
  }
  internal var hasNotificationPermissionFn: (Context) -> Boolean = { ctx ->
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
      true
    } else {
      ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) ==
        PackageManager.PERMISSION_GRANTED
    }
  }
  internal var startTimeoutMs: Long = DEFAULT_START_TIMEOUT_MS
  internal var timeoutDispatcher: CoroutineDispatcher = Dispatchers.Default
  internal var watchdogScopeOverride: CoroutineScope? = null

  private var startWatchdogJob: Job? = null

  private val _autoStartOnBoot =
    MutableStateFlow(dataStoreRepository?.readAutoStartDesktopServer() ?: false)
  val autoStartOnBoot: StateFlow<Boolean> = _autoStartOnBoot.asStateFlow()

  val connectionStatus: StateFlow<DesktopConnectionStatus> = sessionManager.connectionStatus
  val recentDesktopChats: StateFlow<List<ChatSummaryDto>> =
    chatHistoryStore?.recentChats ?: MutableStateFlow(emptyList())

  fun setAutoStartOnBoot(enabled: Boolean) {
    _autoStartOnBoot.value = enabled
    dataStoreRepository?.saveAutoStartDesktopServer(enabled)
  }

  fun reconnectDesktopConnection() {
    val phase = sessionManager.connectionStatus.value.phase
    if (
      phase == DesktopConnectionPhase.CONNECTED ||
        phase == DesktopConnectionPhase.WAITING_FOR_DESKTOP ||
        phase == DesktopConnectionPhase.ERROR
    ) {
      sessionManager.clearSession()
    }
  }

  fun needsNotificationPermission(): Boolean = !hasNotificationPermissionFn(context)

  fun onNotificationPermissionResult(granted: Boolean) {
    if (granted) {
      startDesktopConnection()
    } else {
      sessionManager.markServiceStartFailed(
        "Notification permission is required on Android 13+ to run the desktop foreground " +
          "service. Enable Notifications in App Settings and try again."
      )
    }
  }

  fun startDesktopConnection() {
    val phase = sessionManager.connectionStatus.value.phase
    if (
      phase == DesktopConnectionPhase.STARTING ||
        phase == DesktopConnectionPhase.WAITING_FOR_DESKTOP ||
        phase == DesktopConnectionPhase.CONNECTED
    ) {
      return
    }
    if (needsNotificationPermission()) {
      sessionManager.markServiceStartFailed(
        "Notification permission is required on Android 13+ before starting the desktop service."
      )
      return
    }
    if (!sessionManager.markServiceStarting()) {
      return
    }

    startWatchdogJob?.cancel()
    startWatchdogJob =
      (watchdogScopeOverride ?: viewModelScope).launch(timeoutDispatcher) {
        delay(startTimeoutMs)
        if (sessionManager.connectionStatus.value.phase == DesktopConnectionPhase.STARTING) {
          sessionManager.markServiceStartFailed(
            "Desktop service did not finish starting in time. Check notification or battery " +
              "restrictions and try again."
          )
        }
      }

    try {
      startForegroundServiceFn(context)
    } catch (e: CancellationException) {
      throw e
    } catch (t: Throwable) {
      startWatchdogJob?.cancel()
      startWatchdogJob = null
      sessionManager.markServiceStartFailed(
        "Could not start desktop service: ${t.message ?: t.javaClass.simpleName}"
      )
    }
  }

  fun stopDesktopConnection() {
    startWatchdogJob?.cancel()
    startWatchdogJob = null
    try {
      val stopped = stopServiceFn(context)
      if (!stopped) {
        sessionManager.markServiceStopped()
      }
    } catch (t: Throwable) {
      sessionManager.markServiceStartFailed(
        "Could not stop desktop service: ${t.message ?: t.javaClass.simpleName}"
      )
    }
  }
}
