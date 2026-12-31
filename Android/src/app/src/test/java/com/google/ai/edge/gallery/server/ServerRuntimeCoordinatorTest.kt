package com.google.ai.edge.gallery.server

import android.os.PowerManager
import com.google.ai.edge.gallery.agent.AgentEvent
import com.google.ai.edge.gallery.agent.AgentRequest
import com.google.ai.edge.gallery.data.BuiltInTaskId
import com.google.ai.edge.gallery.data.ConfigKeys
import com.google.ai.edge.gallery.data.Model
import com.google.ai.edge.gallery.data.ModelDownloadInfo
import com.google.ai.edge.gallery.data.ModelDownloadStatusType
import com.google.ai.edge.gallery.data.Task
import com.google.ai.edge.gallery.data.markInitialized
import com.google.ai.edge.gallery.data.resetInitialization
import com.google.ai.edge.litertlm.Message
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerRuntimeCoordinatorTest {

  private fun sampleModel(name: String, sizeMb: Long = 500L): Model =
    Model(
      name = name,
      modelId = "litert-community/$name",
      downloadInfo =
        ModelDownloadInfo(
          sizeInBytes = sizeMb * 1024L * 1024L,
          downloadFileName = "$name.litertlm",
        ),
    )

  private class FakeAdapter(
    private val models: Map<String, CatalogModelEntry>,
  ) : HeadlessRuntimeAdapter {
    var preflightResult =
      LoadPreflightResult(
        canLoad = true,
        availMemMb = 3200L,
        totalMemMb = 6144L,
        estimatedRequiredMb = 1162L,
        lowMemory = false,
        thermalStatus = "NONE",
        thermalStatusCode = PowerManager.THERMAL_STATUS_NONE,
      )
    val preflightTargets = mutableListOf<String?>()
    var downloadStatus = ModelDownloadStatusDto(status = ModelDownloadStatusType.SUCCEEDED.name)
    var filePresent = true
    var initDelayMs = 0L
    var chatInitGate: CompletableDeferred<Unit>? = null
    var nextInitError: String? = null
    var throwOnInit: Throwable? = null
    var initChatCount = 0
    var initPromptLabCount = 0
    var resetChatCount = 0
    var resetPromptLabCount = 0
    var lastInitialMessages: List<Message> = emptyList()
    var failNextChatTurnError: String? = null
    val recordedChatResets = mutableListOf<List<Message>>()
    var interruptChatCount = 0
    var interruptPromptLabCount = 0
    var cleanUpCount = 0
    var loadedState: LoadedModelState? = null
    var currentBusyModel: String? = null
    var currentReplacementModel: String? = null
    var modelsProtectedDuringChatCleanup: Set<String> = emptySet()
    val recordedBusyNames = mutableListOf<String?>()
    var lastSystemPrompt: String? = null
    var lastExtraContext: Map<String, String> = emptyMap()
    var tokenDelayMs = 0L
    val streamCancelledFlag = AtomicBoolean(false)
    var hungNativeTurnGate: CompletableDeferred<Unit>? = null
    var promptLabGate: CompletableDeferred<Unit>? = null
    var lastPromptLabCancelledCb: (() -> Unit)? = null

    override suspend fun ensureCatalogLoaded() = Unit

    override fun findModel(modelKey: String): CatalogModelEntry? = models[modelKey]

    override fun getTask(taskId: String): Task? = null

    override suspend fun getDownloadStatus(model: Model): ModelDownloadStatusDto = downloadStatus

    override fun isModelFilePresent(model: Model): Boolean = filePresent

    override fun preflight(model: Model?, maxTokens: Int): LoadPreflightResult {
      preflightTargets.add(model?.name)
      return preflightResult.copy(estimateMaxTokens = maxTokens)
    }

    override fun recommendedMaxTokens(): Int = 1024

    override fun maxAllowedTokens(): Int = 2048

    override suspend fun resolveSystemPrompt(task: Task?): String = "Be helpful."

    override suspend fun initializeChat(
      model: Model,
      taskId: String,
      systemPrompt: String,
    ): String? {
      initChatCount += 1
      if (initDelayMs > 0L) delay(initDelayMs)
      chatInitGate?.await()
      throwOnInit?.let { throw it }
      if (nextInitError != null) return nextInitError
      model.markInitialized(Any())
      return null
    }

    override suspend fun initializePromptLab(
      model: Model,
      taskId: String,
      systemPrompt: String,
    ): String? {
      initPromptLabCount += 1
      if (initDelayMs > 0L) delay(initDelayMs)
      throwOnInit?.let { throw it }
      if (nextInitError != null) return nextInitError
      model.markInitialized(Any())
      return null
    }

    override suspend fun resetChatSession(
      model: Model,
      taskId: String,
      systemPrompt: String,
      initialMessages: List<Message>,
    ) {
      resetChatCount += 1
      lastSystemPrompt = systemPrompt
      lastInitialMessages = initialMessages
      recordedChatResets.add(initialMessages)
    }

    override suspend fun resetPromptLabConversation(model: Model, systemPrompt: String) {
      resetPromptLabCount += 1
      lastSystemPrompt = systemPrompt
    }

    override fun runChatTurn(
      model: Model,
      prompt: String,
      extraContext: Map<String, String>,
    ): Flow<AgentEvent> {
      lastExtraContext = extraContext
      streamCancelledFlag.set(false)
      val errMsg = failNextChatTurnError
      if (errMsg != null) {
        failNextChatTurnError = null
        return flow {
          emit(AgentEvent.LoopInitiated(AgentRequest(query = prompt)))
          emit(AgentEvent.Error(errMsg))
        }
      }
      return flow {
        emit(AgentEvent.LoopInitiated(AgentRequest(query = prompt)))
        val tokens = listOf("Hello ", "from ", "Gallery")
        for (tok in tokens) {
          if (tokenDelayMs > 0L) delay(tokenDelayMs)
          if (streamCancelledFlag.get()) {
            hungNativeTurnGate?.await()
            emit(AgentEvent.LoopCancelled)
            return@flow
          }
          emit(AgentEvent.StreamToken(token = tok, thinking = null, done = false))
        }
        hungNativeTurnGate?.await()
        emit(AgentEvent.LoopTerminated(finalResponse = tokens.joinToString("")))
      }
    }

    override fun runPromptLabTurn(
      model: Model,
      prompt: String,
      extraContext: Map<String, String>,
      onToken: (String, Boolean, String?) -> Unit,
      onCancelled: () -> Unit,
      onError: (String) -> Unit,
    ) {
      lastExtraContext = extraContext
      streamCancelledFlag.set(false)
      val gate = promptLabGate
      if (gate != null) {
        onToken("Started ", false, null)
        lastPromptLabCancelledCb = onCancelled
        gate.invokeOnCompletion {
          if (streamCancelledFlag.get()) {
            onCancelled()
          } else {
            onToken("Done", true, null)
          }
        }
      } else {
        onToken("<ctrl1>", false, null)
        onToken("One", false, "plan")
        onToken("-shot", true, null)
      }
    }

    override fun interruptChat() {
      interruptChatCount += 1
      streamCancelledFlag.set(true)
    }

    override fun interruptPromptLab(model: Model) {
      interruptPromptLabCount += 1
      streamCancelledFlag.set(true)
    }

    override suspend fun cleanUpChat(model: Model) {
      modelsProtectedDuringChatCleanup = setOfNotNull(currentBusyModel, currentReplacementModel)
      cleanUpCount += 1
      model.resetInitialization()
    }

    override suspend fun cleanUpPromptLab(model: Model) {
      cleanUpCount += 1
      model.resetInitialization()
    }

    override fun setLoadedModelState(state: LoadedModelState?) {
      loadedState = state
    }

    override fun setBusyModelName(modelName: String?, replacementModelName: String?) {
      currentBusyModel = modelName
      currentReplacementModel = replacementModelName
      recordedBusyNames.add(modelName)
    }
  }

  @Test
  fun preflight_usesRealFormulaIgnoresMinDeviceMemWarnsWithin20PercentAndRespectsReserve() {
    // Gemma3-1B-IT case: 557.3 MB file with minDeviceMemoryInGb=6 against 2902 MB availMem must pass!
    val gemmaBytes = (557.3 * 1024.0 * 1024.0).toLong()
    val gemmaPreflight =
      DeviceHealthMonitor.evaluatePreflight(
        memory = MemorySnapshot(availMemBytes = 2902L * 1024L * 1024L, totalMemBytes = 5641L * 1024L * 1024L, lowMemory = false),
        thermal = ThermalSnapshot(statusCode = PowerManager.THERMAL_STATUS_NONE, statusLabel = "NONE", headroom = 1.0f),
        modelSizeBytes = gemmaBytes,
        maxTokens = 1024,
        minDeviceMemoryInGb = 6,
        modelName = "Gemma3-1B-IT",
      )
    assertTrue(gemmaPreflight.canLoad)
    assertNull(gemmaPreflight.reason)
    // 558MB*1.3=725MB + 128MB KV(1024tok) + 300MB overhead = 1153MB (not 3072MB!)
    assertEquals(1153L, gemmaPreflight.estimatedRequiredMb)
    assertEquals(400L, gemmaPreflight.androidReserveMb)
    assertEquals(2502L, gemmaPreflight.usableAvailMb)
    assertNull(gemmaPreflight.warning)

    // Estimate within 20% of usable RAM loads WITH "low memory, expect slowness" warning:
    // 500MB*1.3 = 650MB + 128MB KV + 300MB = 1078MB; avail = 1600MB => usable = 1200MB (1078 >= 1200*0.80=960)
    val tightHeadroom =
      DeviceHealthMonitor.evaluatePreflight(
        memory = MemorySnapshot(availMemBytes = 1600L * 1024L * 1024L, totalMemBytes = 4096L * 1024L * 1024L, lowMemory = false),
        thermal = ThermalSnapshot(statusCode = PowerManager.THERMAL_STATUS_NONE, statusLabel = "NONE", headroom = null),
        modelSizeBytes = 500L * 1024L * 1024L,
        maxTokens = 1024,
        modelName = "TightModel",
      )
    assertTrue(tightHeadroom.canLoad)
    assertNotNull(tightHeadroom.warning)
    assertTrue(tightHeadroom.warning!!.contains("low memory, expect slowness"))

    val lowMem =
      DeviceHealthMonitor.evaluatePreflight(
        memory = MemorySnapshot(availMemBytes = 2500L * 1024L * 1024L, totalMemBytes = 4096L * 1024L * 1024L, lowMemory = true),
        thermal = ThermalSnapshot(statusCode = PowerManager.THERMAL_STATUS_NONE, statusLabel = "NONE", headroom = null),
        modelSizeBytes = 500L * 1024L * 1024L,
        maxTokens = 1024,
        modelName = "Compact-1B",
      )
    assertFalse(lowMem.canLoad)
    assertTrue(lowMem.reason!!.contains("low-memory"))

    // 1500MB*1.3 = 1950MB + 128MB + 300MB = 2378MB vs 900MB avail (500MB usable) -> rejected with breakdown numbers
    val oom =
      DeviceHealthMonitor.evaluatePreflight(
        memory = MemorySnapshot(availMemBytes = 900L * 1024L * 1024L, totalMemBytes = 4096L * 1024L * 1024L, lowMemory = false),
        thermal = ThermalSnapshot(statusCode = PowerManager.THERMAL_STATUS_NONE, statusLabel = "NONE", headroom = null),
        modelSizeBytes = 1500L * 1024L * 1024L,
        maxTokens = 1024,
        minDeviceMemoryInGb = 6,
        modelName = "BigModel",
      )
    assertFalse(oom.canLoad)
    assertTrue(oom.reason!!.contains("MemAvailable=900MB"))
    assertTrue(oom.reason!!.contains("400MB reserve"))
    assertTrue(oom.reason!!.contains("force=true"))

    val hot =
      DeviceHealthMonitor.evaluatePreflight(
        memory = MemorySnapshot(availMemBytes = 3000L * 1024L * 1024L, totalMemBytes = 6144L * 1024L * 1024L, lowMemory = false),
        thermal = ThermalSnapshot(statusCode = PowerManager.THERMAL_STATUS_CRITICAL, statusLabel = "CRITICAL", headroom = null),
        modelSizeBytes = 500L * 1024L * 1024L,
        maxTokens = 1024,
        modelName = "Compact-1B",
      )
    assertFalse(hot.canLoad)
    assertTrue(hot.reason!!.contains("CRITICAL"))

    val warnThermal =
      DeviceHealthMonitor.evaluatePreflight(
        memory = MemorySnapshot(availMemBytes = 3500L * 1024L * 1024L, totalMemBytes = 6144L * 1024L * 1024L, lowMemory = false),
        thermal = ThermalSnapshot(statusCode = PowerManager.THERMAL_STATUS_MODERATE, statusLabel = "MODERATE", headroom = null),
        modelSizeBytes = 500L * 1024L * 1024L,
        maxTokens = 1024,
        modelName = "Compact-1B",
      )
    assertTrue(warnThermal.canLoad)
    assertNotNull(warnThermal.warning)
  }

  @Test
  fun loadAndUnloadTransitionsPreserveCpuAndRecoverOnFailure() = runBlocking {
    val modelA = sampleModel("ModelA")
    val modelB = sampleModel("ModelB")
    val adapter =
      FakeAdapter(
        mapOf(
          "ModelA" to CatalogModelEntry(modelA, listOf(BuiltInTaskId.LLM_CHAT, BuiltInTaskId.LLM_PROMPT_LAB)),
          "ModelB" to CatalogModelEntry(modelB, listOf(BuiltInTaskId.LLM_CHAT)),
        )
      )
    val coordinator = ServerRuntimeCoordinator(adapter = adapter)

    // 1. Load ModelA for chat
    val resA = coordinator.loadModel("ModelA", LoadModelRequest(taskId = BuiltInTaskId.LLM_CHAT))
    assertTrue(resA is LoadModelOutcome.Success)
    assertEquals(RuntimeLifecycleState.LOADED, coordinator.stateFlow.value)
    assertEquals("ModelA", adapter.loadedState?.model?.name)
    assertEquals("CPU", modelA.configValues[ConfigKeys.ACCELERATOR.label])
    assertEquals(1024, modelA.getIntConfigValue(ConfigKeys.MAX_TOKENS, 0))
    assertEquals(1, adapter.initChatCount)
    // Post-load runtime response must query live device snapshot (null model), not re-check weight RAM.
    assertEquals(listOf("ModelA", null), adapter.preflightTargets)

    // 2. Reject switch when forceUnloadExisting=false
    val conflict = coordinator.loadModel("ModelB", LoadModelRequest(forceUnloadExisting = false))
    assertTrue(conflict is LoadModelOutcome.Conflict)
    assertEquals("ModelA", adapter.loadedState?.model?.name)

    // 3. Switch to ModelB with failure -> must unload A, attempt B, clean up, end in ERROR (not LOADING)
    adapter.nextInitError = "Mock native init error"
    val failedSwitch = coordinator.loadModel("ModelB", LoadModelRequest(forceUnloadExisting = true))
    assertTrue(failedSwitch is LoadModelOutcome.Failure)
    assertEquals(RuntimeLifecycleState.ERROR, coordinator.stateFlow.value)
    assertNull(adapter.loadedState)
    assertNull(adapter.currentBusyModel)
    assertNull(adapter.currentReplacementModel)
    assertTrue(adapter.cleanUpCount >= 2)

    // 4. Subsequent load for Prompt Lab recovers cleanly
    adapter.nextInitError = null
    val resPromptLab = coordinator.loadModel("ModelA", LoadModelRequest(taskId = BuiltInTaskId.LLM_PROMPT_LAB))
    assertTrue(resPromptLab is LoadModelOutcome.Success)
    assertEquals(RuntimeLifecycleState.LOADED, coordinator.stateFlow.value)
    assertEquals(BuiltInTaskId.LLM_PROMPT_LAB, adapter.loadedState?.taskId)
    assertEquals(1, adapter.initPromptLabCount)

    // 5. Explicit unload resets back to IDLE cleanly and never double-cleans
    val cleanCountBeforeUnload = adapter.cleanUpCount
    val unloadOutcome = coordinator.unloadModel()
    assertTrue(unloadOutcome is UnloadModelOutcome.Success)
    val unloadRes = (unloadOutcome as UnloadModelOutcome.Success).response
    assertTrue(unloadRes.unloaded)
    assertEquals("ModelA", unloadRes.previousModelName)
    assertEquals(RuntimeLifecycleState.IDLE, coordinator.stateFlow.value)
    assertNull(adapter.loadedState)
    assertNull(adapter.currentBusyModel)
    assertEquals(cleanCountBeforeUnload + 1, adapter.cleanUpCount)
    val secondUnloadOutcome = coordinator.unloadModel()
    assertTrue(secondUnloadOutcome is UnloadModelOutcome.Success)
    assertFalse((secondUnloadOutcome as UnloadModelOutcome.Success).response.unloaded)
    assertEquals(cleanCountBeforeUnload + 1, adapter.cleanUpCount)
  }

  @Test
  fun unavailableReplacementPreservesActiveModelAndAllowsRetry(): Unit = runBlocking {
    val modelA = sampleModel("ModelA")
    val modelB = sampleModel("ModelB")
    val adapter =
      FakeAdapter(
        mapOf(
          "ModelA" to CatalogModelEntry(modelA, listOf(BuiltInTaskId.LLM_CHAT)),
          "ModelB" to CatalogModelEntry(modelB, listOf(BuiltInTaskId.LLM_CHAT)),
        )
      )
    val coordinator = ServerRuntimeCoordinator(adapter = adapter)
    assertTrue(coordinator.loadModel("ModelA", LoadModelRequest()) is LoadModelOutcome.Success)
    val activeInstance = modelA.instance
    assertNotNull(activeInstance)
    val switchRequest = LoadModelRequest(forceUnloadExisting = true)

    val unavailableStatuses =
      listOf(
        ModelDownloadStatusType.NOT_DOWNLOADED,
        ModelDownloadStatusType.PARTIALLY_DOWNLOADED,
        ModelDownloadStatusType.IN_PROGRESS,
        ModelDownloadStatusType.UNZIPPING,
        ModelDownloadStatusType.SUCCEEDED,
      )
    for (status in unavailableStatuses) {
      adapter.downloadStatus = ModelDownloadStatusDto(status = status.name)
      // A completed download can still be missing its file.
      adapter.filePresent = status != ModelDownloadStatusType.SUCCEEDED

      assertTrue(coordinator.loadModel("ModelB", switchRequest) is LoadModelOutcome.Conflict)
      assertEquals(RuntimeLifecycleState.LOADED, coordinator.stateFlow.value)
      assertEquals("ModelA", adapter.loadedState?.model?.name)
      assertEquals("ModelA", adapter.currentBusyModel)
      assertNull(adapter.currentReplacementModel)
      assertTrue(modelA.instance === activeInstance)
      assertEquals(0, adapter.cleanUpCount)
      assertEquals(1, adapter.initChatCount)
    }

    val turn = coordinator.startChatTurn(ChatRequest(prompt = "Still running?"))
    assertTrue(turn is StartChatOutcome.StreamReady)
    assertTrue((turn as StartChatOutcome.StreamReady).events.toList().last() is ChatTurnEvent.Done)

    adapter.filePresent = true
    assertTrue(coordinator.loadModel("ModelB", switchRequest) is LoadModelOutcome.Success)
    assertEquals(1, adapter.cleanUpCount)
    assertEquals(setOf("ModelA", "ModelB"), adapter.modelsProtectedDuringChatCleanup)
    assertEquals("ModelB", adapter.loadedState?.model?.name)
    assertEquals("ModelB", adapter.currentBusyModel)
    assertNull(adapter.currentReplacementModel)

    assertTrue(coordinator.unloadModel() is UnloadModelOutcome.Success)
    assertNull(adapter.currentBusyModel)
    assertNull(adapter.currentReplacementModel)
  }

  @Test
  fun cancelledReplacementReleasesBothModelProtections(): Unit = runBlocking {
    val modelA = sampleModel("ModelA")
    val modelB = sampleModel("ModelB")
    val adapter =
      FakeAdapter(
        mapOf(
          "ModelA" to CatalogModelEntry(modelA, listOf(BuiltInTaskId.LLM_CHAT)),
          "ModelB" to CatalogModelEntry(modelB, listOf(BuiltInTaskId.LLM_CHAT)),
        )
      )
    val coordinator = ServerRuntimeCoordinator(adapter = adapter)
    assertTrue(coordinator.loadModel("ModelA", LoadModelRequest()) is LoadModelOutcome.Success)

    val initGate = CompletableDeferred<Unit>()
    adapter.chatInitGate = initGate
    val switching = async { coordinator.loadModel("ModelB", LoadModelRequest(forceUnloadExisting = true)) }
    try {
      withTimeout(5_000L) { coordinator.stateFlow.first { it == RuntimeLifecycleState.LOADING } }
      assertEquals(setOf("ModelA", "ModelB"), adapter.modelsProtectedDuringChatCleanup)
      assertEquals("ModelB", adapter.currentBusyModel)
      assertNull(adapter.currentReplacementModel)
      coordinator.requestShutdown()
    } finally {
      initGate.cancel(CancellationException("Replacement initialization cancelled"))
    }

    val outcome = switching.await()
    assertTrue(outcome is LoadModelOutcome.Failure)
    assertEquals(RuntimeLifecycleState.IDLE, coordinator.stateFlow.value)
    assertNull(adapter.loadedState)
    assertNull(adapter.currentBusyModel)
    assertNull(adapter.currentReplacementModel)
    assertNull(modelA.instance)
    assertNull(modelB.instance)
  }

  @Test
  fun stoppedServerRejectsQueuedLoadsUntilRestart(): Unit = runBlocking {
    val model = sampleModel("ModelA")
    val adapter = FakeAdapter(mapOf(model.name to CatalogModelEntry(model, listOf(BuiltInTaskId.LLM_CHAT))))
    val coordinator = ServerRuntimeCoordinator(adapter = adapter)
    assertTrue(coordinator.loadModel(model.name, LoadModelRequest()) is LoadModelOutcome.Success)

    coordinator.requestShutdown()
    assertTrue(coordinator.loadModel(model.name, LoadModelRequest()) is LoadModelOutcome.Conflict)
    withTimeout(5_000L) { coordinator.stateFlow.first { it == RuntimeLifecycleState.IDLE } }
    assertNull(model.instance)
    assertNull(adapter.currentBusyModel)
    assertEquals(1, adapter.cleanUpCount)

    coordinator.start()
    assertTrue(coordinator.loadModel(model.name, LoadModelRequest()) is LoadModelOutcome.Success)
    assertEquals(2, adapter.initChatCount)
  }

  @Test
  fun maxTokensIsClampedToRecommendedMaximumAndValidatesMinimum() = runBlocking {
    val modelA = sampleModel("ModelA")
    val adapter =
      FakeAdapter(
        mapOf("ModelA" to CatalogModelEntry(modelA, listOf(BuiltInTaskId.LLM_CHAT)))
      )
    val coordinator = ServerRuntimeCoordinator(adapter = adapter)

    // Caller requesting below minimum (128) is rejected.
    val tooLow = coordinator.loadModel("ModelA", LoadModelRequest(maxTokens = 64))
    assertTrue(tooLow is LoadModelOutcome.InvalidRequest)

    // Caller requesting 4096 on a device with 2048 ceiling is clamped to 2048 and emits a warning.
    val clamped = coordinator.loadModel("ModelA", LoadModelRequest(maxTokens = 4096))
    assertTrue(clamped is LoadModelOutcome.Success)
    val clampedResp = (clamped as LoadModelOutcome.Success).response
    assertEquals(2048, clampedResp.runtime.maxTokens)
    assertEquals(2048, modelA.getIntConfigValue(ConfigKeys.MAX_TOKENS, 0))
    assertTrue(clampedResp.warnings.any { it.contains("exceeds device ceiling") && it.contains("2048") })
    assertEquals(clampedResp.warnings.firstOrNull(), clampedResp.warning)

    // Valid lower value (512) and reload to 1536 are honored cleanly.
    val smaller = coordinator.loadModel("ModelA", LoadModelRequest(maxTokens = 512))
    assertTrue(smaller is LoadModelOutcome.Success)
    assertEquals(512, (smaller as LoadModelOutcome.Success).response.runtime.maxTokens)
    assertEquals(512, modelA.getIntConfigValue(ConfigKeys.MAX_TOKENS, 0))

    val reloaded = coordinator.loadModel("ModelA", LoadModelRequest(maxTokens = 1536, forceUnloadExisting = true))
    assertTrue(reloaded is LoadModelOutcome.Success)
    assertEquals(1536, (reloaded as LoadModelOutcome.Success).response.runtime.maxTokens)
    assertEquals(1536, modelA.getIntConfigValue(ConfigKeys.MAX_TOKENS, 0))
  }

  @Test
  fun softPreflightForceOverrideAndNativeOomFailureAreDistinct(): Unit = runBlocking {
    val modelA = sampleModel("ModelA")
    val adapter =
      FakeAdapter(
        mapOf("ModelA" to CatalogModelEntry(modelA, listOf(BuiltInTaskId.LLM_CHAT)))
      )
    adapter.preflightResult =
      LoadPreflightResult(
        canLoad = false,
        availMemMb = 1200L,
        totalMemMb = 5641L,
        estimatedRequiredMb = 1150L,
        lowMemory = false,
        thermalStatus = "NONE",
        thermalStatusCode = PowerManager.THERMAL_STATUS_NONE,
        reason = "Estimated RAM exceeds usable available memory for 'ModelA'",
      )
    val coordinator = ServerRuntimeCoordinator(adapter = adapter)

    // Without force=true, soft guard returns PreflightRejected with canForce=true.
    val rejected = coordinator.loadModel("ModelA", LoadModelRequest())
    assertTrue(rejected is LoadModelOutcome.PreflightRejected)
    val rej = rejected as LoadModelOutcome.PreflightRejected
    assertEquals("insufficient_ram", rej.errorCode)
    assertEquals(507, rej.httpStatusCode)
    assertTrue(rej.canForce)

    // With force=true, model loads and surfaces low-memory warning.
    val forced = coordinator.loadModel("ModelA", LoadModelRequest(force = true))
    assertTrue(forced is LoadModelOutcome.Success)
    val forcedResp = (forced as LoadModelOutcome.Success).response
    assertTrue(forcedResp.loaded)
    assertEquals(1150L, forcedResp.runtime.preflight.estimatedRequiredMb)
    assertNotNull(forcedResp.warning)
    assertTrue(forcedResp.warning!!.contains("low memory, expect slowness"))

    // Native OOM during initialization returns Failure with distinct native_out_of_memory code and actual exception.
    assertTrue(coordinator.unloadModel() is UnloadModelOutcome.Success)
    adapter.preflightResult = adapter.preflightResult.copy(canLoad = true, reason = null)
    adapter.throwOnInit = OutOfMemoryError("Failed to allocate native tensor buffer")
    val oomOutcome = coordinator.loadModel("ModelA", LoadModelRequest())
    assertTrue(oomOutcome is LoadModelOutcome.Failure)
    val fail = oomOutcome as LoadModelOutcome.Failure
    assertEquals("native_out_of_memory", fail.errorCode)
    assertTrue(fail.message.contains("OutOfMemoryError"))
    assertTrue(fail.message.contains("Failed to allocate native tensor buffer"))
  }

  @Test
  fun concurrentLoadsSerializeAndTimeoutsDefersSingleCleanupSafely() = runBlocking {
    val modelA = sampleModel("ModelA")
    val adapter =
      FakeAdapter(
        mapOf("ModelA" to CatalogModelEntry(modelA, listOf(BuiltInTaskId.LLM_CHAT)))
      ).apply {
        initDelayMs = 350L
      }

    // Timeout while native init is still executing: does NOT clean up before init returns,
    // blocks overlapping loads, then performs exactly one deferred cleanup once init finishes.
    val shortTimeoutCoordinator = ServerRuntimeCoordinator(adapter = adapter, loadTimeoutMs = 40L)
    val timeoutOutcome = shortTimeoutCoordinator.loadModel("ModelA", LoadModelRequest())
    assertTrue(timeoutOutcome is LoadModelOutcome.Failure)
    assertEquals(RuntimeLifecycleState.ERROR, shortTimeoutCoordinator.stateFlow.value)
    assertEquals("ModelA", adapter.currentBusyModel)
    assertEquals(0, adapter.cleanUpCount)

    // Overlapping load while orphaned native init is still active is rejected with Conflict.
    val overlap = shortTimeoutCoordinator.loadModel("ModelA", LoadModelRequest())
    assertTrue(overlap is LoadModelOutcome.Conflict)

    // Wait for slow native init to return + deferred cleanup to run once.
    delay(450L)
    assertEquals(1, adapter.cleanUpCount)
    assertNull(adapter.currentBusyModel)
    assertNull(modelA.instance)

    // Async shutdown while init is running cleanly cleans up once without leaking instance.
    adapter.cleanUpCount = 0
    val shutdownCoordinator = ServerRuntimeCoordinator(adapter = adapter, loadTimeoutMs = 5_000L)
    val deferredLoad = async { shutdownCoordinator.loadModel("ModelA", LoadModelRequest()) }
    delay(40L)
    shutdownCoordinator.requestShutdown()
    val shutdownLoadOutcome = deferredLoad.await()
    assertTrue(shutdownLoadOutcome is LoadModelOutcome.Failure)
    assertEquals(1, adapter.cleanUpCount)
    assertNull(modelA.instance)
    assertNull(adapter.currentBusyModel)

    // Concurrent calls serialize cleanly
    adapter.initDelayMs = 60L
    adapter.cleanUpCount = 0
    val coordinator = ServerRuntimeCoordinator(adapter = adapter, loadTimeoutMs = 5_000L)
    adapter.initChatCount = 0
    val first = async { coordinator.loadModel("ModelA", LoadModelRequest()) }
    val second = async { coordinator.loadModel("ModelA", LoadModelRequest()) }
    val r1 = first.await()
    val r2 = second.await()
    assertTrue(r1 is LoadModelOutcome.Success)
    assertTrue(r2 is LoadModelOutcome.Success)
    // Second serialized call sees ModelA already LOADED and returns idempotently without double init.
    assertEquals(1, adapter.initChatCount)
    assertEquals("ModelA", adapter.currentBusyModel)
  }

  @Test
  fun chatTurnStreamsClampsTokensAndResetsOnPromptLabOrConfigChange(): Unit = runBlocking {
    val modelA = sampleModel("ModelA")
    val adapter =
      FakeAdapter(
        mapOf(
          "ModelA" to CatalogModelEntry(modelA, listOf(BuiltInTaskId.LLM_CHAT, BuiltInTaskId.LLM_PROMPT_LAB))
        )
      )
    val coordinator = ServerRuntimeCoordinator(adapter = adapter)

    // Cannot chat before loading a model
    val unloaded = coordinator.startChatTurn(ChatRequest(prompt = "hi"))
    assertTrue(unloaded is StartChatOutcome.Conflict)

    val loadRes = coordinator.loadModel("ModelA", LoadModelRequest(taskId = BuiltInTaskId.LLM_CHAT))
    assertTrue(loadRes is LoadModelOutcome.Success)

    // Out-of-range maxTokens on chat / reset (below min or above loaded ceiling) return InvalidRequest.
    val tooLowChat = coordinator.startChatTurn(ChatRequest(prompt = "Hello", maxTokens = 64))
    assertTrue(tooLowChat is StartChatOutcome.InvalidRequest)
    val tooHighChat = coordinator.startChatTurn(ChatRequest(prompt = "Hello", maxTokens = 4096))
    assertTrue(tooHighChat is StartChatOutcome.InvalidRequest)
    val tooHighReset = coordinator.resetConversation(ResetConversationRequest(maxTokens = 4096))
    assertTrue(tooHighReset is ResetChatOutcome.InvalidRequest)

    // Turn 1: multi-turn chat reuses loaded session, uses loaded maxTokens (1024 default)
    val outcome1 =
      coordinator.startChatTurn(
        ChatRequest(
          prompt = "Hello",
          maxTokens = null,
          temperature = null,
        )
      )
    assertTrue(outcome1 is StartChatOutcome.StreamReady)
    val events1 = (outcome1 as StartChatOutcome.StreamReady).events.toList()
    val started1 = events1.filterIsInstance<ChatTurnEvent.Started>().single()
    assertEquals(1024, started1.info.maxTokens)
    assertEquals("1024", adapter.lastExtraContext["max_output_tokens"])
    val tokens1 = events1.filterIsInstance<ChatTurnEvent.Token>().joinToString("") { it.data.token }
    assertEquals("Hello from Gallery", tokens1)
    val done1 = events1.filterIsInstance<ChatTurnEvent.Done>().single()
    assertFalse(done1.info.cancelled)
    assertEquals("Hello from Gallery", done1.info.finalResponse)
    assertEquals(0, adapter.resetChatCount)

    // Turn 2 with different temperature triggers chat session reset
    val outcome2 =
      coordinator.startChatTurn(
        ChatRequest(
          prompt = "Again",
          temperature = 0.25f,
        )
      )
    assertTrue(outcome2 is StartChatOutcome.StreamReady)
    (outcome2 as StartChatOutcome.StreamReady).events.toList()
    assertEquals(1, adapter.resetChatCount)

    // Prompt Lab resets per turn and filters <ctrl> control tokens
    val promptLabOutcome =
      coordinator.startChatTurn(
        ChatRequest(
          prompt = "Single turn",
          taskId = BuiltInTaskId.LLM_PROMPT_LAB,
          enableThinking = true,
        )
      )
    assertTrue(promptLabOutcome is StartChatOutcome.StreamReady)
    val plEvents = (promptLabOutcome as StartChatOutcome.StreamReady).events.toList()
    assertEquals(1, adapter.resetPromptLabCount)
    assertEquals("true", adapter.lastExtraContext["enable_thinking"])
    val plText = plEvents.filterIsInstance<ChatTurnEvent.Token>().joinToString("") { it.data.token }
    assertEquals("One-shot", plText)
    val plDone = plEvents.filterIsInstance<ChatTurnEvent.Done>().single()
    assertEquals("plan", plDone.info.thinking)

    // Critical thermal condition rejects inference
    adapter.preflightResult =
      adapter.preflightResult.copy(
        thermalStatus = "CRITICAL",
        thermalStatusCode = PowerManager.THERMAL_STATUS_CRITICAL,
      )
    val hotOutcome = coordinator.startChatTurn(ChatRequest(prompt = "Too hot"))
    assertTrue(hotOutcome is StartChatOutcome.ThermalRejected)
  }

  @Test
  fun stopGenerationAndUnloadInterruptActiveTurnSafely(): Unit = runBlocking {
    val modelA = sampleModel("ModelA")
    val adapter =
      FakeAdapter(
        mapOf(
          "ModelA" to CatalogModelEntry(modelA, listOf(BuiltInTaskId.LLM_CHAT, BuiltInTaskId.LLM_PROMPT_LAB))
        )
      )
    adapter.tokenDelayMs = 80L
    val coordinator = ServerRuntimeCoordinator(adapter = adapter)
    assertTrue(coordinator.loadModel("ModelA", LoadModelRequest()) is LoadModelOutcome.Success)

    // Start slow streaming turn
    val outcome = coordinator.startChatTurn(ChatRequest(prompt = "Count slowly"))
    assertTrue(outcome is StartChatOutcome.StreamReady)
    val eventsJob = async { (outcome as StartChatOutcome.StreamReady).events.toList() }
    delay(40L)

    // Concurrent turn and reset are rejected while generating
    assertTrue(coordinator.startChatTurn(ChatRequest(prompt = "Overlap")) is StartChatOutcome.Conflict)
    assertTrue(coordinator.resetConversation(ResetConversationRequest()) is ResetChatOutcome.Conflict)

    val stopRes = coordinator.stopGeneration()
    assertTrue(stopRes.stopped)
    assertEquals(1, adapter.interruptChatCount)

    val collected = eventsJob.await()
    val done = collected.filterIsInstance<ChatTurnEvent.Done>().single()
    assertTrue(done.info.cancelled)

    // Recovery after cancel resets once, and explicit reset resets again cleanly.
    val resetRes = coordinator.resetConversation(ResetConversationRequest(temperature = 0.7f, topK = 32))
    assertTrue(resetRes is ResetChatOutcome.Success)
    assertEquals(2, adapter.resetChatCount)

    // Starting another slow turn and calling unloadModel interrupts before cleanUp
    val outcome2 = coordinator.startChatTurn(ChatRequest(prompt = "Unload mid stream"))
    assertTrue(outcome2 is StartChatOutcome.StreamReady)
    val eventsJob2 = async { (outcome2 as StartChatOutcome.StreamReady).events.toList() }
    delay(40L)
    val unloadOutcome = coordinator.unloadModel()
    assertTrue(unloadOutcome is UnloadModelOutcome.Success)
    assertTrue((unloadOutcome as UnloadModelOutcome.Success).response.unloaded)
    assertEquals(1, adapter.cleanUpCount)
    assertEquals(2, adapter.interruptChatCount)
    eventsJob2.await()
  }

  @Test
  fun unloadAndShutdownNeverCleanUpWhileInferenceExceedsTimeoutAndCleanOnceAfterCompletion(): Unit = runBlocking {
    val modelA = sampleModel("ModelA")
    val modelB = sampleModel("ModelB")
    val adapter =
      FakeAdapter(
        mapOf(
          "ModelA" to CatalogModelEntry(modelA, listOf(BuiltInTaskId.LLM_CHAT, BuiltInTaskId.LLM_PROMPT_LAB)),
          "ModelB" to CatalogModelEntry(modelB, listOf(BuiltInTaskId.LLM_CHAT)),
        )
      )
    adapter.tokenDelayMs = 20L
    val gate = CompletableDeferred<Unit>()
    adapter.hungNativeTurnGate = gate

    val coordinator =
      ServerRuntimeCoordinator(
        adapter = adapter,
        loadTimeoutMs = 5_000L,
        stopTurnWaitMs = 80L,
      )
    assertTrue(coordinator.loadModel("ModelA", LoadModelRequest()) is LoadModelOutcome.Success)

    // 1. Simulate SSE client disconnecting after first token while native inference ignores interrupt longer than stopTurnWaitMs
    val chatOutcome = coordinator.startChatTurn(ChatRequest(prompt = "Slow native call"))
    assertTrue(chatOutcome is StartChatOutcome.StreamReady)
    val collectorJob =
      launch {
        // Take Started + first Token then disconnect collector
        val stream = chatOutcome as StartChatOutcome.StreamReady
        stream.events.take(2).toList()
        stream.cancel()
      }
    collectorJob.join()
    delay(30L)
    assertEquals(1, adapter.interruptChatCount)

    // Native execution is STILL held by gate -> new turn, reset, force-unload load, stop, and unload must all refuse/preserve safety!
    assertTrue(coordinator.startChatTurn(ChatRequest(prompt = "Should block")) is StartChatOutcome.Conflict)
    assertTrue(coordinator.resetConversation(ResetConversationRequest()) is ResetChatOutcome.Conflict)

    val timedOutStop = coordinator.stopGeneration()
    assertFalse(timedOutStop.stopped)

    val busyUnload = coordinator.unloadModel()
    assertTrue(busyUnload is UnloadModelOutcome.Busy)
    // Cleanup MUST NOT be invoked while native inference is still running!
    assertEquals(0, adapter.cleanUpCount)
    assertEquals(RuntimeLifecycleState.LOADED, coordinator.stateFlow.value)
    assertEquals("ModelA", adapter.currentBusyModel)
    assertNotNull(adapter.loadedState)

    val forceLoadBlocked =
      coordinator.loadModel("ModelB", LoadModelRequest(forceUnloadExisting = true))
    assertTrue(forceLoadBlocked is LoadModelOutcome.Conflict)
    assertEquals(0, adapter.cleanUpCount)

    // 2. Now allow the hung native inference worker to genuinely finish
    gate.complete(Unit)
    delay(60L)
    // Even after completion, cleanup does not run spontaneously without an unload/shutdown request
    assertEquals(0, adapter.cleanUpCount)

    // Subsequent unload cleans up safely and exactly once
    val successUnload = coordinator.unloadModel()
    assertTrue(successUnload is UnloadModelOutcome.Success)
    assertTrue((successUnload as UnloadModelOutcome.Success).response.unloaded)
    assertEquals(1, adapter.cleanUpCount)
    assertEquals(RuntimeLifecycleState.IDLE, coordinator.stateFlow.value)
    assertNull(adapter.currentBusyModel)
    assertNull(adapter.loadedState)

    // Extra unload is idempotent (no double cleanup)
    val redundantUnload = coordinator.unloadModel()
    assertTrue(redundantUnload is UnloadModelOutcome.Success)
    assertFalse((redundantUnload as UnloadModelOutcome.Success).response.unloaded)
    assertEquals(1, adapter.cleanUpCount)

    // 3. Verify Prompt Lab + requestShutdown follows the exact same native-ownership safety rule
    adapter.hungNativeTurnGate = null
    adapter.cleanUpCount = 0
    val plGate = CompletableDeferred<Unit>()
    adapter.promptLabGate = plGate
    assertTrue(
      coordinator.loadModel("ModelA", LoadModelRequest(taskId = BuiltInTaskId.LLM_PROMPT_LAB))
        is LoadModelOutcome.Success
    )
    val plOutcome =
      coordinator.startChatTurn(
        ChatRequest(prompt = "Prompt lab slow", taskId = BuiltInTaskId.LLM_PROMPT_LAB)
      )
    assertTrue(plOutcome is StartChatOutcome.StreamReady)
    val plJob = async { (plOutcome as StartChatOutcome.StreamReady).events.toList() }
    delay(30L)

    // Request service shutdown while Prompt Lab native callback is still executing beyond stopTurnWaitMs
    coordinator.requestShutdown()
    delay(150L)
    assertEquals(1, adapter.interruptPromptLabCount)
    assertEquals(0, adapter.cleanUpCount)
    assertEquals("ModelA", adapter.currentBusyModel)

    // Once native callback fires onCancelled/onDone, deferred shutdown unload cleans up exactly once!
    plGate.complete(Unit)
    plJob.await()
    delay(80L)
    assertEquals(1, adapter.cleanUpCount)
    assertEquals(RuntimeLifecycleState.IDLE, coordinator.stateFlow.value)
    assertNull(adapter.currentBusyModel)
    assertNull(modelA.instance)
  }

  @Test
  fun startChatTurnPersistsUserAndStoppedPartialAssistantHistoryOnInterrupt(): Unit = runBlocking {
    val tmpDir = java.nio.file.Files.createTempDirectory("coord-history-test").toFile()
    try {
      val modelA = sampleModel("ModelA")
      val adapter =
        FakeAdapter(
          mapOf("ModelA" to CatalogModelEntry(modelA, listOf(BuiltInTaskId.LLM_CHAT)))
        ).apply { tokenDelayMs = 80L }
      val historyStore = ServerChatHistoryStore(storageDir = tmpDir)
      val coordinator = ServerRuntimeCoordinator(adapter = adapter, chatHistoryStore = historyStore)
      assertTrue(coordinator.loadModel("ModelA", LoadModelRequest()) is LoadModelOutcome.Success)

      val outcome =
        coordinator.startChatTurn(
          ChatRequest(
            prompt = "Remember my mid-reply partial text even after disconnect",
            chatId = null,
          )
        )
      assertTrue(outcome is StartChatOutcome.StreamReady)
      val stream = outcome as StartChatOutcome.StreamReady
      val collector = async { stream.events.toList() }
      delay(110L)
      stream.cancel()
      val events = collector.await()
      val started = events.filterIsInstance<ChatTurnEvent.Started>().single()
      assertTrue(started.info.chatId.isNotEmpty())

      delay(40L)
      val detail = historyStore.getChat(started.info.chatId)
      assertNotNull(detail)
      assertEquals(2, detail!!.messages.size)
      assertEquals("user", detail.messages[0].role)
      assertEquals("assistant", detail.messages[1].role)
      assertTrue(detail.messages[1].stopped)
      assertTrue(detail.messages[1].content.isNotEmpty())
    } finally {
      tmpDir.deleteRecursively()
    }
  }

  @Test
  fun startChatTurnRejectsOverlongPromptBeforeTouchingNativeConversation(): Unit = runBlocking {
    val tmpDir = java.nio.file.Files.createTempDirectory("coord-prompt-too-long").toFile()
    try {
      val modelA = sampleModel("ModelA")
      val adapter =
        FakeAdapter(mapOf("ModelA" to CatalogModelEntry(modelA, listOf(BuiltInTaskId.LLM_CHAT))))
      val historyStore = ServerChatHistoryStore(storageDir = tmpDir)
      val coordinator = ServerRuntimeCoordinator(adapter = adapter, chatHistoryStore = historyStore)
      assertTrue(coordinator.loadModel("ModelA", LoadModelRequest()) is LoadModelOutcome.Success)

      val tooLongPrompt = "alpha beta gamma delta ".repeat(600).trim()
      val outcome = coordinator.startChatTurn(ChatRequest(prompt = tooLongPrompt))
      assertTrue(outcome is StartChatOutcome.PromptTooLong)
      val err = outcome as StartChatOutcome.PromptTooLong
      assertTrue(err.estimatedTokens >= 1024)
      assertEquals(1024, err.limit)
      assertEquals(0, adapter.resetChatCount)
      assertTrue(historyStore.listChats().chats.isEmpty())

      // Next valid prompt works immediately without manual reset.
      val okOutcome = coordinator.startChatTurn(ChatRequest(prompt = "Hi"))
      assertTrue(okOutcome is StartChatOutcome.StreamReady)
      val events = (okOutcome as StartChatOutcome.StreamReady).events.toList()
      assertTrue(events.any { it is ChatTurnEvent.Done })
    } finally {
      tmpDir.deleteRecursively()
    }
  }

  @Test
  fun startChatTurnRecoversNativeConversationAfterFirstOrSubsequentError(): Unit = runBlocking {
    val tmpDir = java.nio.file.Files.createTempDirectory("coord-error-recover").toFile()
    try {
      val modelA = sampleModel("ModelA")
      val adapter =
        FakeAdapter(mapOf("ModelA" to CatalogModelEntry(modelA, listOf(BuiltInTaskId.LLM_CHAT))))
      val historyStore = ServerChatHistoryStore(storageDir = tmpDir)
      val coordinator = ServerRuntimeCoordinator(adapter = adapter, chatHistoryStore = historyStore)
      assertTrue(coordinator.loadModel("ModelA", LoadModelRequest()) is LoadModelOutcome.Success)

      // First turn of chat fails inside native engine -> recovers cleanly with empty history replay
      val chat = historyStore.createChat(CreateChatRequest(title = "Recover test"))
      adapter.failNextChatTurnError = "Simulated template error"
      val fail1 = coordinator.startChatTurn(ChatRequest(prompt = "First failing turn", chatId = chat.id))
      assertTrue(fail1 is StartChatOutcome.StreamReady)
      val fail1Events = (fail1 as StartChatOutcome.StreamReady).events.toList()
      assertTrue(fail1Events.any { it is ChatTurnEvent.Failed })
      assertEquals(2, adapter.resetChatCount)
      assertTrue(adapter.recordedChatResets.last().isEmpty())

      // Valid turn succeeds on same chat without resetConversation=true
      val turn2 = coordinator.startChatTurn(ChatRequest(prompt = "Hi", chatId = chat.id))
      assertTrue(turn2 is StartChatOutcome.StreamReady)
      val turn2Events = (turn2 as StartChatOutcome.StreamReady).events.toList()
      assertTrue(turn2Events.any { it is ChatTurnEvent.Done })

      // Subsequent error recreates conversation replaying ONLY completed (user, assistant) pair ("Hi", "Hello from Gallery")
      adapter.failNextChatTurnError = "Simulated prefill error"
      val fail3 = coordinator.startChatTurn(ChatRequest(prompt = "Trigger fail", chatId = chat.id))
      assertTrue(fail3 is StartChatOutcome.StreamReady)
      val fail3Events = (fail3 as StartChatOutcome.StreamReady).events.toList()
      assertTrue(fail3Events.any { it is ChatTurnEvent.Failed })
      assertEquals(2, adapter.recordedChatResets.last().size)

      // Next valid message succeeds
      val turn4 = coordinator.startChatTurn(ChatRequest(prompt = "Continue", chatId = chat.id))
      assertTrue(turn4 is StartChatOutcome.StreamReady)
      assertTrue((turn4 as StartChatOutcome.StreamReady).events.toList().any { it is ChatTurnEvent.Done })
    } finally {
      tmpDir.deleteRecursively()
    }
  }

  @Test
  fun startChatTurnWaitsForWindingDownCancelledTurnWithin3sDrainWindow(): Unit = runBlocking {
    val modelA = sampleModel("ModelA")
    val adapter =
      FakeAdapter(mapOf("ModelA" to CatalogModelEntry(modelA, listOf(BuiltInTaskId.LLM_CHAT))))
    adapter.tokenDelayMs = 20L
    val gate = CompletableDeferred<Unit>()
    adapter.hungNativeTurnGate = gate

    val coordinator =
      ServerRuntimeCoordinator(
        adapter = adapter,
        loadTimeoutMs = 5_000L,
        stopTurnWaitMs = 2_500L,
      )
    assertTrue(coordinator.loadModel("ModelA", LoadModelRequest()) is LoadModelOutcome.Success)

    val turn1 = coordinator.startChatTurn(ChatRequest(prompt = "Slow cancelled turn"))
    assertTrue(turn1 is StartChatOutcome.StreamReady)
    val job1 = async { (turn1 as StartChatOutcome.StreamReady).events.toList() }
    delay(40L)

    // Non-cancelled overlap still fails fast with 409 Conflict
    assertTrue(coordinator.startChatTurn(ChatRequest(prompt = "Overlap")) is StartChatOutcome.Conflict)

    // Trigger disconnect cancel, then release native gate 200ms later while startChatTurn waits.
    (turn1 as StartChatOutcome.StreamReady).cancel()
    launch {
      delay(200L)
      gate.complete(Unit)
    }

    val turn2 = coordinator.startChatTurn(ChatRequest(prompt = "After short cancel drain"))
    assertTrue(turn2 is StartChatOutcome.StreamReady)
    assertTrue((turn2 as StartChatOutcome.StreamReady).events.toList().any { it is ChatTurnEvent.Done })
    job1.await()
  }

  @Test
  fun lateDisconnectFromOldStreamDoesNotCancelNewTurn(): Unit = runBlocking {
    val model = sampleModel("ModelA")
    val adapter = FakeAdapter(mapOf(model.name to CatalogModelEntry(model, listOf(BuiltInTaskId.LLM_CHAT))))
    val coordinator = ServerRuntimeCoordinator(adapter = adapter)
    assertTrue(coordinator.loadModel(model.name, LoadModelRequest()) is LoadModelOutcome.Success)

    val old = coordinator.startChatTurn(ChatRequest(prompt = "Before reconnect")) as StartChatOutcome.StreamReady
    assertTrue(old.events.toList().last() is ChatTurnEvent.Done)

    val gate = CompletableDeferred<Unit>()
    adapter.hungNativeTurnGate = gate
    val current = coordinator.startChatTurn(ChatRequest(prompt = "After reconnect")) as StartChatOutcome.StreamReady
    try {
      old.cancel()
      assertEquals(0, adapter.interruptChatCount)
    } finally {
      gate.complete(Unit)
    }
    val done = withTimeout(5_000L) { current.events.toList().last() } as ChatTurnEvent.Done
    assertFalse(done.info.cancelled)
  }

  @Test
  fun startStatelessOpenAiChatReplaysSuppliedPairsWithoutPersisting(): Unit = runBlocking {
    val tmpDir = java.nio.file.Files.createTempDirectory("gallery_openai_test").toFile()
    try {
      val modelA = sampleModel("ModelA")
      val adapter =
        FakeAdapter(mapOf("ModelA" to CatalogModelEntry(modelA, listOf(BuiltInTaskId.LLM_CHAT))))
      val historyStore = ServerChatHistoryStore(storageDir = tmpDir)
      val coordinator = ServerRuntimeCoordinator(adapter = adapter, chatHistoryStore = historyStore)
      assertTrue(coordinator.loadModel("ModelA", LoadModelRequest()) is LoadModelOutcome.Success)

      // Wrong model key returns Conflict
      val wrongModel =
        coordinator.startChatTurn(
          request = ChatRequest(prompt = "Hi"),
          expectedModelName = "NonExistentModel",
          overrideHistoryPairs = emptyList(),
          persistToHistory = false,
        )
      assertTrue(wrongModel is StartChatOutcome.Conflict)

      // Stateless OpenAI call replays supplied pairs and creates zero saved chats
      val outcome =
        coordinator.startChatTurn(
          request = ChatRequest(prompt = "Follow up question", systemInstruction = "Be brief"),
          expectedModelName = "ModelA",
          overrideHistoryPairs = listOf("First question" to "First answer"),
          persistToHistory = false,
        )
      assertTrue(outcome is StartChatOutcome.StreamReady)
      val events = (outcome as StartChatOutcome.StreamReady).events.toList()
      assertTrue(events.any { it is ChatTurnEvent.Done })
      assertEquals(2, adapter.recordedChatResets.last().size)
      assertTrue(historyStore.listChats(limit = 50).chats.isEmpty())
    } finally {
      tmpDir.deleteRecursively()
    }
  }
}
