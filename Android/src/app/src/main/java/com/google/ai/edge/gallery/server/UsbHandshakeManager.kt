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

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import com.google.ai.edge.gallery.BuildConfig
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private const val TAG = "AGUsbHandshake"
private const val ACTION_USB_STATE = "android.hardware.usb.action.USB_STATE"
private const val USB_EXTRA_CONNECTED = "connected"
private const val HANDSHAKE_HOST = "127.0.0.1"
private const val HANDSHAKE_PORT = 9000
private const val CONNECT_TIMEOUT_MS = 2_000
private const val BYE_CONNECT_TIMEOUT_MS = 350
private const val READ_TIMEOUT_MS = 45_000
private const val RETRY_DELAY_MS = 3_000L
private const val MAX_RETRY_BACKOFF_MS = 30_000L
private const val DENY_COOLDOWN_MS = 10_000L
private const val REFUSAL_SUMMARY_INTERVAL = 10

internal fun computeHandshakeBackoffMs(consecutiveRefusals: Int): Long =
  when {
    consecutiveRefusals <= 1 -> RETRY_DELAY_MS
    consecutiveRefusals == 2 -> 5_000L
    consecutiveRefusals == 3 -> 10_000L
    else -> MAX_RETRY_BACKOFF_MS
  }

/**
 * Watches USB connectivity via a dynamic `USB_STATE` receiver plus sticky/dynamic
 * `ACTION_BATTERY_CHANGED` (`EXTRA_PLUGGED == USB`) fallback, and runs the TCP pairing handshake
 * to `127.0.0.1:9000` (forwarded to the laptop via `adb -d reverse tcp:9000 tcp:9000`).
 */
