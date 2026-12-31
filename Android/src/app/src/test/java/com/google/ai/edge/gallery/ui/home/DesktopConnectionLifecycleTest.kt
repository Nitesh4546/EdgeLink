package com.google.ai.edge.gallery.ui.home

import android.content.ContextWrapper
import com.google.ai.edge.gallery.server.DesktopConnectionPhase
import com.google.ai.edge.gallery.server.ServerBootStarter
import com.google.ai.edge.gallery.server.ServerSessionManager
import com.google.ai.edge.gallery.server.computeHandshakeBackoffMs
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopConnectionLifecycleTest {

  private fun newFakeContext() = object : ContextWrapper(null) {}

  @Test
  fun lifecycleTransitionsFromStoppedThroughWaitingToConnectedAndReconnects(): Unit = runBlocking {
    val sessionManager = ServerSessionManager()
    var startCalls = 0
    var stopCalls = 0

    val vm =
      DesktopConnectionViewModel(newFakeContext(), sessionManager).apply {
        watchdogScopeOverride = this@runBlocking
        startTimeoutMs = 200L
        hasNotificationPermissionFn = { true }
        startForegroundServiceFn = { startCalls += 1 }
        stopServiceFn = {
          stopCalls += 1
          sessionManager.onUsbDisconnected()
          sessionManager.markServiceStopped()
          true
        }
      }

    // Initially stopped.
    assertEquals(DesktopConnectionPhase.STOPPED, vm.connectionStatus.value.phase)

    // Starting transitions to STARTING (not CONNECTED) and ignores repeated taps.
    vm.startDesktopConnection()
    vm.startDesktopConnection()
    assertEquals(1, startCalls)
    assertEquals(DesktopConnectionPhase.STARTING, vm.connectionStatus.value.phase)

    // Once ServerService initializes, state is WAITING_FOR_DESKTOP while unpaired.
    sessionManager.markServiceRunning()
    assertEquals(DesktopConnectionPhase.WAITING_FOR_DESKTOP, vm.connectionStatus.value.phase)

    // Duplicate start tap while active is ignored.
    vm.startDesktopConnection()
    assertEquals(1, startCalls)

    // USB connected + handshake approved transitions to CONNECTED.
    sessionManager.onUsbConnected()
    assertEquals(DesktopConnectionPhase.WAITING_FOR_DESKTOP, vm.connectionStatus.value.phase)
    assertNotNull(vm.connectionStatus.value.pairingCode)

    sessionManager.onPairingAllowed("session-tok-1")
    assertEquals(DesktopConnectionPhase.CONNECTED, vm.connectionStatus.value.phase)
    assertTrue(sessionManager.validateAuthorizationHeader("Bearer session-tok-1"))

    // Stop -> STOPPED -> restart -> reconnect with fresh token.
    vm.stopDesktopConnection()
    assertEquals(1, stopCalls)
    assertEquals(DesktopConnectionPhase.STOPPED, vm.connectionStatus.value.phase)
    assertFalse(sessionManager.validateAuthorizationHeader("Bearer session-tok-1"))

    vm.startDesktopConnection()
    assertEquals(2, startCalls)
    assertEquals(DesktopConnectionPhase.STARTING, vm.connectionStatus.value.phase)
    sessionManager.markServiceRunning()
    sessionManager.onUsbConnected()
    assertEquals(DesktopConnectionPhase.WAITING_FOR_DESKTOP, vm.connectionStatus.value.phase)
    sessionManager.onPairingAllowed("session-tok-2")
    assertEquals(DesktopConnectionPhase.CONNECTED, vm.connectionStatus.value.phase)
  }

  @Test
  fun notificationPermissionDeniedShowsErrorAndGrantStartsService(): Unit = runBlocking {
    val sessionManager = ServerSessionManager()
    var startCalls = 0
    var permissionGranted = false

    val vm =
      DesktopConnectionViewModel(newFakeContext(), sessionManager).apply {
        watchdogScopeOverride = this@runBlocking
        startTimeoutMs = 150L
        hasNotificationPermissionFn = { permissionGranted }
        startForegroundServiceFn = { startCalls += 1 }
      }

    assertTrue(vm.needsNotificationPermission())
    vm.onNotificationPermissionResult(false)
    assertEquals(0, startCalls)
    assertEquals(DesktopConnectionPhase.ERROR, vm.connectionStatus.value.phase)
    assertTrue(
      vm.connectionStatus.value.errorMessage.orEmpty().contains("Notification permission")
    )

    // Granting permission immediately starts the service.
    permissionGranted = true
    assertFalse(vm.needsNotificationPermission())
    vm.onNotificationPermissionResult(true)
    assertEquals(1, startCalls)
    assertEquals(DesktopConnectionPhase.STARTING, vm.connectionStatus.value.phase)
    sessionManager.markServiceRunning()
    assertEquals(DesktopConnectionPhase.WAITING_FOR_DESKTOP, vm.connectionStatus.value.phase)
  }

  @Test
  fun serviceStartupExceptionWatchdogTimeoutAndHandshakeErrorAreSurfaced(): Unit = runBlocking {
    val sessionManager = ServerSessionManager()
    var throwOnStart = true
    var startCalls = 0

    val vm =
      DesktopConnectionViewModel(newFakeContext(), sessionManager).apply {
        watchdogScopeOverride = this@runBlocking
        startTimeoutMs = 40L
        hasNotificationPermissionFn = { true }
        startForegroundServiceFn = {
          startCalls += 1
          if (throwOnStart) {
            throw IllegalStateException("Foreground service restricted")
          }
        }
      }

    // Direct exception from startForegroundService.
    vm.startDesktopConnection()
    assertEquals(1, startCalls)
    assertEquals(DesktopConnectionPhase.ERROR, vm.connectionStatus.value.phase)
    assertTrue(
      vm.connectionStatus.value.errorMessage.orEmpty().contains("Foreground service restricted")
    )

    // Watchdog timeout if ServerService never reaches RUNNING.
    throwOnStart = false
    vm.startDesktopConnection()
    assertEquals(2, startCalls)
    assertEquals(DesktopConnectionPhase.STARTING, vm.connectionStatus.value.phase)
    delay(90L)
    assertEquals(DesktopConnectionPhase.ERROR, vm.connectionStatus.value.phase)
    assertTrue(
      vm.connectionStatus.value.errorMessage.orEmpty().contains("did not finish starting")
    )

    // Handshake error (e.g. denied or timeout) surfaces as ERROR and clears when approved.
    vm.startDesktopConnection()
    sessionManager.markServiceRunning()
    sessionManager.onUsbConnected()
    sessionManager.onPairingDenied()
    assertEquals(DesktopConnectionPhase.ERROR, vm.connectionStatus.value.phase)
    assertTrue(vm.connectionStatus.value.errorMessage.orEmpty().contains("denied"))

    sessionManager.onPairingAllowed("fresh-token")
    assertEquals(DesktopConnectionPhase.CONNECTED, vm.connectionStatus.value.phase)
    assertNull(vm.connectionStatus.value.errorMessage)

    // Re-pair clears session token, moves back to WAITING_FOR_DESKTOP, and pairs cleanly again.
    vm.reconnectDesktopConnection()
    assertEquals(DesktopConnectionPhase.WAITING_FOR_DESKTOP, vm.connectionStatus.value.phase)
    assertFalse(sessionManager.validateAuthorizationHeader("Bearer fresh-token"))
    sessionManager.onPairingAllowed("re-paired-token")
    assertEquals(DesktopConnectionPhase.CONNECTED, vm.connectionStatus.value.phase)
    assertTrue(sessionManager.validateAuthorizationHeader("Bearer re-paired-token"))
  }

  @Test
  fun bootStarterRespectsPreferencePermissionAndFgsExceptions() {
    val sessionManager = ServerSessionManager()
    var bootStarts = 0

    // Disabled preference -> no-op.
    ServerBootStarter.handleBootCompleted(
      autoStartEnabled = false,
      hasNotificationPermission = true,
      sessionManager = sessionManager,
      sdkInt = 34,
      startForegroundService = { bootStarts += 1 },
    )
    assertEquals(0, bootStarts)
    assertEquals(DesktopConnectionPhase.STOPPED, sessionManager.connectionStatus.value.phase)

    // Enabled without notification permission -> surfaces actionable error, does not start.
    ServerBootStarter.handleBootCompleted(
      autoStartEnabled = true,
      hasNotificationPermission = false,
      sessionManager = sessionManager,
      sdkInt = 34,
      startForegroundService = { bootStarts += 1 },
    )
    assertEquals(0, bootStarts)
    assertEquals(DesktopConnectionPhase.ERROR, sessionManager.connectionStatus.value.phase)
    assertTrue(
      sessionManager.connectionStatus.value.errorMessage.orEmpty().contains("notification permission")
    )

    // An otherwise supported launch can still be blocked by Android.
    ServerBootStarter.handleBootCompleted(
      autoStartEnabled = true,
      hasNotificationPermission = true,
      sessionManager = sessionManager,
      sdkInt = 34,
      startForegroundService = { throw IllegalStateException("Background FGS blocked") },
    )
    assertEquals(DesktopConnectionPhase.ERROR, sessionManager.connectionStatus.value.phase)
    assertTrue(
      sessionManager.connectionStatus.value.errorMessage.orEmpty().contains("Background FGS blocked")
    )

    // Enabled and allowed -> starts once cleanly and prevents duplicate boot starts.
    ServerBootStarter.handleBootCompleted(
      autoStartEnabled = true,
      hasNotificationPermission = true,
      sessionManager = sessionManager,
      sdkInt = 34,
      startForegroundService = { bootStarts += 1 },
    )
    ServerBootStarter.handleBootCompleted(
      autoStartEnabled = true,
      hasNotificationPermission = true,
      sessionManager = sessionManager,
      sdkInt = 34,
      startForegroundService = { bootStarts += 1 },
    )
    assertEquals(1, bootStarts)
    assertEquals(DesktopConnectionPhase.STARTING, sessionManager.connectionStatus.value.phase)

    // Unpaired allows pre-auth reconnect poke; paired requires valid bearer token
    sessionManager.markServiceRunning()
    sessionManager.onUsbConnected()
    assertTrue(sessionManager.canAcceptReconnectRequest(null))
    sessionManager.onPairingAllowed("old-desk-token")
    assertFalse(sessionManager.canAcceptReconnectRequest(null))
    assertFalse(sessionManager.canAcceptReconnectRequest("Bearer wrong-token"))
    assertTrue(sessionManager.canAcceptReconnectRequest("Bearer old-desk-token"))

    assertTrue(sessionManager.requestHandshakeReconnect(nowMs = 10_000L))
    assertEquals(DesktopConnectionPhase.WAITING_FOR_DESKTOP, sessionManager.connectionStatus.value.phase)
    assertFalse(sessionManager.validateAuthorizationHeader("Bearer old-desk-token"))
    assertFalse(sessionManager.requestHandshakeReconnect(nowMs = 10_500L))
  }

  @Test
  fun android15AndLaterSkipBootStartAndAllowManualStart(): Unit = runBlocking {
    for (sdkInt in listOf(35, 37)) {
      val sessionManager = ServerSessionManager()
      ServerBootStarter.handleBootCompleted(
        autoStartEnabled = true,
        hasNotificationPermission = true,
        sessionManager = sessionManager,
        sdkInt = sdkInt,
        startForegroundService = { error("Android $sdkInt should not attempt a boot start") },
      )
      assertEquals(DesktopConnectionPhase.STOPPED, sessionManager.connectionStatus.value.phase)

      var manualStarts = 0
      val vm = DesktopConnectionViewModel(newFakeContext(), sessionManager).apply {
        watchdogScopeOverride = this@runBlocking
        startTimeoutMs = 50L
        hasNotificationPermissionFn = { true }
        startForegroundServiceFn = { manualStarts += 1 }
      }
      vm.startDesktopConnection()
      assertEquals(1, manualStarts)
      assertEquals(DesktopConnectionPhase.STARTING, vm.connectionStatus.value.phase)
      sessionManager.markServiceRunning()
      assertEquals(DesktopConnectionPhase.WAITING_FOR_DESKTOP, vm.connectionStatus.value.phase)
    }
  }

  @Test
  fun usbHandshakeBackoffScheduleAndReconnectSignal(): Unit = runBlocking {
    assertEquals(3_000L, computeHandshakeBackoffMs(0))
    assertEquals(3_000L, computeHandshakeBackoffMs(1))
    assertEquals(5_000L, computeHandshakeBackoffMs(2))
    assertEquals(10_000L, computeHandshakeBackoffMs(3))
    assertEquals(30_000L, computeHandshakeBackoffMs(4))
    assertEquals(30_000L, computeHandshakeBackoffMs(25))

    val sessionManager = ServerSessionManager()
    sessionManager.markServiceRunning()
    sessionManager.onUsbConnected()
    val reconnectDeferred = async {
      withTimeout(1_000L) {
        sessionManager.reconnectRequests.first()
      }
    }
    delay(20L)
    assertTrue(sessionManager.requestHandshakeReconnect(nowMs = 20_000L))
    reconnectDeferred.await()
  }
}
