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

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

sealed interface PairingState {
  data object WaitingForUsb : PairingState

  data class RequestingPairing(val pairingCode: String, val lastError: String? = null) :
    PairingState

  data class Paired(val pairingCode: String) : PairingState
}

enum class DesktopConnectionPhase {
  STOPPED,
  STARTING,
  WAITING_FOR_DESKTOP,
  CONNECTED,
  ERROR,
}

data class DesktopConnectionStatus(
  val phase: DesktopConnectionPhase = DesktopConnectionPhase.STOPPED,
  val pairingCode: String? = null,
  val statusDetail: String? = null,
  val errorMessage: String? = null,
)

private enum class ServiceLifecycle {
  STOPPED,
  STARTING,
  RUNNING,
  ERROR,
}

/**
 * Holds the USB pairing state and session bearer token strictly in memory.
 *
 * The token is never persisted to disk and is immediately discarded on deny or USB disconnect.
 */
@Singleton
class ServerSessionManager @Inject constructor() {
  private val secureRandom = SecureRandom()
  private val sessionTokenRef = AtomicReference<String?>(null)
  private val currentPairingCodeRef = AtomicReference<String?>(null)
  private val stateLock = Any()

  @Volatile private var serviceLifecycle: ServiceLifecycle = ServiceLifecycle.STOPPED
  @Volatile private var startupErrorMessage: String? = null
  @Volatile private var handshakeErrorMessage: String? = null
  @Volatile private var lastReconnectRequestAtMs: Long = 0L

  private val _pairingState = MutableStateFlow<PairingState>(PairingState.WaitingForUsb)
  val pairingState: StateFlow<PairingState> = _pairingState.asStateFlow()

  private val _connectionStatus =
    MutableStateFlow(
      DesktopConnectionStatus(
        phase = DesktopConnectionPhase.STOPPED,
        statusDetail = "Desktop connection service is stopped.",
      )
    )
  val connectionStatus: StateFlow<DesktopConnectionStatus> = _connectionStatus.asStateFlow()

  private val _reconnectRequests = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
  val reconnectRequests: SharedFlow<Unit> = _reconnectRequests.asSharedFlow()

  @Volatile
  var isUsbConnected: Boolean = false
    private set

  val isPaired: Boolean
    get() = !sessionTokenRef.get().isNullOrBlank()

  fun markServiceStarting(): Boolean {
    synchronized(stateLock) {
      if (
        serviceLifecycle == ServiceLifecycle.STARTING ||
          serviceLifecycle == ServiceLifecycle.RUNNING
      ) {
        return false
      }
      serviceLifecycle = ServiceLifecycle.STARTING
      startupErrorMessage = null
      handshakeErrorMessage = null
      publishConnectionStatusLocked()
      return true
    }
  }

  fun markServiceRunning() {
    synchronized(stateLock) {
      serviceLifecycle = ServiceLifecycle.RUNNING
      startupErrorMessage = null
      publishConnectionStatusLocked()
    }
  }

  fun markServiceStartFailed(message: String) {
    synchronized(stateLock) {
      serviceLifecycle = ServiceLifecycle.ERROR
      startupErrorMessage = message.ifBlank { "Failed to start desktop connection service." }
      publishConnectionStatusLocked()
    }
  }

  fun markServiceStopped() {
    synchronized(stateLock) {
      clearUsbStateLocked()
      if (serviceLifecycle != ServiceLifecycle.ERROR) {
        serviceLifecycle = ServiceLifecycle.STOPPED
        startupErrorMessage = null
      }
      publishConnectionStatusLocked()
    }
  }

  fun getOrCreatePairingCode(): String {
    val existing = currentPairingCodeRef.get()
    if (!existing.isNullOrBlank()) {
      return existing
    }
    val code = "%06d".format(secureRandom.nextInt(1_000_000))
    currentPairingCodeRef.set(code)
    return code
  }

  fun regeneratePairingCode(): String {
    val code = "%06d".format(secureRandom.nextInt(1_000_000))
    currentPairingCodeRef.set(code)
    return code
  }

  fun onUsbConnected(lastError: String? = null) {
    synchronized(stateLock) {
      isUsbConnected = true
      if (!isPaired) {
        val code = getOrCreatePairingCode()
        _pairingState.value = PairingState.RequestingPairing(pairingCode = code, lastError = lastError)
      }
      publishConnectionStatusLocked()
    }
  }

  fun onPairingAttemptStatus(lastError: String?, isError: Boolean = false) {
    synchronized(stateLock) {
      if (!isUsbConnected || isPaired) return
      val code = getOrCreatePairingCode()
      handshakeErrorMessage = if (isError && !lastError.isNullOrBlank()) lastError else null
      _pairingState.value = PairingState.RequestingPairing(pairingCode = code, lastError = lastError)
      publishConnectionStatusLocked()
    }
  }

  fun onPairingAllowed(token: String) {
    val trimmed = token.trim()
    require(trimmed.isNotEmpty()) { "Session token cannot be blank" }
    synchronized(stateLock) {
      sessionTokenRef.set(trimmed)
      handshakeErrorMessage = null
      val code = currentPairingCodeRef.get().orEmpty()
      _pairingState.value = PairingState.Paired(pairingCode = code)
      publishConnectionStatusLocked()
    }
  }