@Singleton
class UsbHandshakeManager
@Inject
constructor(
  @ApplicationContext private val context: Context,
  private val sessionManager: ServerSessionManager,
  private val healthMonitor: DeviceHealthMonitor,
) {
  private val json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
  }

  private var scope: CoroutineScope? = null
  private var handshakeJob: Job? = null
  private var registered = false

  @Volatile private var lastUsbStateConnected: Boolean? = null
  @Volatile private var lastBatteryUsbPlugged: Boolean = false
  @Volatile private var activeSocket: Socket? = null
  private val consecutiveRefusals = AtomicInteger(0)
  private val wakeSignal = Channel<Unit>(Channel.CONFLATED)

  private val usbAndBatteryReceiver =
    object : BroadcastReceiver() {
      override fun onReceive(ctx: Context?, intent: Intent?) {
        if (intent == null) return
        when (intent.action) {
          ACTION_USB_STATE -> {
            val connected = intent.getBooleanExtra(USB_EXTRA_CONNECTED, false)
            Log.d(TAG, "USB_STATE received: connected=$connected")
            lastUsbStateConnected = connected
            if (connected) {
              resetBackoffAndWake()
            }
            applyUsbConnectionState(connected)
          }
          Intent.ACTION_BATTERY_CHANGED -> {
            val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
            val isUsb = (plugged and BatteryManager.BATTERY_PLUGGED_USB) != 0
            val wasUsb = lastBatteryUsbPlugged
            lastBatteryUsbPlugged = isUsb
            if (isUsb && !sessionManager.isUsbConnected) {
              Log.d(TAG, "ACTION_BATTERY_CHANGED fallback detected USB plugged")
              applyUsbConnectionState(true)
            } else if (!isUsb && wasUsb && lastUsbStateConnected != true) {
              Log.d(TAG, "ACTION_BATTERY_CHANGED fallback detected USB unplugged")
              applyUsbConnectionState(false)
            }
          }
        }
      }
    }

  fun start() {
    if (registered) return
    val newScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    scope = newScope

    val filter =
      IntentFilter().apply {
        addAction(ACTION_USB_STATE)
        addAction(Intent.ACTION_BATTERY_CHANGED)
      }
    ContextCompat.registerReceiver(
      context,
      usbAndBatteryReceiver,
      filter,
      ContextCompat.RECEIVER_EXPORTED,
    )
    registered = true

    // Observe pairing state so clearSession() or retries resume the loop automatically over USB.
    newScope.launch {
      sessionManager.pairingState.collect { state ->
        if (registered && state is PairingState.RequestingPairing && sessionManager.isUsbConnected) {
          ensureHandshakeLoopRunning()
        }
      }
    }

    // Wake immediately from any backoff delay when /api/pair/reconnect or UI Re-pair clears the session.
    newScope.launch {
      sessionManager.reconnectRequests.collect {
        if (registered && sessionManager.isUsbConnected && !sessionManager.isPaired) {
          resetBackoffAndWake()
          ensureHandshakeLoopRunning()
        }
      }
    }

    // Evaluate sticky ACTION_BATTERY_CHANGED immediately in case USB is already connected at launch.
    val initialBattery = healthMonitor.readBatterySnapshot()
    lastBatteryUsbPlugged = initialBattery.isUsbPlugged
    if (initialBattery.isUsbPlugged) {
      Log.i(TAG, "Initial sticky battery state indicates USB connected")
      applyUsbConnectionState(true)
    } else {
      sessionManager.onUsbDisconnected()
    }
  }

  fun stop() {
    if (sessionManager.isPaired || sessionManager.isUsbConnected) {
      sendByeBestEffort()
    }
    if (registered) {
      try {
        context.unregisterReceiver(usbAndBatteryReceiver)
      } catch (e: Exception) {
        Log.w(TAG, "Error unregistering USB receiver: ${e.message}")
      }
      registered = false
    }
    closeActiveSocket()
    consecutiveRefusals.set(0)
    handshakeJob?.cancel()
    handshakeJob = null
    scope?.cancel()
    scope = null
    sessionManager.onUsbDisconnected()
  }

  private fun applyUsbConnectionState(connected: Boolean) {
    if (connected) {
      val wasConnected = sessionManager.isUsbConnected
      sessionManager.onUsbConnected()
      if (!wasConnected) {
        val code = sessionManager.getOrCreatePairingCode()
        Log.i(TAG, "USB connected. Pairing code: $code")
      }
      ensureHandshakeLoopRunning()
    } else {
      if (sessionManager.isUsbConnected || sessionManager.isPaired) {
        Log.i(TAG, "USB disconnected. Discarding in-memory session token.")
      }
      handshakeJob?.cancel()
      handshakeJob = null
      consecutiveRefusals.set(0)
      closeActiveSocket()
      sessionManager.onUsbDisconnected()
    }
  }

  private fun resetBackoffAndWake() {
    consecutiveRefusals.set(0)
    wakeSignal.trySend(Unit)
  }

  @Synchronized
  private fun ensureHandshakeLoopRunning() {
    val activeScope = scope ?: return
    if (sessionManager.isPaired) return
    if (handshakeJob?.isActive == true) return

    handshakeJob =
      activeScope.launch {
        while (isActive && sessionManager.isUsbConnected && !sessionManager.isPaired) {
          while (wakeSignal.tryReceive().isSuccess) {}
          val retryDelayMs = performSingleHandshakeAttempt()
          if (!isActive || !sessionManager.isUsbConnected || sessionManager.isPaired) {
            break
          }
          withTimeoutOrNull(retryDelayMs) {
            wakeSignal.receive()
          }
        }
      }
  }

  private fun performSingleHandshakeAttempt(): Long {
    val pairingCode = sessionManager.getOrCreatePairingCode()
    val memory = healthMonitor.readMemorySnapshot()
    val battery = healthMonitor.readBatterySnapshot()
    val thermal = healthMonitor.readThermalSnapshot()

    val request =
      ConnectionRequest(
        deviceId = healthMonitor.getDeviceId(),
        deviceName = healthMonitor.getDeviceDisplayName(),
        model = Build.MODEL.orEmpty(),
        manufacturer = Build.MANUFACTURER.orEmpty(),
        androidVersion = Build.VERSION.RELEASE.orEmpty(),
        sdkInt = Build.VERSION.SDK_INT,
        appVersion = BuildConfig.VERSION_NAME,
        pairingCode = pairingCode,
        freeRamMb = memory.availMemMb,
        totalRamMb = memory.totalMemMb,
        batteryPercent = battery.percent,
        batteryTempC = battery.tempCelsius,
        thermalStatus = thermal.statusLabel,
      )

    var socket: Socket? = null
    return try {
      socket = Socket()
      activeSocket = socket
      socket.connect(InetSocketAddress(HANDSHAKE_HOST, HANDSHAKE_PORT), CONNECT_TIMEOUT_MS)
      socket.soTimeout = READ_TIMEOUT_MS

      val writer = OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8)
      val payload = json.encodeToString(request)
      writer.write(payload)
      writer.write("\n")
      writer.flush()

      val inBackoff = consecutiveRefusals.get() > 0
      if (!inBackoff) {
        Log.i(TAG, "Sent ConnectionRequest to $HANDSHAKE_HOST:$HANDSHAKE_PORT (code=$pairingCode)")
        sessionManager.onPairingAttemptStatus("Waiting for laptop approval (code: $pairingCode)")
      }

      val reader = BufferedReader(InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))
      val responseLine = reader.readLine()
      if (responseLine.isNullOrBlank()) {
        recordListenerUnavailable(reason = "closed handshake socket without response")
      } else {
        consecutiveRefusals.set(0)
        handleHandshakeResponse(responseLine)
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: ConnectException) {
      recordListenerUnavailable(reason = "refused connection")
    } catch (e: SocketTimeoutException) {
      consecutiveRefusals.set(0)
      Log.d(TAG, "Handshake response timed out; retrying in ${RETRY_DELAY_MS}ms")
      sessionManager.onPairingAttemptStatus(
        "Desktop approval timed out; retrying handshake...",
        isError = true,
      )
      RETRY_DELAY_MS
    } catch (e: Exception) {
      consecutiveRefusals.set(0)
      Log.w(TAG, "Handshake error (${e.javaClass.simpleName}: ${e.message}); retrying")
      sessionManager.onPairingAttemptStatus(
        "USB handshake error (${e.message ?: e.javaClass.simpleName}); retrying...",
        isError = true,
      )
      RETRY_DELAY_MS
    } finally {
      if (activeSocket === socket) {
        activeSocket = null
      }
      try {
        socket?.close()
      } catch (_: Exception) {}
    }
  }

  private fun recordListenerUnavailable(reason: String): Long {
    val refusals = consecutiveRefusals.incrementAndGet()
    val backoffMs = computeHandshakeBackoffMs(refusals)
    val previousBackoffMs = if (refusals <= 1) 0L else computeHandshakeBackoffMs(refusals - 1)
    if (refusals == 1) {
      Log.d(
        TAG,
        "Handshake port $HANDSHAKE_PORT $reason; retrying in ${backoffMs}ms (backoff active)",
      )
    } else if (backoffMs > previousBackoffMs) {
      Log.d(
        TAG,
        "Handshake listener still unavailable on port $HANDSHAKE_PORT; backoff increased to ${backoffMs}ms",
      )
    } else if (refusals % REFUSAL_SUMMARY_INTERVAL == 0) {
      Log.d(
        TAG,
        "Handshake listener still unavailable on port $HANDSHAKE_PORT ($refusals attempts); retrying every ${backoffMs}ms",
      )
    }
    sessionManager.onPairingAttemptStatus("Waiting for desktop listener on port $HANDSHAKE_PORT")
    return backoffMs
  }

  private fun handleHandshakeResponse(responseLine: String): Long {
    return try {
      val response = json.decodeFromString<ConnectionResponse>(responseLine)
      val token = response.token?.trim()
      if (response.allowed && !token.isNullOrEmpty()) {
        sessionManager.onPairingAllowed(token)
        Log.i(TAG, "Pairing ALLOWED by laptop. Bearer auth enabled.")
        0L
      } else {
        sessionManager.onPairingDenied()
        Log.w(TAG, "Pairing DENIED by laptop (${response.message ?: "denied"}). Token discarded.")
        DENY_COOLDOWN_MS
      }
    } catch (e: Exception) {
      Log.w(TAG, "Invalid handshake response JSON: ${e.message}")
      sessionManager.onPairingAttemptStatus(
        "Invalid handshake response from desktop; retrying...",
        isError = true,
      )
      RETRY_DELAY_MS
    }
  }

  private fun sendByeBestEffort(reason: String = "server_stopped") {
    val payload =
      json.encodeToString(
        HandshakeBye(
          deviceId = healthMonitor.getDeviceId(),
          reason = reason,
        )
      )
    val byeThread =
      Thread(
        {
          try {
            Socket().use { socket ->
              socket.connect(
                InetSocketAddress(HANDSHAKE_HOST, HANDSHAKE_PORT),
                BYE_CONNECT_TIMEOUT_MS,
              )
              socket.soTimeout = BYE_CONNECT_TIMEOUT_MS
              val writer = OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8)
              writer.write(payload)
              writer.write("\n")
              writer.flush()
            }
          } catch (_: Exception) {
            // Best-effort only: desktop also detects ServerService stop via /api/status health probe.
          }
        },
        "ag-handshake-bye",
      )
    byeThread.isDaemon = true
    byeThread.start()
    // Offload loopback socket I/O to avoid NetworkOnMainThreadException while bounding teardown delay.
    try {
      byeThread.join(150)
    } catch (_: InterruptedException) {}
  }

  private fun closeActiveSocket() {
    val socket = activeSocket ?: return
    activeSocket = null
    try {
      socket.close()
    } catch (_: Exception) {}
  }
}
