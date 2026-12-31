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

import android.content.Context
import android.os.PowerManager
import android.util.Log
import com.google.ai.edge.gallery.agent.AgentEvent
import com.google.ai.edge.gallery.agent.AgentExecutionContext
import com.google.ai.edge.gallery.agent.AgentRequest
import com.google.ai.edge.gallery.agent.AgentRuntimeConfig
import com.google.ai.edge.gallery.agent.AgentRuntimeExecutor
import com.google.ai.edge.gallery.agent.AiChatExecutor
import com.google.ai.edge.gallery.common.SystemPromptHelper
import com.google.ai.edge.gallery.data.Accelerator
import com.google.ai.edge.gallery.data.BuiltInTaskId
import com.google.ai.edge.gallery.data.ConfigKeys
import com.google.ai.edge.gallery.data.DEFAULT_TEMPERATURE
import com.google.ai.edge.gallery.data.DEFAULT_TOPK
import com.google.ai.edge.gallery.data.DEFAULT_TOPP
import com.google.ai.edge.gallery.runtime.EXTRA_CONTEXT_MAX_OUTPUT_TOKENS
import com.google.ai.edge.gallery.data.Model
import com.google.ai.edge.gallery.data.ModelDownloadStatusType
import com.google.ai.edge.gallery.data.SystemPromptRepository
import com.google.ai.edge.gallery.data.Task
import com.google.ai.edge.gallery.data.resetInitialization
import com.google.ai.edge.gallery.ui.llmchat.LlmChatModelHelper
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Message
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

private const val TAG = "AGServerRuntime"
private const val LOAD_TIMEOUT_MS = 110_000L
private const val CLEANUP_TIMEOUT_MS = 5_000L
private const val STOP_TURN_WAIT_MS = 2_500L
private const val CANCEL_DRAIN_WAIT_MS = 3_000L
private const val OPENAI_STATELESS_CHAT_ID = "__openai_stateless__"
internal const val MIN_ALLOWED_TOKENS = 128
internal const val MAX_ALLOWED_TOKENS = 4096

private fun safeLogInfo(message: String) {
  try {
    Log.i(TAG, message)
  } catch (_: Throwable) {}
}

private fun safeLogWarn(message: String) {
  try {
    Log.w(TAG, message)
  } catch (_: Throwable) {}
}

private fun safeLogError(message: String) {
  try {
    Log.e(TAG, message)
  } catch (_: Throwable) {}
}

enum class RuntimeLifecycleState {
  IDLE,
  LOADING,
  LOADED,
  UNLOADING,
  ERROR,
}

sealed interface LoadModelOutcome {
  data class Success(val response: LoadModelResponse) : LoadModelOutcome

  data class NotFound(val message: String) : LoadModelOutcome

  data class InvalidRequest(val message: String) : LoadModelOutcome

  data class Conflict(val message: String) : LoadModelOutcome

  data class PreflightRejected(
    val errorCode: String,
    val httpStatusCode: Int,
    val message: String,
    val runtime: ModelRuntimeResponse,
    val canForce: Boolean = false,
  ) : LoadModelOutcome

  data class Failure(
    val errorCode: String = "native_load_failed",
    val message: String,
    val runtime: ModelRuntimeResponse,
  ) : LoadModelOutcome
}

sealed interface UnloadModelOutcome {
  data class Success(val response: UnloadModelResponse) : UnloadModelOutcome

  data class Busy(
    val message: String,
    val runtime: ModelRuntimeResponse,
  ) : UnloadModelOutcome
}

sealed interface ChatTurnEvent {
  data class Started(val info: ChatStreamStartDto) : ChatTurnEvent

  data class Token(val data: ChatStreamTokenDto) : ChatTurnEvent

  data class Done(val info: ChatStreamDoneDto) : ChatTurnEvent

  data class Failed(val error: String, val message: String) : ChatTurnEvent
}

sealed interface StartChatOutcome {
  data class StreamReady(val events: Flow<ChatTurnEvent>, val cancel: () -> Unit) : StartChatOutcome

  data class InvalidRequest(val message: String) : StartChatOutcome

  data class Conflict(val message: String) : StartChatOutcome

  data class ThermalRejected(val message: String) : StartChatOutcome

  data class PromptTooLong(
    val estimatedTokens: Int,
    val limit: Int,
    val message: String,
  ) : StartChatOutcome
}

sealed interface ResetChatOutcome {
  data class Success(val response: ResetConversationResponse) : ResetChatOutcome

  data class InvalidRequest(val message: String) : ResetChatOutcome

  data class Conflict(val message: String) : ResetChatOutcome
}

internal interface HeadlessRuntimeAdapter {
  suspend fun ensureCatalogLoaded()

  fun findModel(modelKey: String): CatalogModelEntry?

  fun getTask(taskId: String): Task?

  suspend fun getDownloadStatus(model: Model): ModelDownloadStatusDto

  fun isModelFilePresent(model: Model): Boolean

  fun preflight(model: Model?, maxTokens: Int = recommendedMaxTokens()): LoadPreflightResult

  fun recommendedMaxTokens(): Int

  fun maxAllowedTokens(): Int = MAX_ALLOWED_TOKENS

  suspend fun resolveSystemPrompt(task: Task?): String

  suspend fun initializeChat(model: Model, taskId: String, systemPrompt: String): String?

  suspend fun initializePromptLab(model: Model, taskId: String, systemPrompt: String): String?

  suspend fun resetChatSession(
    model: Model,
    taskId: String,
    systemPrompt: String,
    initialMessages: List<Message> = emptyList(),
  )

  suspend fun resetPromptLabConversation(model: Model, systemPrompt: String)

  fun runChatTurn(model: Model, prompt: String, extraContext: Map<String, String>): Flow<AgentEvent>

  fun runPromptLabTurn(
    model: Model,
    prompt: String,
    extraContext: Map<String, String>,
    onToken: (String, Boolean, String?) -> Unit,
    onCancelled: () -> Unit,
    onError: (String) -> Unit,
  )

  fun interruptChat()

  fun interruptPromptLab(model: Model)

  suspend fun cleanUpChat(model: Model)

  suspend fun cleanUpPromptLab(model: Model)

  fun setLoadedModelState(state: LoadedModelState?)

  fun setBusyModelName(modelName: String?, replacementModelName: String? = null)
}

