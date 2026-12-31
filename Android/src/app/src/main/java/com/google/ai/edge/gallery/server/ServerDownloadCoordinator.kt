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
import android.util.Log
import com.google.ai.edge.gallery.data.DownloadRepository
import com.google.ai.edge.gallery.data.Model
import com.google.ai.edge.gallery.data.ModelDownloadStatus
import com.google.ai.edge.gallery.data.ModelDownloadStatusType
import com.google.ai.edge.gallery.data.Task
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "AGServerDownloads"
private const val BYTES_IN_MB = 1024L * 1024L

sealed interface StartDownloadOutcome {
  data class Success(val response: DownloadActionResponse) : StartDownloadOutcome

  data class NotFound(val message: String) : StartDownloadOutcome

  data class InsufficientStorage(val message: String) : StartDownloadOutcome
}

sealed interface DeleteModelOutcome {
  data class Success(val response: DeleteModelResponse) : DeleteModelOutcome

  data class NotFound(val message: String) : DeleteModelOutcome

  data class Conflict(val message: String) : DeleteModelOutcome
}

/**
 * Coordinates headless model downloads, cancellations, deletions, and SSE progress streaming
 * using the existing [DownloadRepository] and [DownloadStorageManager].
 */
@Singleton
class ServerDownloadCoordinator
@Inject
constructor(
  @ApplicationContext private val context: Context,
  private val modelCatalog: ServerModelCatalog,
  private val downloadRepository: DownloadRepository,
  private val healthMonitor: DeviceHealthMonitor,
) {
  private var scope: CoroutineScope? = null

  private val trackedStatuses = ConcurrentHashMap<String, ModelDownloadStatusDto>()

  private val _downloadEvents =
    MutableSharedFlow<DownloadProgressEvent>(
      replay = 0,
      extraBufferCapacity = 64,
      onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
  val downloadEvents: SharedFlow<DownloadProgressEvent> = _downloadEvents.asSharedFlow()

  fun start() {
    if (scope != null) return
    val newScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    scope = newScope
    newScope.launch {
      modelCatalog.ensureLoaded()
      reattachPendingDownloads()
    }
  }

  fun stop() {
    scope?.cancel()
    scope = null
  }

  private fun reattachPendingDownloads() {
    downloadRepository.getPendingDownloads { pendingList ->
      if (pendingList.isEmpty()) return@getPendingDownloads
      scope?.launch(Dispatchers.Main) {
        modelCatalog.ensureLoaded()
        for (pending in pendingList) {
          val entry = modelCatalog.findModel(pending.modelName) ?: continue
          val task = pending.taskId?.takeIf { it.isNotBlank() }?.let { modelCatalog.getCustomTask(it)?.task }
          Log.i(TAG, "Reattaching observer to pending WorkManager download: ${entry.model.name}")
          downloadRepository.observePendingDownload(
            pendingDownload = pending,
            task = task,
            model = entry.model,
          ) { model, status ->
            handleRepositoryStatusUpdate(model, status)
          }
        }
      }
    }
  }

  suspend fun buildModelsResponse(refresh: Boolean = false): ModelsResponse =
    withContext(Dispatchers.IO) {
      if (refresh) {
        modelCatalog.reloadAllowlist()
      } else {
        modelCatalog.ensureLoaded()
      }

      val loadedName = modelCatalog.loadedModelState?.model?.name
      val entries = modelCatalog.getAllModels()
      val dtos =
        entries.map { entry ->
          toModelDto(entry = entry, loadedName = loadedName)
        }

      ModelsResponse(
        allowlistSource = modelCatalog.allowlistSource,
        freeStorageMb = modelCatalog.getFreeStorageMb(),
        hfTokenConfigured = modelCatalog.hasHfToken(),
        loadedModel = loadedName,
        models = dtos,
      )
    }

  suspend fun getDownloadStatusDto(model: Model): ModelDownloadStatusDto =
    withContext(Dispatchers.IO) {
      val tracked = trackedStatuses[model.name]
      if (
        tracked != null &&
          (tracked.status == ModelDownloadStatusType.IN_PROGRESS.name ||
            tracked.status == ModelDownloadStatusType.UNZIPPING.name)
      ) {
        return@withContext tracked
      }

      val diskStatus = modelCatalog.getModelDownloadStatus(model)
      if (diskStatus.status == ModelDownloadStatusType.SUCCEEDED) {
        val succeeded = toStatusDto(model, diskStatus)
        trackedStatuses.remove(model.name)
        return@withContext succeeded
      }

      // Preserve the most recent explicit FAILED / authError status until retried or deleted,
      // while reflecting partial bytes already present on disk if any.
      if (
        tracked != null &&
          (tracked.status == ModelDownloadStatusType.FAILED.name || tracked.authError != null)
      ) {
        return@withContext tracked.copy(
          receivedBytes =
            if (diskStatus.receivedBytes > 0L) diskStatus.receivedBytes else tracked.receivedBytes,
        )
      }

      toStatusDto(model, diskStatus)
    }

  suspend fun currentDownloadSnapshot(): DownloadSnapshotEvent {
    modelCatalog.ensureLoaded()
    val entries = modelCatalog.getAllModels()
    val list =
      entries.mapNotNull { entry ->
        val dto = getDownloadStatusDto(entry.model)
        if (dto.status == ModelDownloadStatusType.NOT_DOWNLOADED.name) {
          null
        } else {
          DownloadProgressEvent(
            modelName = entry.model.name,
            normalizedName = entry.model.normalizedName,
            downloadStatus = dto,
          )
        }
      }
    return DownloadSnapshotEvent(models = list)
  }

  suspend fun startDownload(
    modelKey: String,
    request: StartDownloadRequest,
  ): StartDownloadOutcome {
    modelCatalog.ensureLoaded()
    val entry =
      modelCatalog.findModel(modelKey)
        ?: return StartDownloadOutcome.NotFound("Model '$modelKey' was not found in catalog.")
    val model = entry.model

    val currentStatus = getDownloadStatusDto(model)
    if (
      currentStatus.status == ModelDownloadStatusType.IN_PROGRESS.name ||
        currentStatus.status == ModelDownloadStatusType.UNZIPPING.name
    ) {
      return StartDownloadOutcome.Success(
        DownloadActionResponse(
          modelName = model.name,
          accepted = true,
          status = currentStatus,
          message = "Download is already in progress.",
        )
      )
    }
    if (currentStatus.status == ModelDownloadStatusType.SUCCEEDED.name) {
      return StartDownloadOutcome.Success(
        DownloadActionResponse(
          modelName = model.name,
          accepted = false,
          status = currentStatus,
          message = "Model is already downloaded.",
        )
      )
    }

    val effectiveTaskId =
      request.taskId?.takeIf { it in entry.taskIds } ?: entry.taskIds.firstOrNull()
    val task: Task? = effectiveTaskId?.let { modelCatalog.getCustomTask(it)?.task }

    val availableBytes = modelCatalog.storageManager.defaultAvailableStorageBytes()
    val requiredBytes =
      modelCatalog.storageManager
        .repositoryDownloadSize(
          model = model,
          taskId = task?.id,
          includeExtraDataFiles = request.includeExtraDataFiles,
        )
        .requiredStorageBytes()
    if (availableBytes != null && requiredBytes > 0L && availableBytes < requiredBytes) {
      val needMb = (requiredBytes + BYTES_IN_MB - 1) / BYTES_IN_MB
      val freeMb = availableBytes / BYTES_IN_MB
      return StartDownloadOutcome.InsufficientStorage(
        "Insufficient storage for '${model.name}': needs $needMb MB free, only $freeMb MB available."
      )
    }

    // Reuse the HF access token stored in DataStoreRepository without ever logging it.
    model.downloadInfo.accessToken = modelCatalog.readStoredHfToken()
    Log.i(
      TAG,
      "Starting download for '${model.name}' (hasHfToken=${model.downloadInfo.accessToken != null})",
    )

    val diskPartial = withContext(Dispatchers.IO) { modelCatalog.getModelDownloadStatus(model) }
    val expectedTotal =
      model.downloadInfo.totalBytes.coerceAtLeast(diskPartial.totalBytes)
    val initialDto =
      ModelDownloadStatusDto(
        status = ModelDownloadStatusType.IN_PROGRESS.name,
        receivedBytes = diskPartial.receivedBytes,
        totalBytes = expectedTotal,
        progressPercent = computeProgressPercent(diskPartial.receivedBytes, expectedTotal),
        updatedAtMs = System.currentTimeMillis(),
      )
    trackedStatuses[model.name] = initialDto
    emitProgress(model, initialDto)

    withContext(Dispatchers.Main) {
      downloadRepository.downloadModel(
        task = task,
        model = model,
        includeExtraDataFiles = request.includeExtraDataFiles,
      ) { updatedModel, status ->
        handleRepositoryStatusUpdate(updatedModel, status)
      }
    }

    return StartDownloadOutcome.Success(
      DownloadActionResponse(
        modelName = model.name,
        accepted = true,
        status = initialDto,
        message = "Download started.",
      )
    )
  }

  suspend fun cancelDownload(modelKey: String): DownloadActionResponse? {
    modelCatalog.ensureLoaded()
    val entry = modelCatalog.findModel(modelKey) ?: return null
    val model = entry.model

    withContext(Dispatchers.Main) {
      downloadRepository.cancelDownloadModel(model)
    }

    // Give WorkManager cancellation a short moment to flush partial state on disk.
    delay(150)

    val diskStatus = withContext(Dispatchers.IO) { modelCatalog.getModelDownloadStatus(model) }
    val dto = toStatusDto(model, diskStatus)
    if (dto.status == ModelDownloadStatusType.NOT_DOWNLOADED.name) {
      trackedStatuses.remove(model.name)
    } else {
      trackedStatuses[model.name] = dto
    }
    emitProgress(model, dto)

    return DownloadActionResponse(
      modelName = model.name,
      accepted = true,
      status = dto,
      message = "Download cancelled.",
    )
  }

  suspend fun deleteModel(modelKey: String): DeleteModelOutcome {
    modelCatalog.ensureLoaded()
    val entry =
      modelCatalog.findModel(modelKey)
        ?: return DeleteModelOutcome.NotFound("Model '$modelKey' was not found in catalog.")
    val model = entry.model

    if (
      modelCatalog.loadedModelState?.model?.name == model.name ||
        model.name in modelCatalog.busyRuntimeModelNames
    ) {
      return DeleteModelOutcome.Conflict(
        "Model '${model.name}' is currently loading, loaded, or unloading and cannot be deleted."
      )
    }

    val currentTracked = trackedStatuses[model.name]
    if (
      currentTracked != null &&
        (currentTracked.status == ModelDownloadStatusType.IN_PROGRESS.name ||
          currentTracked.status == ModelDownloadStatusType.UNZIPPING.name)
    ) {
      withContext(Dispatchers.Main) {
        downloadRepository.cancelDownloadModel(model)
      }
      delay(200)
    }

    withContext(Dispatchers.IO) {
      if (model.downloadInfo.imported) {
        modelCatalog.storageManager.deleteFilesFromImportDir(model.downloadInfo.downloadFileName)
      } else {
        modelCatalog.storageManager.deleteDirFromModelsDir(model.normalizedName)
      }
    }

    trackedStatuses.remove(model.name)
    val freshDto =
      withContext(Dispatchers.IO) {
        toStatusDto(model, modelCatalog.getModelDownloadStatus(model))
      }
    emitProgress(model, freshDto)

    return DeleteModelOutcome.Success(
      DeleteModelResponse(
        modelName = model.name,
        deleted = true,
        status = freshDto,
        message = "Deleted local files for '${model.name}'.",
      )
    )
  }

  suspend fun clearAuthFailureMarkers() {
    modelCatalog.ensureLoaded()
    for (entry in modelCatalog.getAllModels()) {
      val model = entry.model
      val tracked = trackedStatuses[model.name] ?: continue
      if (tracked.authError != null) {
        trackedStatuses.remove(model.name)
        val fresh =
          withContext(Dispatchers.IO) {
            toStatusDto(model, modelCatalog.getModelDownloadStatus(model))
          }
        emitProgress(model, fresh)
      }
    }
  }

  private fun handleRepositoryStatusUpdate(model: Model, status: ModelDownloadStatus) {
    val dto = toStatusDto(model, status)
    when {
      status.status == ModelDownloadStatusType.SUCCEEDED -> {
        trackedStatuses.remove(model.name)
      }
      status.status == ModelDownloadStatusType.NOT_DOWNLOADED &&
        status.authError == null &&
        status.errorMessage.isBlank() -> {
        trackedStatuses.remove(model.name)
      }
      else -> {
        trackedStatuses[model.name] = dto
      }
    }
    emitProgress(model, dto)
  }

  private fun emitProgress(model: Model, dto: ModelDownloadStatusDto) {
    _downloadEvents.tryEmit(
      DownloadProgressEvent(
        modelName = model.name,
        normalizedName = model.normalizedName,
        downloadStatus = dto,
      )
    )
  }

  private suspend fun toModelDto(entry: CatalogModelEntry, loadedName: String?): ServerModelDto {
    val model = entry.model
    val statusDto = getDownloadStatusDto(model)
    return ServerModelDto(
      name = model.name,
      normalizedName = model.normalizedName,
      modelId = model.modelId,
      displayName = model.displayName.ifBlank { model.name },
      description = model.info,
      sizeInBytes = model.downloadInfo.effectiveSizeInBytes,
      totalBytes = model.downloadInfo.totalBytes,
      minDeviceMemoryInGb = model.minDeviceMemoryInGb,
      recommendedForDevice = healthMonitor.isRecommendedForDevice(model),
      taskIds = entry.taskIds,
      bestForTaskIds = model.bestForTaskIds,
      supportsImage = model.supportImage,
      supportsAudio = model.supportAudio,
      isZip = model.downloadInfo.isZip,
      recommendedMaxTokens = healthMonitor.recommendedMaxTokens(),
      defaultBackend = healthMonitor.defaultBackend().label,
      downloadUrl = model.downloadInfo.url,
      downloadFileName = model.downloadInfo.downloadFileName,
      version = model.downloadInfo.version,
      loaded = loadedName == model.name,
      downloadStatus = statusDto,
    )
  }

  private fun toStatusDto(model: Model, status: ModelDownloadStatus): ModelDownloadStatusDto {
    val declaredTotal = model.downloadInfo.totalBytes
    val effectiveTotal =
      when {
        status.totalBytes > 0L -> status.totalBytes
        declaredTotal > 0L -> declaredTotal
        else -> 0L
      }
    val effectiveReceived =
      when (status.status) {
        ModelDownloadStatusType.SUCCEEDED -> effectiveTotal
        else -> status.receivedBytes.coerceAtLeast(0L)
      }
    val percent =
      when (status.status) {
        ModelDownloadStatusType.SUCCEEDED -> 100f
        else -> computeProgressPercent(effectiveReceived, effectiveTotal)
      }

    return ModelDownloadStatusDto(
      status = status.status.name,
      receivedBytes = effectiveReceived,
      totalBytes = effectiveTotal,
      bytesPerSecond = status.bytesPerSecond.coerceAtLeast(0L),
      remainingMs = status.remainingMs.coerceAtLeast(0L),
      progressPercent = percent,
      errorMessage = status.errorMessage.takeIf { it.isNotBlank() },
      authError = status.authError?.name,
      failureReason = status.failureReason?.name,
      updatedAtMs = System.currentTimeMillis(),
    )
  }

  private fun computeProgressPercent(received: Long, total: Long): Float {
    if (total <= 0L) return 0f
    return ((received.toDouble() / total.toDouble()) * 100.0).toFloat().coerceIn(0f, 100f)
  }
}
