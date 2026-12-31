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
 *
 * Modified by the EdgeLink project.
 */

package com.google.ai.edge.gallery.server

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

private const val TAG = "AGServerService"
private const val CHANNEL_ID = "edgelink_inference_server"
private const val CHANNEL_NAME = "EdgeLink Server"
private const val NOTIFICATION_ID = 9080
private const val WAKELOCK_TAG = "EdgeLink::HeadlessServerWakeLock"
private const val LEGACY_ACTION_START = "com.google.ai.edge.gallery.server.START"
private val DUPLICATE_CODE_SUFFIX_REGEX = Regex("""\s*\(code:\s*[^)]+\)""", RegexOption.IGNORE_CASE)

internal fun formatNotificationContent(state: PairingState): Pair<String, String> =
  when (state) {
    PairingState.WaitingForUsb ->
      "EdgeLink Server (Idle)" to "Waiting for USB connection..."
    is PairingState.RequestingPairing -> {
      val cleanedDetail =
        state.lastError
          ?.replace(DUPLICATE_CODE_SUFFIX_REGEX, "")
          ?.trim()
          ?.trimEnd('.')
          ?.takeIf { it.isNotEmpty() }
          ?: "Waiting for desktop connection"
      "Pairing Request • Code ${state.pairingCode}" to cleanedDetail
    }
    is PairingState.Paired ->
      "EdgeLink Server (Connected)" to "API listening on 127.0.0.1:8080 (Paired)"
  }

internal fun isAllowedServerServiceAction(action: String?): Boolean =
  action == null || action == ServerService.ACTION_START || action == LEGACY_ACTION_START

internal fun stopTimedOutServer(sessionManager: ServerSessionManager, stopService: () -> Unit) {
  sessionManager.markServiceStartFailed(
    "Desktop connection reached Android's background time limit. Open EdgeLink and tap Start Desktop Connection to resume."
  )
  stopService()
}

/**
 * Foreground service hosting the localhost HTTP API (`127.0.0.1:8080`) and USB pairing handshake
 * (`127.0.0.1:9000`) so the phone operates headlessly without touching the screen.
 *
 * Security boundary: exported in AndroidManifest.xml with
 * `android:permission="android.permission.DUMP"` so third-party apps cannot start or bind to it,
 * while the app itself and `adb shell` (which holds `DUMP`) can still start it directly.
 */
@AndroidEntryPoint
class ServerService : Service() {
  companion object {
    const val ACTION_START = "com.google.ai.edge.gallery.action.START_DESKTOP_SERVER"
  }

  @Inject lateinit var sessionManager: ServerSessionManager
  @Inject lateinit var downloadCoordinator: ServerDownloadCoordinator
  @Inject lateinit var runtimeCoordinator: ServerRuntimeCoordinator
  @Inject lateinit var usbHandshakeManager: UsbHandshakeManager
  @Inject lateinit var httpServer: EmbeddedHttpServer

  private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
  private var wakeLock: PowerManager.WakeLock? = null
  private lateinit var notificationManager: NotificationManager
  private var resourcesStarted = false
  private var stopping = false

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    val action = intent?.action
    val allowed = isAllowedServerServiceAction(action)
    if (!allowed) {
      Log.w(TAG, "Ignoring unexpected ServerService intent action: $action")
    }
    if (stopping) {
      stopSelf()
      return START_NOT_STICKY
    }
    if (resourcesStarted) return START_STICKY

    try {
      notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
      createNotificationChannel()
      promoteToForeground(sessionManager.pairingState.value)
      if (!allowed) {
        // Fulfill startForegroundService's promotion deadline before stopping an invalid launch.
        stopping = true
        stopSelf()
        return START_NOT_STICKY
      }

      resourcesStarted = true
      acquireWakeLock()

      downloadCoordinator.start()
      runtimeCoordinator.start()
      serviceScope.launch {
        sessionManager.pairingState.collectLatest { state ->
          updateNotification(state)
        }
      }

      httpServer.start()
      usbHandshakeManager.start()
      sessionManager.markServiceRunning()
      Log.i(TAG, "ServerService started (HTTP 127.0.0.1:8080, USB handshake 127.0.0.1:9000)")
    } catch (t: Exception) {
      Log.e(TAG, "Failed to start ServerService: ${t.message}", t)
      stopping = true
      sessionManager.markServiceStartFailed(
        "Failed to start desktop server: ${t.message ?: t.javaClass.simpleName}. " +
          "Open EdgeLink and tap Start Desktop Connection to try again."
      )
      stopSelf()
      return START_NOT_STICKY
    }
    return START_STICKY
  }

  override fun onTimeout(startId: Int, fgsType: Int) {
    stopping = true
    stopTimedOutServer(sessionManager) { stopSelf() }
  }

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onDestroy() {
    Log.i(TAG, "ServerService stopping")
    serviceScope.cancel()
    if (resourcesStarted) {
      stopResource("runtime", runtimeCoordinator::requestShutdown)
      stopResource("USB pairing", usbHandshakeManager::stop)
      stopResource("HTTP server", httpServer::stop)
      stopResource("download observers", downloadCoordinator::stop)
    }
    releaseWakeLock()
    stopResource("foreground notification") { stopForeground(STOP_FOREGROUND_REMOVE) }
    sessionManager.markServiceStopped()
    super.onDestroy()
  }

  private inline fun stopResource(name: String, stop: () -> Unit) {
    try {
      stop()
    } catch (e: Exception) {
      Log.w(TAG, "Error stopping $name: ${e.message}", e)
    }
  }

  private fun promoteToForeground(state: PairingState) {
    ServiceCompat.startForeground(
      this,
      NOTIFICATION_ID,
      buildNotification(state),
      ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
    )
  }

  private fun createNotificationChannel() {
    val channel =
      NotificationChannel(
          CHANNEL_ID,
          CHANNEL_NAME,
          NotificationManager.IMPORTANCE_LOW,
        )
        .apply {
          description = "Keeps the USB headless LLM inference server running"
          setShowBadge(false)
        }
    notificationManager.createNotificationChannel(channel)
  }

  private fun updateNotification(state: PairingState) {
    try {
      notificationManager.notify(NOTIFICATION_ID, buildNotification(state))
    } catch (e: SecurityException) {
      Log.w(TAG, "Cannot update notification without permission: ${e.message}")
    }
  }

  private fun buildNotification(state: PairingState): Notification {
    val (title, text) = formatNotificationContent(state)

    return NotificationCompat.Builder(this, CHANNEL_ID)
      .setContentTitle(title)
      .setContentText(text)
      .setSmallIcon(com.google.ai.edge.gallery.R.drawable.ic_stat_edgelink)
      .setOngoing(true)
      .setOnlyAlertOnce(true)
      .build()
  }

  private fun acquireWakeLock() {
    val powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
    val lock =
      powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKELOCK_TAG).apply {
        setReferenceCounted(false)
        acquire()
      }
    wakeLock = lock
  }

  private fun releaseWakeLock() {
    val lock = wakeLock ?: return
    wakeLock = null
    if (lock.isHeld) {
      try {
        lock.release()
      } catch (e: Exception) {
        Log.w(TAG, "Error releasing wake lock: ${e.message}")
      }
    }
  }
}