private class GalleryHeadlessRuntimeAdapter(
  private val context: Context,
  private val modelCatalog: ServerModelCatalog,
  private val downloadCoordinator: ServerDownloadCoordinator,
  private val healthMonitor: DeviceHealthMonitor,
  private val chatExecutor: AgentRuntimeExecutor,
  private val systemPromptRepository: SystemPromptRepository,
) : HeadlessRuntimeAdapter {
  override suspend fun ensureCatalogLoaded() {
    modelCatalog.ensureLoaded()
  }

  override fun findModel(modelKey: String): CatalogModelEntry? = modelCatalog.findModel(modelKey)

  override fun getTask(taskId: String): Task? = modelCatalog.getCustomTask(taskId)?.task

  override suspend fun getDownloadStatus(model: Model): ModelDownloadStatusDto =
    downloadCoordinator.getDownloadStatusDto(model)

  override fun isModelFilePresent(model: Model): Boolean = File(model.getPath(context)).exists()

  override fun preflight(model: Model?, maxTokens: Int): LoadPreflightResult =
    healthMonitor.currentPreflightSnapshot(model, maxTokens)

  override fun recommendedMaxTokens(): Int = healthMonitor.recommendedMaxTokens()

  override fun maxAllowedTokens(): Int = healthMonitor.maxAllowedTokens()

  override suspend fun resolveSystemPrompt(task: Task?): String {
    if (task == null) return ""
    return try {
      SystemPromptHelper.getEffectiveSystemPrompt(systemPromptRepository, task)
    } catch (e: Exception) {
      safeLogWarn("Failed to read custom system prompt for ${task.id}: ${e.message}")
      task.defaultSystemPrompt
    }
  }

  override suspend fun initializeChat(
    model: Model,
    taskId: String,
    systemPrompt: String,
  ): String? =
    withContext(Dispatchers.IO) {
      val done = CompletableDeferred<String>()
      val config =
        AgentRuntimeConfig(
          model = model,
          taskId = taskId,
          supportImage = false,
          supportAudio = false,
          systemInstruction = systemPrompt.takeIf { it.isNotBlank() },
        )
      try {
        chatExecutor.initialize(context = context, config = config) { error ->
          done.complete(error)
        }
        val err = done.await()
        err.takeIf { it.isNotBlank() }
      } catch (e: CancellationException) {
        throw e
      } catch (t: Throwable) {
        formatThrowableDetail(t, "Failed to initialize chat runtime")
      }
    }

  override suspend fun initializePromptLab(
    model: Model,
    taskId: String,
    systemPrompt: String,
  ): String? =
    withContext(Dispatchers.IO) {
      val done = CompletableDeferred<String>()
      val sysInstruction = systemPrompt.takeIf { it.isNotBlank() }?.let { Contents.of(it) }
      try {
        LlmChatModelHelper.initialize(
          context = context,
          model = model,
          taskId = taskId,
          supportImage = false,
          supportAudio = false,
          systemInstruction = sysInstruction,
          onDone = { error -> done.complete(error) },
        )
        val err = done.await()
        err.takeIf { it.isNotBlank() }
      } catch (e: CancellationException) {
        throw e
      } catch (t: Throwable) {
        formatThrowableDetail(t, "Failed to initialize prompt lab runtime")
      }
    }

  override suspend fun resetChatSession(
    model: Model,
    taskId: String,
    systemPrompt: String,
    initialMessages: List<Message>,
  ) {
    val config =
      AgentRuntimeConfig(
        model = model,
        taskId = taskId,
        supportImage = false,
        supportAudio = false,
        systemInstruction = systemPrompt.takeIf { it.isNotBlank() },
        initialMessages = initialMessages,
      )
    chatExecutor.resetSession(config)
  }

  override suspend fun resetPromptLabConversation(model: Model, systemPrompt: String) {
    withContext(Dispatchers.IO) {
      val sysInstruction = systemPrompt.takeIf { it.isNotBlank() }?.let { Contents.of(it) }
      LlmChatModelHelper.resetConversationOrThrow(
        model = model,
        supportImage = false,
        supportAudio = false,
        systemInstruction = sysInstruction,
      )
    }
  }

  override fun runChatTurn(
    model: Model,
    prompt: String,
    extraContext: Map<String, String>,
  ): Flow<AgentEvent> {
    val request =
      AgentRequest(
        query = prompt,
        metadata = mapOf(AgentRequest.LITERTLM_EXTRA_CONTEXT to extraContext),
      )
    return chatExecutor.executeStream(AgentExecutionContext(), request)
  }

  override fun runPromptLabTurn(
    model: Model,
    prompt: String,
    extraContext: Map<String, String>,
    onToken: (String, Boolean, String?) -> Unit,
    onCancelled: () -> Unit,
    onError: (String) -> Unit,
  ) {
    LlmChatModelHelper.runInference(
      model = model,
      input = prompt,
      resultListener = onToken,
      cleanUpListener = onCancelled,
      onError = onError,
      extraContext = extraContext,
    )
  }

  override fun interruptChat() {
    chatExecutor.interrupt()
  }

  override fun interruptPromptLab(model: Model) {
    LlmChatModelHelper.stopResponse(model)
  }

  override suspend fun cleanUpChat(model: Model) {
    cleanUpBounded(model) { onDone ->
      if (model.instance == null) {
        // Always clear activeSession inside DefaultAgentRuntimeExecutor without waiting on onDone,
        // because LlmChatModelHelper.cleanUp returns early without calling onDone when instance is null.
        chatExecutor.cleanUp {}
        onDone()
      } else {
        chatExecutor.cleanUp(onDone)
      }
    }
  }

  override suspend fun cleanUpPromptLab(model: Model) {
    cleanUpBounded(model) { onDone ->
      if (model.instance == null) {
        onDone()
      } else {
        LlmChatModelHelper.cleanUp(model = model, onDone = onDone)
      }
    }
  }

  private suspend fun cleanUpBounded(model: Model, invokeCleanUp: ((() -> Unit) -> Unit)) {
    val done = CompletableDeferred<Unit>()
    try {
      withContext(Dispatchers.IO) {
        invokeCleanUp {
          done.complete(Unit)
        }
        if (withTimeoutOrNull(CLEANUP_TIMEOUT_MS) { done.await() } == null) {
          safeLogWarn("Timed out waiting for cleanup of model '${model.name}'")
        }
      }
    } catch (t: Throwable) {
      safeLogWarn("Error during cleanup of model '${model.name}': ${t.message}")
    } finally {
      if (model.instance != null || model.initStatusFlow.value !is Model.InitializationStatus.Idle) {
        model.resetInitialization()
      }
    }
  }

  override fun setLoadedModelState(state: LoadedModelState?) {
    modelCatalog.setLoadedModelState(state)
  }

  override fun setBusyModelName(modelName: String?, replacementModelName: String?) {
    modelCatalog.setBusyRuntimeModelNames(setOfNotNull(modelName, replacementModelName))
  }
}

/**
 * Single owner of headless model loading, unloading, memory/thermal preflight checks, and active
 * runtime lifecycle state.
 */