  fun onPairingDenied() {
    synchronized(stateLock) {
      sessionTokenRef.set(null)
      val nextCode = regeneratePairingCode()
      handshakeErrorMessage =
        if (isUsbConnected) {
          "Connection denied by desktop (retrying with new code $nextCode)."
        } else {
          null
        }
      _pairingState.value =
        if (isUsbConnected) {
          PairingState.RequestingPairing(
            pairingCode = nextCode,
            lastError = "Connection denied by laptop",
          )
        } else {
          PairingState.WaitingForUsb
        }
      publishConnectionStatusLocked()
    }
  }

  fun onUsbDisconnected() {
    synchronized(stateLock) {
      clearUsbStateLocked()
      publishConnectionStatusLocked()
    }
  }

  private fun clearUsbStateLocked() {
    isUsbConnected = false
    sessionTokenRef.set(null)
    currentPairingCodeRef.set(null)
    handshakeErrorMessage = null
    _pairingState.value = PairingState.WaitingForUsb
  }

  fun clearSession() {
    synchronized(stateLock) {
      sessionTokenRef.set(null)
      handshakeErrorMessage = null
      if (isUsbConnected) {
        val code = regeneratePairingCode()
        _pairingState.value = PairingState.RequestingPairing(pairingCode = code)
        _reconnectRequests.tryEmit(Unit)
      } else {
        currentPairingCodeRef.set(null)
        _pairingState.value = PairingState.WaitingForUsb
      }
      publishConnectionStatusLocked()
    }
  }

  /**
   * Pre-auth `/api/pair/reconnect` pokes are allowed ONLY when no paired desktop session exists;
   * while paired, callers must present the active bearer token.
   */
  fun canAcceptReconnectRequest(authorizationHeader: String?): Boolean =
    !isPaired || validateAuthorizationHeader(authorizationHeader)

  /**
   * Requests a fresh outbound pairing handshake on `127.0.0.1:9000` (e.g. after desktop restart)
   * without granting any access or returning tokens/device data over HTTP.
   */
  fun requestHandshakeReconnect(nowMs: Long = System.currentTimeMillis()): Boolean {
    synchronized(stateLock) {
      if (serviceLifecycle != ServiceLifecycle.RUNNING || !isUsbConnected) {
        return false
      }
      if (nowMs - lastReconnectRequestAtMs < 2_000L) {
        return false
      }
      lastReconnectRequestAtMs = nowMs
      clearSession()
      return true
    }
  }

  private fun publishConnectionStatusLocked() {
    _connectionStatus.value =
      when (serviceLifecycle) {
        ServiceLifecycle.STOPPED ->
          DesktopConnectionStatus(
            phase = DesktopConnectionPhase.STOPPED,
            statusDetail = "Desktop connection service is stopped.",
          )
        ServiceLifecycle.STARTING ->
          DesktopConnectionStatus(
            phase = DesktopConnectionPhase.STARTING,
            statusDetail = "Starting local server and USB handshake...",
          )
        ServiceLifecycle.ERROR ->
          DesktopConnectionStatus(
            phase = DesktopConnectionPhase.ERROR,
            errorMessage = startupErrorMessage ?: "Failed to start desktop connection service.",
          )
        ServiceLifecycle.RUNNING -> {
          when (val state = _pairingState.value) {
            is PairingState.Paired ->
              DesktopConnectionStatus(
                phase = DesktopConnectionPhase.CONNECTED,
                pairingCode = state.pairingCode.takeIf { it.isNotBlank() },
                statusDetail = "Paired and connected over USB (127.0.0.1:8080).",
              )
            is PairingState.RequestingPairing -> {
              val handshakeErr = handshakeErrorMessage
              if (!handshakeErr.isNullOrBlank()) {
                DesktopConnectionStatus(
                  phase = DesktopConnectionPhase.ERROR,
                  pairingCode = state.pairingCode,
                  statusDetail = state.lastError,
                  errorMessage = handshakeErr,
                )
              } else {
                DesktopConnectionStatus(
                  phase = DesktopConnectionPhase.WAITING_FOR_DESKTOP,
                  pairingCode = state.pairingCode,
                  statusDetail =
                    state.lastError
                      ?: "USB connected. Waiting for desktop app (code: ${state.pairingCode}).",
                )
              }
            }
            PairingState.WaitingForUsb -> {
              val handshakeErr = handshakeErrorMessage
              if (!handshakeErr.isNullOrBlank()) {
                DesktopConnectionStatus(
                  phase = DesktopConnectionPhase.ERROR,
                  errorMessage = handshakeErr,
                )
              } else {
                DesktopConnectionStatus(
                  phase = DesktopConnectionPhase.WAITING_FOR_DESKTOP,
                  statusDetail = "Service running. Connect phone to desktop via USB.",
                )
              }
            }
          }
        }
      }
  }

  fun validateAuthorizationHeader(headerValue: String?): Boolean {
    val expected = sessionTokenRef.get() ?: return false
    if (headerValue.isNullOrBlank()) return false
    if (!headerValue.startsWith("Bearer ", ignoreCase = false)) return false
    val provided = headerValue.removePrefix("Bearer ").trim()
    if (provided.isEmpty()) return false
    return MessageDigest.isEqual(
      expected.toByteArray(StandardCharsets.UTF_8),
      provided.toByteArray(StandardCharsets.UTF_8),
    )
  }
}
