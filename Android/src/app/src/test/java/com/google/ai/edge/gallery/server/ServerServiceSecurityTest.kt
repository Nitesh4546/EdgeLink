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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerServiceSecurityTest {
  @Test
  fun timeoutRequestsStopAndTeardownClearsPairingForManualRestart() {
    val sessions = ServerSessionManager()
    sessions.markServiceRunning()
    sessions.onUsbConnected()
    sessions.onPairingAllowed("active-token")
    var stopCalls = 0

    stopTimedOutServer(sessions) { stopCalls += 1 }
    assertEquals(1, stopCalls)
    sessions.markServiceStopped()
    assertFalse(sessions.validateAuthorizationHeader("Bearer active-token"))
    assertEquals(PairingState.WaitingForUsb, sessions.pairingState.value)
    assertEquals(DesktopConnectionPhase.ERROR, sessions.connectionStatus.value.phase)
    assertTrue(sessions.connectionStatus.value.errorMessage.orEmpty().contains("Start Desktop Connection"))
    assertTrue(sessions.markServiceStarting())
    assertEquals(DesktopConnectionPhase.STARTING, sessions.connectionStatus.value.phase)
  }

  @Test
  fun validatesAllowedServerServiceIntentActions() {
    assertTrue(isAllowedServerServiceAction(null))
    assertTrue(isAllowedServerServiceAction(ServerService.ACTION_START))
    assertTrue(isAllowedServerServiceAction("com.google.ai.edge.gallery.server.START"))
    assertFalse(isAllowedServerServiceAction(""))
    assertFalse(isAllowedServerServiceAction("com.example.UNEXPECTED_ACTION"))
  }

  @Test
  fun formatsRequestingPairingNotificationWithoutRepeatingCode() {
    val (title, body) =
      formatNotificationContent(
        PairingState.RequestingPairing(
          pairingCode = "139833",
          lastError = "Waiting for laptop approval (code: 139833)",
        )
      )
    assertEquals("Pairing Request • Code 139833", title)
    assertEquals("Waiting for laptop approval", body)

    val (_, fallbackBody) =
      formatNotificationContent(
        PairingState.RequestingPairing(pairingCode = "139833", lastError = null)
      )
    assertEquals("Waiting for desktop connection", fallbackBody)
  }
}