@Singleton
class ServerRuntimeCoordinator
internal constructor(
  private val adapter: HeadlessRuntimeAdapter,
  private val loadTimeoutMs: Long = LOAD_TIMEOUT_MS,
  private val stopTurnWaitMs: Long = STOP_TURN_WAIT_MS,
  private val chatHistoryStore: ServerChatHistoryStore? = null,
) {
  @Inject
  constructor(
    @ApplicationContext context: Context,
    modelCatalog: ServerModelCatalog,
    downloadCoordinator: ServerDownloadCoordinator,
    healthMonitor: DeviceHealthMonitor,
    @AiChatExecutor chatExecutor: AgentRuntimeExecutor,
    systemPromptRepository: SystemPromptRepository,
    chatHistoryStore: ServerChatHistoryStore,
  ) : this(
    adapter =
      GalleryHeadlessRuntimeAdapter(
        context = context,
        modelCatalog = modelCatalog,
        downloadCoordinator = downloadCoordinator,
        healthMonitor = healthMonitor,
        chatExecutor = chatExecutor,
        systemPromptRepository = systemPromptRepository,
      ),
    loadTimeoutMs = LOAD_TIMEOUT_MS,
    stopTurnWaitMs = STOP_TURN_WAIT_MS,
    chatHistoryStore = chatHistoryStore,
  )

  private data class InternalRuntimeRecord(
    val state: RuntimeLifecycleState = RuntimeLifecycleState.IDLE,
    val model: Model? = null,
    val taskId: String? = null,
    val backend: String? = null,
    val maxTokens: Int? = null,
    val loadDurationMs: Long? = null,
    val loadWarning: String? = null,
    val loadPreflight: LoadPreflightResult? = null,
    val lastError: String? = null,
    val updatedAtMs: Long = System.currentTimeMillis(),
  )

  private data class AppliedConversationConfig(
    val chatId: String = "",
    val taskId: String,
    val systemPrompt: String,
    val temperature: Float,
    val topK: Int,
    val topP: Float,
    val maxTokens: Int,
  )

  private class ActiveTurnState(
    val model: Model,
    val taskId: String,
    val cancelled: AtomicBoolean = AtomicBoolean(false),
    val done: CompletableDeferred<Unit> = CompletableDeferred(),
    val eventChannel: Channel<ChatTurnEvent> = Channel(Channel.UNLIMITED),
  )

  private class InFlightNativeInit(
    val model: Model,
    val taskId: String,
    val deferred: Deferred<String?>,
    val shutdownRequested: AtomicBoolean = AtomicBoolean(false),
    val detachedAfterTimeout: AtomicBoolean = AtomicBoolean(false),
    val cleanedUp: AtomicBoolean = AtomicBoolean(false),
  )

  private val runtimeMutex = Mutex()
  private val inferenceMutex = Mutex()
  private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val recordRef = AtomicReference(InternalRuntimeRecord())
  private val appliedConfigRef = AtomicReference<AppliedConversationConfig?>(null)
  private val activeTurnRef = AtomicReference<ActiveTurnState?>(null)
  private val activeInitRef = AtomicReference<InFlightNativeInit?>(null)
  private val activeInstanceCleanupGuard = AtomicReference<AtomicBoolean?>(null)
  private val serviceActive = AtomicBoolean(true)

  private val _stateFlow = MutableStateFlow(RuntimeLifecycleState.IDLE)
  val stateFlow: StateFlow<RuntimeLifecycleState> = _stateFlow.asStateFlow()

  fun start() {
    serviceActive.set(true)
  }

  /**
   * Schedules asynchronous unload / abandoned-init cleanup on [scope] without blocking Android's
   * main thread inside `Service.onDestroy()`.
   *
   * Note: if an in-flight native `Engine.initialize()` JNI call is still executing when the OS
   * kills the process, in-process cleanup cannot interrupt that JNI call; if the process remains
   * alive, deferred post-init cleanup releases the engine once native initialization returns.
   */
  fun requestShutdown() {
    serviceActive.set(false)
    activeInitRef.get()?.shutdownRequested?.set(true)
    activeTurnRef.get()?.let { interruptTurn(it) }
    scope.launch {
      try {
        unloadAfterShutdown()
      } catch (t: Throwable) {
        safeLogWarn("Error unloading active model during async shutdown: ${t.message}")
      }
    }
  }

  private suspend fun unloadAfterShutdown() {
    runtimeMutex.withLock {
      if (!serviceActive.get() && recordRef.get().model != null) {
        performUnloadActiveModelLocked()
      }
    }
  }

  fun getRuntimeResponse(
    forModel: Model? = null,
    estimateMaxTokens: Int? = null,
  ): ModelRuntimeResponse {
    val rec = recordRef.get()
    val effectiveEstimateTokens =
      estimateMaxTokens ?: rec.maxTokens ?: adapter.recommendedMaxTokens()
    val isSameLoadedModel =
      rec.state == RuntimeLifecycleState.LOADED && (forModel == null || forModel.name == rec.model?.name)
    val preflightTarget =
      if (isSameLoadedModel) {
        null
      } else {
        forModel ?: rec.model
      }
    val rawPreflight = adapter.preflight(preflightTarget, effectiveEstimateTokens)
    val loadedPreflight = if (isSameLoadedModel) rec.loadPreflight else null
    val preflight =
      if (loadedPreflight != null) {
        rawPreflight.copy(
          canLoad = true,
          estimatedRequiredMb = loadedPreflight.estimatedRequiredMb,
          modelFileSizeMb = loadedPreflight.modelFileSizeMb,
          modelWeightsEstimateMb = loadedPreflight.modelWeightsEstimateMb,
          kvCacheEstimateMb = loadedPreflight.kvCacheEstimateMb,
          runtimeOverheadMb = loadedPreflight.runtimeOverheadMb,
          estimateMaxTokens = loadedPreflight.estimateMaxTokens,
          reason = null,
        )
      } else {
        rawPreflight
      }
    val mergedWarning =
      listOfNotNull(rec.loadWarning?.takeIf { it.isNotBlank() }, preflight.warning?.takeIf { it.isNotBlank() })
        .distinct()
        .joinToString(" ")
        .takeIf { it.isNotBlank() }
    val preflightDto =
      if (mergedWarning != preflight.warning) {
        preflight.copy(warning = mergedWarning).toDto()
      } else {
        preflight.toDto()
      }
    return ModelRuntimeResponse(
      state = rec.state.name,
      modelName = rec.model?.name,
      taskId = rec.taskId,
      backend = rec.backend,
      maxTokens = rec.maxTokens,
      loadDurationMs = rec.loadDurationMs,
      supportImage = false,
      supportAudio = false,
      preflight = preflightDto,
      lastError = rec.lastError,
      updatedAtMs = rec.updatedAtMs,
    )
  }

  suspend fun loadModel(modelKey: String, request: LoadModelRequest): LoadModelOutcome {
    return scope.async {
      loadModelSerialized(modelKey, request)
    }.await()
  }

  suspend fun unloadModel(): UnloadModelOutcome {
    return scope.async {
      unloadModelInternal()
    }.await()
  }

  private suspend fun loadModelSerialized(
    modelKey: String,
    request: LoadModelRequest,
  ): LoadModelOutcome =
    runtimeMutex.withLock {
      if (!serviceActive.get()) {
        return@withLock LoadModelOutcome.Conflict("Server service is shutting down.")
      }
      val orphanedInit = activeInitRef.get()
      if (orphanedInit != null && orphanedInit.deferred.isActive) {
        return@withLock LoadModelOutcome.Conflict(
          "Previous initialization of '${orphanedInit.model.name}' is still finishing cleanup in native runtime. Please retry shortly."
        )
      }

      adapter.ensureCatalogLoaded()
      val entry =
        adapter.findModel(modelKey)
          ?: return@withLock LoadModelOutcome.NotFound("Model '$modelKey' was not found in catalog.")
      val model = entry.model

      val effectiveTaskId =
        request.taskId?.trim()?.takeIf { it.isNotEmpty() }
          ?: entry.taskIds.firstOrNull { it in ServerModelCatalog.SUPPORTED_TASK_IDS }
      if (effectiveTaskId == null || effectiveTaskId !in ServerModelCatalog.SUPPORTED_TASK_IDS) {
        return@withLock LoadModelOutcome.InvalidRequest(
          "Task '$effectiveTaskId' is not supported in headless v1 (only llm_chat and llm_prompt_lab)."
        )
      }
      if (effectiveTaskId !in entry.taskIds) {
        return@withLock LoadModelOutcome.InvalidRequest(
          "Model '${model.name}' does not support task '$effectiveTaskId'."
        )
      }

      if (request.maxTokens != null && request.maxTokens < MIN_ALLOWED_TOKENS) {
        return@withLock LoadModelOutcome.InvalidRequest(
          "maxTokens must be at least $MIN_ALLOWED_TOKENS."
        )
      }
      val recommendedDefault =
        adapter.recommendedMaxTokens().coerceIn(MIN_ALLOWED_TOKENS, MAX_ALLOWED_TOKENS)
      val deviceCeiling =
        adapter.maxAllowedTokens().coerceIn(recommendedDefault, MAX_ALLOWED_TOKENS)
      val requestedMaxTokens = request.maxTokens
      val clampWarning =
        if (requestedMaxTokens != null && requestedMaxTokens > deviceCeiling) {
          "Requested maxTokens ($requestedMaxTokens) exceeds device ceiling ($deviceCeiling); clamped to $deviceCeiling."
        } else {
          null
        }
      val targetMaxTokens = (requestedMaxTokens ?: recommendedDefault).coerceAtMost(deviceCeiling)

      val current = recordRef.get()
      if (
        current.state == RuntimeLifecycleState.LOADED &&
          current.model?.name == model.name &&
          current.taskId == effectiveTaskId &&
          current.maxTokens == targetMaxTokens
      ) {
        val rt = getRuntimeResponse(model, targetMaxTokens)
        val loadWarnings = listOfNotNull(clampWarning, rt.preflight.warning)
        val response =
          LoadModelResponse(
            loaded = true,
            runtime = rt,
            message = "Model '${model.name}' is already loaded.",
            warning = loadWarnings.firstOrNull(),
            warnings = loadWarnings,
          )
        return@withLock LoadModelOutcome.Success(response)
      }

      val loadedModel = current.model?.takeIf { current.state == RuntimeLifecycleState.LOADED }
      if (loadedModel != null && !request.forceUnloadExisting) {
        return@withLock LoadModelOutcome.Conflict(
          "Model '${loadedModel.name}' is already loaded. Unload it first or set forceUnloadExisting=true."
        )
      }

      // Protect both models from deletion while checking the replacement and unloading the active model.
      adapter.setBusyModelName(loadedModel?.name ?: model.name, model.name)
      var keepBusyOnExit = false
      try {
        val dlStatus = adapter.getDownloadStatus(model)
        if (
          dlStatus.status == ModelDownloadStatusType.IN_PROGRESS.name ||
            dlStatus.status == ModelDownloadStatusType.UNZIPPING.name
        ) {
          return@withLock LoadModelOutcome.Conflict(
            "Model '${model.name}' is currently downloading."
          )
        }
        if (dlStatus.status != ModelDownloadStatusType.SUCCEEDED.name) {
          return@withLock LoadModelOutcome.Conflict(
            "Model '${model.name}' is not downloaded yet (status=${dlStatus.status})."
          )
        }
        if (!adapter.isModelFilePresent(model)) {
          return@withLock LoadModelOutcome.Conflict(
            "Model '${model.name}' file is missing on disk; please re-download."
          )
        }

        if (loadedModel != null) {
          val unloadOutcome = performUnloadActiveModelLocked(replacementModelName = model.name)
          if (unloadOutcome is UnloadModelOutcome.Busy) {
            return@withLock LoadModelOutcome.Conflict(unloadOutcome.message)
          }
        }

        // Evaluate memory and thermal preflight ONLY after any previously loaded model was freed.
        val preflight = adapter.preflight(model, targetMaxTokens)
        var effectiveLoadWarning = preflight.warning
        if (!preflight.canLoad) {
          val isThermal = preflight.thermalStatusCode >= PowerManager.THERMAL_STATUS_CRITICAL
          if (!isThermal && request.force) {
            val overrideWarn =
              "low memory, expect slowness (forced load override: ${preflight.reason ?: "insufficient RAM"})"
            effectiveLoadWarning =
              listOfNotNull(overrideWarn, preflight.warning)
                .distinct()
                .joinToString(" ")
            safeLogWarn("Bypassing RAM preflight guard via force=true for '${model.name}': ${preflight.reason}")
          } else {
            val (errorCode, httpCode) =
              if (isThermal) {
                "thermal_throttling" to 503
              } else {
                "insufficient_ram" to 507
              }
            val reason = preflight.reason ?: "Device preflight check rejected model load."
            val next =
              InternalRuntimeRecord(
                state = RuntimeLifecycleState.IDLE,
                model = null,
                taskId = null,
                backend = null,
                maxTokens = null,
                loadDurationMs = null,
                loadWarning = null,
                lastError = reason,
                updatedAtMs = System.currentTimeMillis(),
              )
            publishRecord(next, busyModelName = null, loadedState = null)
            return@withLock LoadModelOutcome.PreflightRejected(
              errorCode = errorCode,
              httpStatusCode = httpCode,
              message = reason,
              runtime = getRuntimeResponse(model, targetMaxTokens),
              canForce = !isThermal,
            )
          }
        }

        val backendLabel = Accelerator.CPU.label
        val initialTemp = (model.configValues[ConfigKeys.TEMPERATURE.label] as? Number)?.toFloat() ?: DEFAULT_TEMPERATURE
        val initialTopK = (model.configValues[ConfigKeys.TOPK.label] as? Number)?.toInt() ?: DEFAULT_TOPK
        val initialTopP = (model.configValues[ConfigKeys.TOPP.label] as? Number)?.toFloat() ?: DEFAULT_TOPP
        val updatedConfigs = model.configValues.toMutableMap()
        updatedConfigs[ConfigKeys.ACCELERATOR.label] = backendLabel
        updatedConfigs[ConfigKeys.MAX_TOKENS.label] = targetMaxTokens
        updatedConfigs[ConfigKeys.TEMPERATURE.label] = initialTemp
        updatedConfigs[ConfigKeys.TOPK.label] = initialTopK
        updatedConfigs[ConfigKeys.TOPP.label] = initialTopP
        model.configValues = updatedConfigs

        publishRecord(
          InternalRuntimeRecord(
            state = RuntimeLifecycleState.LOADING,
            model = model,
            taskId = effectiveTaskId,
            backend = backendLabel,
            maxTokens = targetMaxTokens,
            loadDurationMs = null,
            lastError = null,
            updatedAtMs = System.currentTimeMillis(),
          ),
          busyModelName = model.name,
          loadedState = null,
        )

        val task = adapter.getTask(effectiveTaskId)
        val systemPrompt = adapter.resolveSystemPrompt(task)
        val startMs = System.currentTimeMillis()
        var initError: String? = null
        var abandonedDueToTimeout = false

        val inFlightDeferred =
          scope.async {
            try {
              when (effectiveTaskId) {
                BuiltInTaskId.LLM_CHAT ->
                  adapter.initializeChat(
                    model = model,
                    taskId = effectiveTaskId,
                    systemPrompt = systemPrompt,
                  )
                BuiltInTaskId.LLM_PROMPT_LAB ->
                  adapter.initializePromptLab(
                    model = model,
                    taskId = effectiveTaskId,
                    systemPrompt = systemPrompt,
                  )
                else -> "Unsupported task '$effectiveTaskId'"
              }
            } catch (e: CancellationException) {
              throw e
            } catch (t: Throwable) {
              formatThrowableDetail(t, "Unexpected failure loading model")
            }
          }
        val inFlight =
          InFlightNativeInit(
            model = model,
            taskId = effectiveTaskId,
            deferred = inFlightDeferred,
          )
        activeInitRef.set(inFlight)

        // Ensure any native init abandoned due to timeout cleans up once after JNI returns.
        inFlightDeferred.invokeOnCompletion {
          if (inFlight.detachedAfterTimeout.get() && inFlight.cleanedUp.compareAndSet(false, true)) {
            scope.launch {
              runtimeMutex.withLock {
                cleanupByTask(model, effectiveTaskId)
                if (activeInitRef.compareAndSet(inFlight, null)) {
                  if (recordRef.get().model == null) {
                    adapter.setBusyModelName(null)
                  }
                }
              }
            }
          }
        }

        try {
          initError =
            withTimeout(loadTimeoutMs) {
              inFlightDeferred.await()
            }
        } catch (_: TimeoutCancellationException) {
          abandonedDueToTimeout = true
          initError = "Timed out loading model '${model.name}' after ${loadTimeoutMs / 1000}s."
        } catch (t: Throwable) {
          initError = t.message ?: "Unexpected failure loading model (${t.javaClass.simpleName})."
        }

        // If native JNI is still executing after timeout/shutdown, defer cleanup to invokeOnCompletion
        // so we do not double-clean or run cleanUp before Engine.initialize() returns.
        if (abandonedDueToTimeout && inFlightDeferred.isActive) {
          inFlight.detachedAfterTimeout.set(true)
          if (!inFlightDeferred.isActive && inFlight.cleanedUp.compareAndSet(false, true)) {
            withContext(NonCancellable) {
              cleanupByTask(model, effectiveTaskId)
            }
            activeInitRef.compareAndSet(inFlight, null)
            publishRecord(
              InternalRuntimeRecord(
                state = RuntimeLifecycleState.ERROR,
                lastError = initError,
                updatedAtMs = System.currentTimeMillis(),
              ),
              busyModelName = null,
              loadedState = null,
            )
            return@withLock LoadModelOutcome.Failure(
              message = initError ?: "Timed out waiting for model initialization.",
              runtime = getRuntimeResponse(model),
            )
          }
          keepBusyOnExit = true
          val errMessage = initError ?: "Timed out waiting for model initialization."
          safeLogError("Model '${model.name}' load timed out while native init was still active")
          publishRecord(
            InternalRuntimeRecord(
              state = RuntimeLifecycleState.ERROR,
              model = null,
              taskId = null,
              backend = null,
              maxTokens = null,
              loadDurationMs = null,
              lastError = errMessage,
              updatedAtMs = System.currentTimeMillis(),
            ),
            busyModelName = model.name,
            loadedState = null,
          )
          return@withLock LoadModelOutcome.Failure(
            message = errMessage,
            runtime = getRuntimeResponse(model),
          )
        }

        // Native init completed before we released the lock.
        activeInitRef.compareAndSet(inFlight, null)

        if (!serviceActive.get() || inFlight.shutdownRequested.get()) {
          if (inFlight.cleanedUp.compareAndSet(false, true)) {
            withContext(NonCancellable) {
              cleanupByTask(model, effectiveTaskId)
            }
          }
          val msg = "Model load discarded because service is shutting down."
          publishRecord(
            InternalRuntimeRecord(
              state = RuntimeLifecycleState.IDLE,
              lastError = msg,
              updatedAtMs = System.currentTimeMillis(),
            ),
            busyModelName = null,
            loadedState = null,
          )
          return@withLock LoadModelOutcome.Failure(
            message = msg,
            runtime = getRuntimeResponse(model),
          )
        }

        if (initError == null && model.instance == null) {
          initError = "Model runtime reported success without an active engine instance."
        }

        if (initError != null) {
          if (inFlight.cleanedUp.compareAndSet(false, true)) {
            withContext(NonCancellable) {
              cleanupByTask(model, effectiveTaskId)
            }
          }
          val errMessage = initError ?: "Model initialization failed."
          safeLogError("Failed to load model '${model.name}' ($effectiveTaskId): $errMessage")
          publishRecord(
            InternalRuntimeRecord(
              state = RuntimeLifecycleState.ERROR,
              model = null,
              taskId = null,
              backend = null,
              maxTokens = null,
              loadDurationMs = null,
              lastError = errMessage,
              updatedAtMs = System.currentTimeMillis(),
            ),
            busyModelName = null,
            loadedState = null,
          )
          return@withLock LoadModelOutcome.Failure(
            errorCode = classifyNativeLoadError(errMessage),
            message = errMessage,
            runtime = getRuntimeResponse(model, targetMaxTokens),
          )
        }

        val durationMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
        activeInstanceCleanupGuard.set(AtomicBoolean(false))
        appliedConfigRef.set(
          AppliedConversationConfig(
            taskId = effectiveTaskId,
            systemPrompt = systemPrompt.trim(),
            temperature = initialTemp,
            topK = initialTopK,
            topP = initialTopP,
            maxTokens = targetMaxTokens,
          )
        )
        keepBusyOnExit = true
        publishRecord(
          InternalRuntimeRecord(
            state = RuntimeLifecycleState.LOADED,
            model = model,
            taskId = effectiveTaskId,
            backend = backendLabel,
            maxTokens = targetMaxTokens,
            loadDurationMs = durationMs,
            loadWarning = effectiveLoadWarning,
            loadPreflight = preflight,
            lastError = null,
            updatedAtMs = System.currentTimeMillis(),
          ),
          busyModelName = model.name,
          loadedState = LoadedModelState(model = model, taskId = effectiveTaskId),
        )
        safeLogInfo(
          "Loaded model '${model.name}' (task=$effectiveTaskId, backend=$backendLabel, maxTokens=$targetMaxTokens, duration=${durationMs}ms)"
        )

        val runtimeResponse = getRuntimeResponse(model, targetMaxTokens)
        val loadWarnings = listOfNotNull(clampWarning, runtimeResponse.preflight.warning)
        LoadModelOutcome.Success(
          LoadModelResponse(
            loaded = true,
            runtime = runtimeResponse,
            message = "Loaded '${model.name}' for $effectiveTaskId ($backendLabel).",
            warning = loadWarnings.firstOrNull(),
            warnings = loadWarnings,
          )
        )
      } finally {
        if (!keepBusyOnExit && activeInitRef.get()?.deferred?.isActive != true) {
          adapter.setBusyModelName(recordRef.get().model?.name)
        }
      }
    }

  private suspend fun unloadModelInternal(): UnloadModelOutcome =
    runtimeMutex.withLock {
      val previous = recordRef.get()
      val prevName = previous.model?.name
      if (previous.model == null && previous.state != RuntimeLifecycleState.LOADED) {
        val activeInit = activeInitRef.get()
        publishRecord(
          InternalRuntimeRecord(
            state =
              if (previous.state == RuntimeLifecycleState.ERROR) {
                RuntimeLifecycleState.ERROR
              } else {
                RuntimeLifecycleState.IDLE
              },
            lastError = previous.lastError,
            updatedAtMs = System.currentTimeMillis(),
          ),
          busyModelName = activeInit?.takeIf { it.deferred.isActive }?.model?.name,
          loadedState = null,
        )
        return@withLock UnloadModelOutcome.Success(
          UnloadModelResponse(
            unloaded = false,
            previousModelName = null,
            runtime = getRuntimeResponse(null),
            message = "No model is currently loaded.",
          )
        )
      }

      performUnloadActiveModelLocked()
    }

  suspend fun startChatTurn(request: ChatRequest): StartChatOutcome =
    startChatTurn(
      request = request,
      expectedModelName = null,
      overrideHistoryPairs = null,
      persistToHistory = true,
    )

  suspend fun startChatTurn(
    request: ChatRequest,
    expectedModelName: String? = null,
    overrideHistoryPairs: List<Pair<String, String>>? = null,
    persistToHistory: Boolean = true,
  ): StartChatOutcome {
    // Wait up to 3s for a cancelled/winding-down turn to finish releasing native resources
    // before returning 409 Conflict. Active (non-cancelled) turns still fail fast with 409.
    val deadlineMs = System.currentTimeMillis() + CANCEL_DRAIN_WAIT_MS
    while (true) {
      val existing = activeTurnRef.get() ?: break
      if (!existing.cancelled.get()) break
      val remaining = deadlineMs - System.currentTimeMillis()
      if (remaining <= 0L) break
      val finished = withTimeoutOrNull(remaining) {
        existing.done.await()
        true
      } ?: false
      if (!finished) break
    }
    return runtimeMutex.withLock {
      if (!serviceActive.get()) {
        return@withLock StartChatOutcome.Conflict("Server service is shutting down.")
      }
      val prompt = request.prompt
      if (prompt.isBlank()) {
        return@withLock StartChatOutcome.InvalidRequest("Prompt must not be empty.")
      }

      val active = recordRef.get()
      val model = active.model
      if (active.state != RuntimeLifecycleState.LOADED || model == null) {
        return@withLock StartChatOutcome.Conflict(
          "No model is currently loaded (state=${active.state.name}). Load a model first."
        )
      }

      val requestedModelKey = expectedModelName?.trim()?.takeIf { it.isNotEmpty() }
      if (requestedModelKey != null) {
        val requestedEntry = adapter.findModel(requestedModelKey)
        val matchesLoaded =
          model.name.equals(requestedModelKey, ignoreCase = true) ||
            model.normalizedName.equals(requestedModelKey, ignoreCase = true) ||
            requestedEntry?.model?.name == model.name
        if (!matchesLoaded) {
          return@withLock StartChatOutcome.Conflict(
            "Requested model '$requestedModelKey' is not loaded (active model: '${model.name}'). Load it first via POST /api/models/{name}/load."
          )
        }
      }

      if (activeTurnRef.get() != null) {
        return@withLock StartChatOutcome.Conflict(
          "Another generation is currently active. Stop it or wait for completion."
        )
      }

      val loadedTaskId = active.taskId ?: BuiltInTaskId.LLM_CHAT
      val effectiveTaskId =
        request.taskId?.trim()?.takeIf { it.isNotEmpty() } ?: loadedTaskId
      if (effectiveTaskId !in ServerModelCatalog.SUPPORTED_TASK_IDS) {
        return@withLock StartChatOutcome.InvalidRequest(
          "Task '$effectiveTaskId' is not supported in headless mode."
        )
      }
      if (loadedTaskId == BuiltInTaskId.LLM_PROMPT_LAB && effectiveTaskId == BuiltInTaskId.LLM_CHAT) {
        return@withLock StartChatOutcome.Conflict(
          "Model '${model.name}' was loaded for 'llm_prompt_lab'; reload it for 'llm_chat' to use multi-turn chat."
        )
      }
      val catalogEntry = adapter.findModel(model.name)
      if (catalogEntry != null && effectiveTaskId !in catalogEntry.taskIds) {
        return@withLock StartChatOutcome.InvalidRequest(
          "Model '${model.name}' does not support task '$effectiveTaskId'."
        )
      }

      val loadedMaxTokens = active.maxTokens ?: adapter.recommendedMaxTokens()
      val deviceCeiling = adapter.maxAllowedTokens().coerceIn(MIN_ALLOWED_TOKENS, MAX_ALLOWED_TOKENS)
      val chatMaxCeiling = minOf(loadedMaxTokens, deviceCeiling).coerceAtLeast(MIN_ALLOWED_TOKENS)
      val validatedParams =
        validateSamplerParams(
          model = model,
          loadedMaxTokens = loadedMaxTokens,
          temperature = request.temperature,
          topK = request.topK,
          topP = request.topP,
          maxTokens = request.maxTokens,
        ) ?: return@withLock StartChatOutcome.InvalidRequest(
          "Invalid sampler configuration. Check temperature (0..2), topK (1..128), topP (0..1], or maxTokens ($MIN_ALLOWED_TOKENS..$chatMaxCeiling)."
        )

      val previousConfig = appliedConfigRef.get()
      val resolvedSystemPrompt =
        when {
          request.systemInstruction != null -> request.systemInstruction.trim()
          persistToHistory && previousConfig != null && previousConfig.taskId == effectiveTaskId ->
            previousConfig.systemPrompt
          else -> adapter.resolveSystemPrompt(adapter.getTask(effectiveTaskId)).trim()
        }

      val estimatedHistoryTokens =
        overrideHistoryPairs?.sumOf { (userText, assistantText) ->
          estimatePromptTokens(userText) + estimatePromptTokens(assistantText)
        } ?: 0
      val estimatedSystemTokens =
        if (overrideHistoryPairs != null) estimatePromptTokens(resolvedSystemPrompt) else 0
      val estimatedPromptTokens =
        estimatePromptTokens(prompt) + estimatedHistoryTokens + estimatedSystemTokens
      if (estimatedPromptTokens >= loadedMaxTokens) {
        return@withLock StartChatOutcome.PromptTooLong(
          estimatedTokens = estimatedPromptTokens,
          limit = loadedMaxTokens,
          message =
            "Prompt is too long (~$estimatedPromptTokens estimated tokens; loaded maxTokens limit is $loadedMaxTokens).",
        )
      }

      val preflight = adapter.preflight(null)
      if (preflight.thermalStatusCode >= PowerManager.THERMAL_STATUS_CRITICAL) {
        return@withLock StartChatOutcome.ThermalRejected(
          "Device is thermally throttled (${preflight.thermalStatus}). Let it cool down before generating."
        )
      }

      val turnState = ActiveTurnState(model = model, taskId = effectiveTaskId)
      if (!activeTurnRef.compareAndSet(null, turnState)) {
        return@withLock StartChatOutcome.Conflict(
          "Previous generation is still active or stopping in native runtime. Wait for it to finish."
        )
      }

      val resolvedChatId =
        if (persistToHistory) {
          chatHistoryStore?.recordUserMessage(
            chatId = request.chatId,
            prompt = prompt,
            modelId = model.name,
            taskId = effectiveTaskId,
            systemPrompt = resolvedSystemPrompt,
            settings =
              ChatSettingsDto(
                temperature = validatedParams.temperature,
                topK = validatedParams.topK,
                topP = validatedParams.topP,
                maxTokens = validatedParams.maxTokens,
              ),
          )?.first?.id ?: request.chatId.orEmpty()
        } else {
          ""
        }

      launchChatTurnWorker(
        turnState = turnState,
        chatId = resolvedChatId,
        model = model,
        effectiveTaskId = effectiveTaskId,
        prompt = prompt,
        systemPrompt = resolvedSystemPrompt,
        temperature = validatedParams.temperature,
        topK = validatedParams.topK,
        topP = validatedParams.topP,
        maxTokens = validatedParams.maxTokens,
        enableThinking = request.enableThinking,
        explicitReset = request.resetConversation,
        overrideHistoryPairs = overrideHistoryPairs,
        persistToHistory = persistToHistory,
      )

      StartChatOutcome.StreamReady(turnState.eventChannel.consumeAsFlow()) { interruptTurn(turnState) }
    }
  }

  suspend fun stopGeneration(): StopChatResponse {
    val activeTurn = activeTurnRef.get()
    if (activeTurn == null) {
      return StopChatResponse(
        stopped = false,
        message = "No generation is currently active.",
      )
    }
    interruptTurn(activeTurn)
    val finished =
      withTimeoutOrNull(stopTurnWaitMs) {
        activeTurn.done.await()
        true
      } ?: false
    return if (finished) {
      StopChatResponse(
        stopped = true,
        message = "Interrupted generation for '${activeTurn.model.name}'.",
      )
    } else {
      StopChatResponse(
        stopped = false,
        message = "Stop requested for '${activeTurn.model.name}', but native inference is still finishing.",
      )
    }
  }

  suspend fun resetConversation(request: ResetConversationRequest): ResetChatOutcome =
    runtimeMutex.withLock {
      val active = recordRef.get()
      val model = active.model
      if (active.state != RuntimeLifecycleState.LOADED || model == null) {
        return@withLock ResetChatOutcome.Conflict(
          "Cannot reset conversation because no model is currently loaded."
        )
      }
      if (activeTurnRef.get() != null) {
        return@withLock ResetChatOutcome.Conflict(
          "Cannot reset conversation while generation is in progress. Stop generation first."
        )
      }

      val loadedTaskId = active.taskId ?: BuiltInTaskId.LLM_CHAT
      val effectiveTaskId =
        request.taskId?.trim()?.takeIf { it.isNotEmpty() } ?: loadedTaskId
      if (effectiveTaskId !in ServerModelCatalog.SUPPORTED_TASK_IDS) {
        return@withLock ResetChatOutcome.InvalidRequest(
          "Task '$effectiveTaskId' is not supported in headless mode."
        )
      }
      if (loadedTaskId == BuiltInTaskId.LLM_PROMPT_LAB && effectiveTaskId == BuiltInTaskId.LLM_CHAT) {
        return@withLock ResetChatOutcome.Conflict(
          "Model '${model.name}' was loaded for 'llm_prompt_lab'; reload it for 'llm_chat' to reset multi-turn chat."
        )
      }

      val loadedMaxTokens = active.maxTokens ?: adapter.recommendedMaxTokens()
      val deviceCeiling = adapter.maxAllowedTokens().coerceIn(MIN_ALLOWED_TOKENS, MAX_ALLOWED_TOKENS)
      val resetMaxCeiling = minOf(loadedMaxTokens, deviceCeiling).coerceAtLeast(MIN_ALLOWED_TOKENS)
      val validatedParams =
        validateSamplerParams(
          model = model,
          loadedMaxTokens = loadedMaxTokens,
          temperature = request.temperature,
          topK = request.topK,
          topP = request.topP,
          maxTokens = request.maxTokens,
        ) ?: return@withLock ResetChatOutcome.InvalidRequest(
          "Invalid sampler configuration. Check temperature (0..2), topK (1..128), topP (0..1], or maxTokens ($MIN_ALLOWED_TOKENS..$resetMaxCeiling)."
        )

      val previousConfig = appliedConfigRef.get()
      val resolvedSystemPrompt =
        when {
          request.systemInstruction != null -> request.systemInstruction.trim()
          previousConfig != null && previousConfig.taskId == effectiveTaskId -> previousConfig.systemPrompt
          else -> adapter.resolveSystemPrompt(adapter.getTask(effectiveTaskId)).trim()
        }

      inferenceMutex.withLock {
        val currentCheck = recordRef.get()
        if (currentCheck.state != RuntimeLifecycleState.LOADED || currentCheck.model !== model) {
          return@withLock ResetChatOutcome.Conflict("Model is no longer loaded.")
        }
        applySamplerConfigToModel(
          model = model,
          temperature = validatedParams.temperature,
          topK = validatedParams.topK,
          topP = validatedParams.topP,
          maxTokens = validatedParams.maxTokens,
        )
        if (effectiveTaskId == BuiltInTaskId.LLM_PROMPT_LAB) {
          adapter.resetPromptLabConversation(model, resolvedSystemPrompt)
        } else {
          adapter.resetChatSession(model, effectiveTaskId, resolvedSystemPrompt)
        }
        appliedConfigRef.set(
          AppliedConversationConfig(
            taskId = effectiveTaskId,
            systemPrompt = resolvedSystemPrompt,
            temperature = validatedParams.temperature,
            topK = validatedParams.topK,
            topP = validatedParams.topP,
            maxTokens = validatedParams.maxTokens,
          )
        )
      }

      ResetChatOutcome.Success(
        ResetConversationResponse(
          reset = true,
          modelName = model.name,
          taskId = effectiveTaskId,
          message = "Conversation reset for '${model.name}' ($effectiveTaskId).",
        )
      )
    }

  private data class ValidatedSamplerParams(
    val temperature: Float,
    val topK: Int,
    val topP: Float,
    val maxTokens: Int,
  )

  private fun validateSamplerParams(
    model: Model,
    loadedMaxTokens: Int,
    temperature: Float?,
    topK: Int?,
    topP: Float?,
    maxTokens: Int?,
  ): ValidatedSamplerParams? {
    val currentTemp = (model.configValues[ConfigKeys.TEMPERATURE.label] as? Number)?.toFloat() ?: DEFAULT_TEMPERATURE
    val currentTopK = (model.configValues[ConfigKeys.TOPK.label] as? Number)?.toInt() ?: DEFAULT_TOPK
    val currentTopP = (model.configValues[ConfigKeys.TOPP.label] as? Number)?.toFloat() ?: DEFAULT_TOPP

    val effTemp = temperature ?: currentTemp
    val effTopK = topK ?: currentTopK
    val effTopP = topP ?: currentTopP
    if (effTemp < 0.0f || effTemp > 2.0f || effTopK < 1 || effTopK > 128 || effTopP <= 0.0f || effTopP > 1.0f) {
      return null
    }
    val deviceMax = adapter.maxAllowedTokens().coerceIn(MIN_ALLOWED_TOKENS, MAX_ALLOWED_TOKENS)
    val ceiling = minOf(loadedMaxTokens, deviceMax).coerceAtLeast(MIN_ALLOWED_TOKENS)
    if (maxTokens != null && (maxTokens < MIN_ALLOWED_TOKENS || maxTokens > ceiling)) {
      return null
    }
    val effMaxTokens = maxTokens ?: ceiling

    return ValidatedSamplerParams(
      temperature = effTemp,
      topK = effTopK,
      topP = effTopP,
      maxTokens = effMaxTokens,
    )
  }

  private fun applySamplerConfigToModel(
    model: Model,
    temperature: Float,
    topK: Int,
    topP: Float,
    maxTokens: Int,
  ) {
    val updated = model.configValues.toMutableMap()
    updated[ConfigKeys.TEMPERATURE.label] = temperature
    updated[ConfigKeys.TOPK.label] = topK
    updated[ConfigKeys.TOPP.label] = topP
    updated[ConfigKeys.MAX_TOKENS.label] = maxTokens
    model.configValues = updated
  }

  private fun interruptTurn(turn: ActiveTurnState) {
    // Native interrupt is shared by turns. Keep it ordered with this turn releasing ownership.
    synchronized(turn) {
      if (activeTurnRef.get() !== turn || !turn.cancelled.compareAndSet(false, true)) return
      try {
        if (turn.taskId == BuiltInTaskId.LLM_PROMPT_LAB) {
          adapter.interruptPromptLab(turn.model)
        } else {
          adapter.interruptChat()
        }
      } catch (t: Throwable) {
        safeLogWarn("Failed to interrupt active turn: ${t.message}")
      }
    }
  }

  /**
   * Executes inference on coordinator-owned [scope] rather than the HTTP SSE coroutine so native
   * execution ownership (`inferenceMutex` and `activeTurnRef`) is never released prematurely on
   * client disconnect, stop timeout, or unload timeout.
   */
  internal fun estimatePromptTokens(text: String): Int {
    if (text.isBlank()) return 0
    var pieceCount = 0
    var inAsciiWord = false
    for (ch in text) {
      val isAsciiAlnum = (ch in 'a'..'z') || (ch in 'A'..'Z') || (ch in '0'..'9')
      if (isAsciiAlnum) {
        if (!inAsciiWord) {
          pieceCount += 1
          inAsciiWord = true
        }
      } else {
        inAsciiWord = false
        if (!ch.isWhitespace()) {
          pieceCount += 1
        }
      }
    }
    return maxOf((text.length + 2) / 3, pieceCount)
  }

  private suspend fun buildCompletedHistoryMessages(
    chatId: String,
    maxTokensBudget: Int,
  ): List<Message> {
    if (chatId.isEmpty() || chatHistoryStore == null) return emptyList()
    val storedMessages = chatHistoryStore.getChat(chatId)?.messages ?: return emptyList()
    val pairs = mutableListOf<Pair<String, String>>()
    var pendingUser: String? = null
    for (msg in storedMessages) {
      when (msg.role) {
        "user" -> pendingUser = msg.content
        "assistant" -> {
          val u = pendingUser
          if (u != null) {
            if (msg.content.isNotEmpty()) {
              pairs.add(u to msg.content)
            }
            pendingUser = null
          }
        }
      }
    }
    return buildCompletedHistoryMessagesFromPairs(pairs = pairs, maxTokensBudget = maxTokensBudget)
  }

  private fun buildCompletedHistoryMessagesFromPairs(
    pairs: List<Pair<String, String>>,
    maxTokensBudget: Int,
  ): List<Message> {
    if (pairs.isEmpty()) return emptyList()

    // Trim oldest turns if replaying full history would crowd the active KV cache.
    val historyBudget = (maxTokensBudget * 75) / 100
    var totalEstimated = 0
    val selected = mutableListOf<Pair<String, String>>()
    for (pair in pairs.asReversed()) {
      val pairTokens = estimatePromptTokens(pair.first) + estimatePromptTokens(pair.second)
      if (totalEstimated + pairTokens > historyBudget && selected.isNotEmpty()) {
        break
      }
      if (pairTokens <= historyBudget) {
        selected.add(pair)
        totalEstimated += pairTokens
      }
    }
    val ordered = selected.asReversed()
    val litertMessages = ArrayList<Message>(ordered.size * 2)
    for ((userText, assistantText) in ordered) {
      litertMessages.add(Message.user(userText))
      litertMessages.add(Message.model(assistantText))
    }
    return litertMessages
  }

  private suspend fun resetConversationWithHistory(
    model: Model,
    effectiveTaskId: String,
    systemPrompt: String,
    chatId: String,
    maxTokens: Int,
    overrideHistoryPairs: List<Pair<String, String>>? = null,
  ) {
    if (effectiveTaskId == BuiltInTaskId.LLM_PROMPT_LAB) {
      adapter.resetPromptLabConversation(model, systemPrompt)
      return
    }
    val historyMessages =
      if (overrideHistoryPairs != null) {
        buildCompletedHistoryMessagesFromPairs(
          pairs = overrideHistoryPairs,
          maxTokensBudget = maxTokens,
        )
      } else {
        buildCompletedHistoryMessages(chatId = chatId, maxTokensBudget = maxTokens)
      }
    try {
      adapter.resetChatSession(
        model = model,
        taskId = effectiveTaskId,
        systemPrompt = systemPrompt,
        initialMessages = historyMessages,
      )
    } catch (t: Throwable) {
      if (historyMessages.isNotEmpty()) {
        safeLogWarn(
          "History replay reset failed (${t.message}); falling back to empty conversation for chat $chatId"
        )
        adapter.resetChatSession(
          model = model,
          taskId = effectiveTaskId,
          systemPrompt = systemPrompt,
          initialMessages = emptyList(),
        )
      } else {
        throw t
      }
    }
  }

  private fun launchChatTurnWorker(
    turnState: ActiveTurnState,
    chatId: String,
    model: Model,
    effectiveTaskId: String,
    prompt: String,
    systemPrompt: String,
    temperature: Float,
    topK: Int,
    topP: Float,
    maxTokens: Int,
    enableThinking: Boolean,
    explicitReset: Boolean,
    overrideHistoryPairs: List<Pair<String, String>>? = null,
    persistToHistory: Boolean = true,
  ) {
    val configChatId = if (persistToHistory) chatId else OPENAI_STATELESS_CHAT_ID
    scope.launch {
      var assistantSaved = false
      val responseBuffer = StringBuilder()
      val thinkingBuffer = StringBuilder()

      suspend fun persistAssistantOnce(content: String, thinking: String?, stopped: Boolean) {
        if (!persistToHistory || assistantSaved || chatId.isEmpty() || chatHistoryStore == null) return
        if (content.isEmpty() && !stopped) return
        assistantSaved = true
        withContext(NonCancellable) {
          runCatching {
            chatHistoryStore.recordAssistantMessage(
              chatId = chatId,
              content = content,
              thinking = thinking,
              stopped = stopped,
            )
          }.onFailure { err ->
            safeLogWarn("Failed to record assistant message for chat $chatId: ${err.message}")
          }
        }
      }

      try {
        inferenceMutex.withLock {
          var turnFailedOrAborted = false
          try {
            val current = recordRef.get()
            if (
              turnState.cancelled.get() ||
                !serviceActive.get() ||
                current.state != RuntimeLifecycleState.LOADED ||
                current.model !== model
            ) {
              turnFailedOrAborted = true
              persistAssistantOnce("", null, stopped = true)
              val health = adapter.preflight(null)
              turnState.eventChannel.trySend(
                ChatTurnEvent.Done(
                  ChatStreamDoneDto(
                    chatId = chatId,
                    finalResponse = "",
                    durationMs = 0L,
                    chunkCount = 0,
                    cancelled = true,
                    availMemMb = health.availMemMb,
                    thermalStatus = health.thermalStatus,
                  )
                )
              )
              return@withLock
            }

            val prev = appliedConfigRef.get()
            val needsReset =
              explicitReset ||
                !persistToHistory ||
                overrideHistoryPairs != null ||
                effectiveTaskId == BuiltInTaskId.LLM_PROMPT_LAB ||
                prev == null ||
                prev.taskId != effectiveTaskId ||
                (configChatId.isNotEmpty() && prev.chatId != configChatId) ||
                prev.systemPrompt != systemPrompt ||
                prev.temperature != temperature ||
                prev.topK != topK ||
                prev.topP != topP

            applySamplerConfigToModel(
              model = model,
              temperature = temperature,
              topK = topK,
              topP = topP,
              maxTokens = maxTokens,
            )

            if (needsReset) {
              resetConversationWithHistory(
                model = model,
                effectiveTaskId = effectiveTaskId,
                systemPrompt = systemPrompt,
                chatId = chatId,
                maxTokens = maxTokens,
                overrideHistoryPairs = overrideHistoryPairs,
              )
              appliedConfigRef.set(
                AppliedConversationConfig(
                  chatId = configChatId,
                  taskId = effectiveTaskId,
                  systemPrompt = systemPrompt,
                  temperature = temperature,
                  topK = topK,
                  topP = topP,
                  maxTokens = maxTokens,
                )
              )
            }

            turnState.eventChannel.trySend(
              ChatTurnEvent.Started(
                ChatStreamStartDto(
                  chatId = chatId,
                  modelName = model.name,
                  taskId = effectiveTaskId,
                  maxTokens = maxTokens,
                  temperature = temperature,
                  topK = topK,
                  topP = topP,
                )
              )
            )

            val extraContext = buildMap {
              put(EXTRA_CONTEXT_MAX_OUTPUT_TOKENS, maxTokens.toString())
              if (enableThinking) {
                put("enable_thinking", "true")
              }
            }

            val startMs = System.currentTimeMillis()
            var firstTokenMs: Long? = null
            var chunkCount = 0

            if (effectiveTaskId == BuiltInTaskId.LLM_PROMPT_LAB) {
              val nativeDone = CompletableDeferred<Unit>()
              var promptLabCancelled = false
              var promptLabErrored = false
              try {
                adapter.runPromptLabTurn(
                  model = model,
                  prompt = prompt,
                  extraContext = extraContext,
                  onToken = { partialResult, done, thinking ->
                    val cleanToken = if (partialResult.startsWith("<ctrl")) "" else partialResult
                    if (cleanToken.isNotEmpty() || !thinking.isNullOrEmpty()) {
                      if (firstTokenMs == null) {
                        firstTokenMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
                      }
                      if (cleanToken.isNotEmpty()) responseBuffer.append(cleanToken)
                      if (!thinking.isNullOrEmpty()) thinkingBuffer.append(thinking)
                      chunkCount++
                      turnState.eventChannel.trySend(
                        ChatTurnEvent.Token(
                          ChatStreamTokenDto(token = cleanToken, thinking = thinking)
                        )
                      )
                    }
                    if (done) {
                      promptLabCancelled = turnState.cancelled.get()
                      if (promptLabCancelled) turnFailedOrAborted = true
                      nativeDone.complete(Unit)
                    }
                  },
                  onCancelled = {
                    promptLabCancelled = true
                    turnFailedOrAborted = true
                    nativeDone.complete(Unit)
                  },
                  onError = { err ->
                    promptLabErrored = true
                    turnFailedOrAborted = true
                    turnState.eventChannel.trySend(
                      ChatTurnEvent.Failed(error = "inference_error", message = err)
                    )
                    nativeDone.complete(Unit)
                  },
                )
                nativeDone.await()
                if (!promptLabErrored) {
                  val thinkingText = thinkingBuffer.toString().takeIf { it.isNotEmpty() }
                  persistAssistantOnce(
                    content = responseBuffer.toString(),
                    thinking = thinkingText,
                    stopped = promptLabCancelled,
                  )
                  val health = adapter.preflight(null)
                  turnState.eventChannel.trySend(
                    ChatTurnEvent.Done(
                      ChatStreamDoneDto(
                        chatId = chatId,
                        finalResponse = responseBuffer.toString(),
                        thinking = thinkingText,
                        durationMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L),
                        ttftMs = firstTokenMs,
                        chunkCount = chunkCount,
                        cancelled = promptLabCancelled,
                        availMemMb = health.availMemMb,
                        thermalStatus = health.thermalStatus,
                      )
                    )
                  )
                }
              } catch (t: Throwable) {
                turnFailedOrAborted = true
                if (!nativeDone.isCompleted) {
                  turnState.eventChannel.trySend(
                    ChatTurnEvent.Failed(
                      error = "inference_error",
                      message = t.message ?: "Prompt Lab inference failed (${t.javaClass.simpleName}).",
                    )
                  )
                }
              }
            } else {
              adapter.runChatTurn(model = model, prompt = prompt, extraContext = extraContext)
                .collect { event ->
                  when (event) {
                    is AgentEvent.LoopInitiated -> Unit
                    is AgentEvent.StreamToken -> {
                      val tok = event.token
                      val think = event.thinking
                      if (tok.isNotEmpty() || !think.isNullOrEmpty()) {
                        if (firstTokenMs == null) {
                          firstTokenMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
                        }
                        if (tok.isNotEmpty()) responseBuffer.append(tok)
                        if (!think.isNullOrEmpty()) thinkingBuffer.append(think)
                        chunkCount++
                        turnState.eventChannel.trySend(
                          ChatTurnEvent.Token(ChatStreamTokenDto(token = tok, thinking = think))
                        )
                      }
                    }
                    is AgentEvent.LoopTerminated -> {
                      val cancelled = turnState.cancelled.get()
                      if (cancelled) turnFailedOrAborted = true
                      val finalText =
                        event.finalResponse.ifEmpty { responseBuffer.toString() }
                      val thinkingText = thinkingBuffer.toString().takeIf { it.isNotEmpty() }
                      persistAssistantOnce(
                        content = finalText,
                        thinking = thinkingText,
                        stopped = cancelled,
                      )
                      val health = adapter.preflight(null)
                      turnState.eventChannel.trySend(
                        ChatTurnEvent.Done(
                          ChatStreamDoneDto(
                            chatId = chatId,
                            finalResponse = finalText,
                            thinking = thinkingText,
                            durationMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L),
                            ttftMs = firstTokenMs,
                            chunkCount = chunkCount,
                            cancelled = cancelled,
                            availMemMb = health.availMemMb,
                            thermalStatus = health.thermalStatus,
                          )
                        )
                      )
                    }
                    AgentEvent.LoopCancelled -> {
                      turnFailedOrAborted = true
                      val thinkingText = thinkingBuffer.toString().takeIf { it.isNotEmpty() }
                      persistAssistantOnce(
                        content = responseBuffer.toString(),
                        thinking = thinkingText,
                        stopped = true,
                      )
                      val health = adapter.preflight(null)
                      turnState.eventChannel.trySend(
                        ChatTurnEvent.Done(
                          ChatStreamDoneDto(
                            chatId = chatId,
                            finalResponse = responseBuffer.toString(),
                            thinking = thinkingText,
                            durationMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L),
                            ttftMs = firstTokenMs,
                            chunkCount = chunkCount,
                            cancelled = true,
                            availMemMb = health.availMemMb,
                            thermalStatus = health.thermalStatus,
                          )
                        )
                      )
                    }
                    is AgentEvent.Error -> {
                      turnFailedOrAborted = true
                      if (responseBuffer.isNotEmpty()) {
                        persistAssistantOnce(
                          content = responseBuffer.toString(),
                          thinking = thinkingBuffer.toString().takeIf { it.isNotEmpty() },
                          stopped = true,
                        )
                      }
                      turnState.eventChannel.trySend(
                        ChatTurnEvent.Failed(
                          error = "inference_error",
                          message = event.errorMessage,
                        )
                      )
                    }
                  }
                }
            }
          } catch (t: Throwable) {
            turnFailedOrAborted = true
            turnState.eventChannel.trySend(
              ChatTurnEvent.Failed(
                error = "inference_error",
                message = t.message ?: "Inference failed (${t.javaClass.simpleName}).",
              )
            )
          } finally {
            if (!assistantSaved && (responseBuffer.isNotEmpty() || turnState.cancelled.get())) {
              persistAssistantOnce(
                content = responseBuffer.toString(),
                thinking = thinkingBuffer.toString().takeIf { it.isNotEmpty() },
                stopped = true,
              )
            }
            if (turnFailedOrAborted || turnState.cancelled.get()) {
              withContext(NonCancellable) {
                val activeNow = recordRef.get()
                if (
                  serviceActive.get() &&
                    activeNow.state == RuntimeLifecycleState.LOADED &&
                    activeNow.model === model
                ) {
                  runCatching {
                    resetConversationWithHistory(
                      model = model,
                      effectiveTaskId = effectiveTaskId,
                      systemPrompt = systemPrompt,
                      chatId = chatId,
                      maxTokens = maxTokens,
                      overrideHistoryPairs = overrideHistoryPairs,
                    )
                    appliedConfigRef.set(
                      AppliedConversationConfig(
                        chatId = configChatId,
                        taskId = effectiveTaskId,
                        systemPrompt = systemPrompt,
                        temperature = temperature,
                        topK = topK,
                        topP = topP,
                        maxTokens = maxTokens,
                      )
                    )
                  }.onFailure { err ->
                    safeLogWarn("Failed recovering conversation after turn failure: ${err.message}")
                    appliedConfigRef.set(null)
                  }
                } else {
                  appliedConfigRef.set(null)
                }
              }
            }
          }
        }
      } catch (t: Throwable) {
        turnState.eventChannel.trySend(
          ChatTurnEvent.Failed(
            error = "inference_error",
            message = t.message ?: "Inference failed (${t.javaClass.simpleName}).",
          )
        )
      } finally {
        if (!assistantSaved && (responseBuffer.isNotEmpty() || turnState.cancelled.get())) {
          persistAssistantOnce(
            content = responseBuffer.toString(),
            thinking = thinkingBuffer.toString().takeIf { it.isNotEmpty() },
            stopped = true,
          )
        }
        synchronized(turnState) { activeTurnRef.compareAndSet(turnState, null) }
        turnState.done.complete(Unit)
        turnState.eventChannel.close()
        if (!serviceActive.get()) {
          scope.launch {
            try {
              unloadAfterShutdown()
            } catch (t: Throwable) {
              safeLogWarn("Error completing deferred shutdown unload: ${t.message}")
            }
          }
        }
      }
    }
  }

  private suspend fun performUnloadActiveModelLocked(replacementModelName: String? = null): UnloadModelOutcome {
    val active = recordRef.get()
    val model = active.model
    val taskId = active.taskId
    if (model == null) {
      appliedConfigRef.set(null)
      publishRecord(
        InternalRuntimeRecord(state = RuntimeLifecycleState.IDLE, updatedAtMs = System.currentTimeMillis()),
        busyModelName = replacementModelName,
        loadedState = null,
      )
      return UnloadModelOutcome.Success(
        UnloadModelResponse(
          unloaded = false,
          previousModelName = null,
          runtime = getRuntimeResponse(null),
          message = "No model is currently loaded.",
        )
      )
    }

    val runningTurn = activeTurnRef.get()
    if (runningTurn != null) {
      interruptTurn(runningTurn)
      val stopped =
        withTimeoutOrNull(stopTurnWaitMs) {
          runningTurn.done.await()
          true
        } ?: false
      if (!stopped || activeTurnRef.get() != null) {
        val busyMsg =
          "Timed out waiting for native inference on '${model.name}' to stop. Model remains loaded until inference completes; retry unload shortly."
        safeLogWarn(busyMsg)
        publishRecord(
          active.copy(
            state = RuntimeLifecycleState.LOADED,
            lastError = busyMsg,
            updatedAtMs = System.currentTimeMillis(),
          ),
          busyModelName = model.name,
          loadedState = LoadedModelState(model = model, taskId = taskId ?: BuiltInTaskId.LLM_CHAT),
        )
        return UnloadModelOutcome.Busy(
          message = busyMsg,
          runtime = getRuntimeResponse(model),
        )
      }
    }

    val lockResult =
      withTimeoutOrNull(stopTurnWaitMs) {
        inferenceMutex.withLock {
          if (activeTurnRef.get() != null) {
            return@withLock null
          }

          val guard = activeInstanceCleanupGuard.getAndSet(null)
          if (guard != null && !guard.compareAndSet(false, true)) {
            appliedConfigRef.set(null)
            publishRecord(
              InternalRuntimeRecord(state = RuntimeLifecycleState.IDLE, updatedAtMs = System.currentTimeMillis()),
              busyModelName = replacementModelName,
              loadedState = null,
            )
            return@withLock UnloadModelOutcome.Success(
              UnloadModelResponse(
                unloaded = true,
                previousModelName = model.name,
                runtime = getRuntimeResponse(null),
                message = "Unloaded '${model.name}'.",
              )
            )
          }

          publishRecord(
            active.copy(
              state = RuntimeLifecycleState.UNLOADING,
              updatedAtMs = System.currentTimeMillis(),
            ),
            busyModelName = model.name,
            loadedState = null,
            replacementModelName = replacementModelName,
          )

          withContext(NonCancellable) {
            appliedConfigRef.set(null)
            cleanupByTask(model, taskId)
            publishRecord(
              InternalRuntimeRecord(
                state = RuntimeLifecycleState.IDLE,
                model = null,
                taskId = null,
                backend = null,
                maxTokens = null,
                loadDurationMs = null,
                lastError = null,
                updatedAtMs = System.currentTimeMillis(),
              ),
              busyModelName = replacementModelName,
              loadedState = null,
            )
          }
          safeLogInfo("Unloaded model '${model.name}'")
          UnloadModelOutcome.Success(
            UnloadModelResponse(
              unloaded = true,
              previousModelName = model.name,
              runtime = getRuntimeResponse(null),
              message = "Unloaded '${model.name}'.",
            )
          )
        }
      }

    if (lockResult != null) {
      return lockResult
    }

    val busyMsg =
      "Cannot unload '${model.name}' while native inference or session reset is still finishing. Retry unload shortly."
    safeLogWarn(busyMsg)
    publishRecord(
      active.copy(
        state = RuntimeLifecycleState.LOADED,
        lastError = busyMsg,
        updatedAtMs = System.currentTimeMillis(),
      ),
      busyModelName = model.name,
      loadedState = LoadedModelState(model = model, taskId = taskId ?: BuiltInTaskId.LLM_CHAT),
    )
    return UnloadModelOutcome.Busy(
      message = busyMsg,
      runtime = getRuntimeResponse(model),
    )
  }

  private suspend fun cleanupByTask(model: Model, taskId: String?) {
    if (taskId == BuiltInTaskId.LLM_PROMPT_LAB) {
      adapter.cleanUpPromptLab(model)
    } else {
      adapter.cleanUpChat(model)
    }
  }

  private fun publishRecord(
    record: InternalRuntimeRecord,
    busyModelName: String?,
    loadedState: LoadedModelState?,
    replacementModelName: String? = null,
  ) {
    adapter.setLoadedModelState(loadedState)
    adapter.setBusyModelName(busyModelName, replacementModelName)
    recordRef.set(record)
    _stateFlow.value = record.state
  }

  private fun classifyNativeLoadError(message: String): String {
    val lower = message.lowercase()
    return if (
      lower.contains("outofmemory") ||
        lower.contains("out of memory") ||
        lower.contains("enomem") ||
        lower.contains("bad_alloc")
    ) {
      "native_out_of_memory"
    } else {
      "native_load_failed"
    }
  }

  private fun LoadPreflightResult.toDto(): LoadPreflightDto =
    LoadPreflightDto(
      canLoad = canLoad,
      availMemMb = availMemMb,
      totalMemMb = totalMemMb,
      estimatedRequiredMb = estimatedRequiredMb,
      lowMemory = lowMemory,
      thermalStatus = thermalStatus,
      thermalStatusCode = thermalStatusCode,
      thermalHeadroom = thermalHeadroom,
      warning = warning,
      reason = reason,
      modelFileSizeMb = modelFileSizeMb,
      modelWeightsEstimateMb = modelWeightsEstimateMb,
      kvCacheEstimateMb = kvCacheEstimateMb,
      runtimeOverheadMb = runtimeOverheadMb,
      androidReserveMb = androidReserveMb,
      usableAvailMb = usableAvailMb,
      estimateMaxTokens = estimateMaxTokens,
    )
}

private fun formatThrowableDetail(t: Throwable, fallback: String): String {
  val cause = t.cause?.let { " (cause: ${it.javaClass.simpleName}: ${it.message})" }.orEmpty()
  return "${t.javaClass.simpleName}: ${t.message ?: fallback}$cause"
}
