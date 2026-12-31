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

import android.content.Context
import android.util.Log
import com.google.ai.edge.gallery.BuildConfig
import com.google.ai.edge.gallery.common.getModelStorageDir
import com.google.ai.edge.gallery.customtasks.common.CustomTask
import com.google.ai.edge.gallery.data.Accelerator
import com.google.ai.edge.gallery.data.BuiltInTaskId
import com.google.ai.edge.gallery.data.ConfigKeys
import com.google.ai.edge.gallery.data.DataStoreRepository
import com.google.ai.edge.gallery.data.DeviceIdentity
import com.google.ai.edge.gallery.data.DeviceRequirementRegistry
import com.google.ai.edge.gallery.data.DownloadRepository
import com.google.ai.edge.gallery.data.DownloadStorageManager
import com.google.ai.edge.gallery.data.Model
import com.google.ai.edge.gallery.data.ModelAllowlist
import com.google.ai.edge.gallery.data.ModelDownloadStatus
import com.google.ai.edge.gallery.data.RuntimeType
import com.google.ai.edge.gallery.data.SOC
import com.google.ai.edge.gallery.data.Task
import com.google.ai.edge.gallery.ui.modelmanager.MODEL_ALLOWLIST_TEST_FILE_PATH
import com.google.gson.Gson
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val TAG = "AGServerModelCatalog"
private const val MODEL_ALLOWLIST_FILENAME = "model_allowlist.json"
private const val BUNDLED_ALLOWLIST_ASSET = "model_allowlist_bundled.json"
private const val ALLOWLIST_BASE_URL = ""
private const val ALLOWLIST_CONNECT_TIMEOUT_MS = 5_000
private const val ALLOWLIST_READ_TIMEOUT_MS = 8_000
private const val HF_WHOAMI_URL = "https://huggingface.co/api/whoami-v2"

sealed interface HfTokenVerificationResult {
  data object Valid : HfTokenVerificationResult

  data class Rejected(val httpCode: Int) : HfTokenVerificationResult

  data object Unreachable : HfTokenVerificationResult
}

data class CatalogModelEntry(
  val model: Model,
  val taskIds: List<String>,
)

data class LoadedModelState(
  val model: Model,
  val taskId: String,
)

/**
 * Headless model and task catalog shared by [ServerService] and the HTTP API.
 *
 * Reuses [ModelAllowlist], [AllowedModel.toModel], [DownloadStorageManager], [DownloadRepository],
 * [DataStoreRepository], and the Hilt-injected [CustomTask] set without mutating UI state.
 */
@Singleton
class ServerModelCatalog
@Inject
constructor(
  @ApplicationContext private val context: Context,
  private val customTasks: Set<@JvmSuppressWildcards CustomTask>,
  private val dataStoreRepository: DataStoreRepository,
  val downloadRepository: DownloadRepository,
  private val healthMonitor: DeviceHealthMonitor,
) {
  companion object {
    val SUPPORTED_TASK_IDS: Set<String> =
      setOf(BuiltInTaskId.LLM_CHAT, BuiltInTaskId.LLM_PROMPT_LAB)
  }

  private val gson = Gson()
  private val modelsDir: File = getModelStorageDir(context)
  val storageManager = DownloadStorageManager(context, modelsDir)
  private val loadMutex = Mutex()

  private val entriesRef = AtomicReference<List<CatalogModelEntry>>(emptyList())
  private val allowlistSourceRef = AtomicReference("unloaded")
  private val loadedStateRef = AtomicReference<LoadedModelState?>(null)
  private val busyRuntimeModelsRef = AtomicReference<Set<String>>(emptySet())

  val allowlistSource: String
    get() = allowlistSourceRef.get()

  val loadedModelState: LoadedModelState?
    get() = loadedStateRef.get()

  val busyRuntimeModelNames: Set<String>
    get() = busyRuntimeModelsRef.get()

  fun setLoadedModelState(state: LoadedModelState?) {
    loadedStateRef.set(state)
  }

  fun setBusyRuntimeModelNames(modelNames: Set<String>) {
    busyRuntimeModelsRef.set(modelNames)
  }

  suspend fun ensureLoaded(): List<CatalogModelEntry> {
    val current = entriesRef.get()
    if (current.isNotEmpty()) {
      return current
    }
    return reloadAllowlist()
  }

  suspend fun reloadAllowlist(): List<CatalogModelEntry> =
    loadMutex.withLock {
      withContext(Dispatchers.IO) {
        val (allowlist, source) = loadAllowlistWithFallback()
        allowlistSourceRef.set(source)
        if (allowlist == null) {
          Log.e(TAG, "Unable to load allowlist from any source")
          return@withContext emptyList()
        }

        val deviceRequirements = DeviceRequirementRegistry.from(allowlist)
        val device = DeviceIdentity.current()
        val recommendedMaxTokens = healthMonitor.recommendedMaxTokens()
        val defaultBackend = healthMonitor.defaultBackend()
        val parsedEntries = mutableListOf<CatalogModelEntry>()

        for (allowedModel in allowlist.models) {
          if (allowedModel.disabled == true) continue

          val requiredSet = allowedModel.requiredDeviceRequirementSet
          if (requiredSet != null && !deviceRequirements.isSatisfied(requiredSet, device)) {
            continue
          }

          val accelerators = allowedModel.defaultConfig?.accelerators.orEmpty()
          val acceleratorList =
            accelerators.split(",").map { it.trim() }.filter { it.isNotEmpty() }
          if (acceleratorList.size == 1 && acceleratorList[0] == "npu") {
            val socToModelFiles = allowedModel.socToModelFiles
            if (socToModelFiles != null && SOC !in socToModelFiles) {
              continue
            }
          }

          val model = allowedModel.toModel() ?: continue
          if (model.isSupplementary || !model.isLlm) continue
          if (model.backendSpec.runtimeType != RuntimeType.LITERT_LM &&
            model.backendSpec.runtimeType != RuntimeType.UNKNOWN
          ) {
            continue
          }

          model.preProcess()
          val updatedConfigs = model.configValues.toMutableMap()
          updatedConfigs[ConfigKeys.ACCELERATOR.label] = defaultBackend.label
          val currentMax = model.getIntConfigValue(ConfigKeys.MAX_TOKENS, recommendedMaxTokens)
          if (currentMax <= 0 || currentMax > recommendedMaxTokens) {
            updatedConfigs[ConfigKeys.MAX_TOKENS.label] = recommendedMaxTokens
          }
          model.configValues = updatedConfigs

          val supportedTaskIds =
            allowedModel.taskTypes.orEmpty().filter { it in SUPPORTED_TASK_IDS }
          if (supportedTaskIds.isEmpty()) continue

          parsedEntries.add(CatalogModelEntry(model = model, taskIds = supportedTaskIds))
        }

        entriesRef.set(parsedEntries)
        Log.i(TAG, "Loaded ${parsedEntries.size} models from allowlist source=$source")
        parsedEntries
      }
    }

  private fun loadAllowlistWithFallback(): Pair<ModelAllowlist?, String> {
    // 1. Local test override
    val testFile = File(MODEL_ALLOWLIST_TEST_FILE_PATH)
    readAllowlistFile(testFile)?.let {
      return it to "local_test"
    }

    // 2. Remote versioned allowlist (only when explicitly configured by the user)
    if (ALLOWLIST_BASE_URL.isNotBlank()) {
      val version = BuildConfig.VERSION_NAME.replace(".", "_")
      val remoteUrl = "$ALLOWLIST_BASE_URL/$version.json"
      fetchRemoteAllowlist(remoteUrl)?.let { (parsed, raw) ->
        writeCachedAllowlist(raw)
        return parsed to "remote:$version"
      }
    }

    // 3. Cached allowlist in app-specific storage
    val cachedFile = File(modelsDir, MODEL_ALLOWLIST_FILENAME)
    readAllowlistFile(cachedFile)?.let {
      return it to "cached"
    }

    // 4. Bundled asset fallback
    readBundledAllowlist()?.let {
      return it to "bundled"
    }

    return null to "none"
  }

  private fun fetchRemoteAllowlist(urlString: String): Pair<ModelAllowlist, String>? {
    var connection: HttpURLConnection? = null
    return try {
      connection = (URL(urlString).openConnection() as HttpURLConnection).apply {
        requestMethod = "GET"
        connectTimeout = ALLOWLIST_CONNECT_TIMEOUT_MS
        readTimeout = ALLOWLIST_READ_TIMEOUT_MS
      }
      if (connection.responseCode != HttpURLConnection.HTTP_OK) {
        Log.w(TAG, "Remote allowlist HTTP ${connection.responseCode} from $urlString")
        return null
      }
      val raw = connection.inputStream.bufferedReader().use { it.readText() }
      val parsed = gson.fromJson(raw, ModelAllowlist::class.java) ?: return null
      parsed to raw
    } catch (e: Exception) {
      Log.w(TAG, "Remote allowlist fetch failed ($urlString): ${e.message}")
      null
    } finally {
      connection?.disconnect()
    }
  }

  private fun writeCachedAllowlist(raw: String) {
    try {
      if (!modelsDir.exists()) {
        modelsDir.mkdirs()
      }
      File(modelsDir, MODEL_ALLOWLIST_FILENAME).writeText(raw)
    } catch (e: Exception) {
      Log.w(TAG, "Failed to cache allowlist: ${e.message}")
    }
  }

  private fun readAllowlistFile(file: File): ModelAllowlist? {
    if (!file.exists()) return null
    return try {
      gson.fromJson(file.readText(), ModelAllowlist::class.java)
    } catch (e: Exception) {
      Log.w(TAG, "Failed to parse allowlist file ${file.absolutePath}: ${e.message}")
      null
    }
  }

  private fun readBundledAllowlist(): ModelAllowlist? {
    return try {
      context.assets.open(BUNDLED_ALLOWLIST_ASSET).bufferedReader().use { reader ->
        gson.fromJson(reader.readText(), ModelAllowlist::class.java)
      }
    } catch (e: Exception) {
      Log.e(TAG, "Failed to read bundled allowlist asset $BUNDLED_ALLOWLIST_ASSET", e)
      null
    }
  }

  fun getAllModels(): List<CatalogModelEntry> = entriesRef.get()

  fun findModel(idOrName: String): CatalogModelEntry? {
    val entries = entriesRef.get()
    return entries.firstOrNull {
      it.model.name == idOrName ||
        it.model.normalizedName == idOrName ||
        it.model.modelId == idOrName
    }
  }

  fun getModelDownloadStatus(model: Model): ModelDownloadStatus =
    storageManager.getModelDownloadStatus(model)

  fun getCustomTask(taskId: String): CustomTask? =
    customTasks.firstOrNull { it.task.id == taskId }

  fun getTaskSummaries(): List<TaskSummaryDto> {
    val models = entriesRef.get()
    val deferredTaskIds =
      setOf(
        BuiltInTaskId.LLM_AGENT_CHAT,
        BuiltInTaskId.LLM_ASK_IMAGE,
        BuiltInTaskId.LLM_ASK_AUDIO,
        BuiltInTaskId.SMART_ALBUM,
        BuiltInTaskId.LLM_MOBILE_ACTIONS,
        BuiltInTaskId.MP_SCRAPBOOK,
        BuiltInTaskId.VIDEO_MOMENT_FINDER,
        BuiltInTaskId.LLM_XR_LANGUAGE_TEACHER,
      )
    return customTasks
      .map { it.task }
      .filter { it.id != BuiltInTaskId.LLM_TEST && it.id !in deferredTaskIds }
      .sortedWith(
        compareBy<Task>(
          { it.id !in SUPPORTED_TASK_IDS },
          {
            when (it.id) {
              BuiltInTaskId.LLM_CHAT -> 0
              BuiltInTaskId.LLM_PROMPT_LAB -> 1
              else -> 2
            }
          },
          { it.label },
        )
      )
      .map { task ->
        val supported = task.id in SUPPORTED_TASK_IDS
        val count = if (supported) models.count { task.id in it.taskIds } else 0
        TaskSummaryDto(
          id = task.id,
          label = task.label,
          shortDescription = task.shortDescription,
          description = task.description,
          supported = supported,
          unsupportedReason =
            if (supported) null else "Unsupported in headless v1 (only llm_chat and llm_prompt_lab)",
          modelCount = count,
        )
      }
  }

  fun hasHfToken(): Boolean = readStoredHfToken() != null

  fun getFreeStorageMb(): Long? =
    storageManager.defaultAvailableStorageBytes()?.let { it / (1024L * 1024L) }

  suspend fun getTasksResponse(refresh: Boolean = false): TasksResponse {
    if (refresh) {
      reloadAllowlist()
    } else {
      ensureLoaded()
    }
    return TasksResponse(
      allowlistSource = allowlistSource,
      tasks = getTaskSummaries(),
    )
  }

  fun normalizeHfToken(rawToken: String): String {
    var trimmed = rawToken.trim()
    if (
      (trimmed.startsWith("\"") && trimmed.endsWith("\"")) ||
        (trimmed.startsWith("'") && trimmed.endsWith("'"))
    ) {
      trimmed = trimmed.substring(1, trimmed.length - 1).trim()
    }
    if (trimmed.regionMatches(0, "Bearer ", 0, "Bearer ".length, ignoreCase = true)) {
      trimmed = trimmed.substring("Bearer ".length).trim()
    }
    return trimmed
  }

  fun verifyHfToken(rawToken: String): HfTokenVerificationResult {
    val normalized = normalizeHfToken(rawToken)
    if (normalized.isEmpty()) {
      return HfTokenVerificationResult.Rejected(HttpURLConnection.HTTP_UNAUTHORIZED)
    }
    var connection: HttpURLConnection? = null
    return try {
      connection = (URL(HF_WHOAMI_URL).openConnection() as HttpURLConnection).apply {
        requestMethod = "GET"
        connectTimeout = ALLOWLIST_CONNECT_TIMEOUT_MS
        readTimeout = ALLOWLIST_READ_TIMEOUT_MS
        setRequestProperty("Authorization", "Bearer $normalized")
      }
      val code = connection.responseCode
      when {
        code == HttpURLConnection.HTTP_OK -> HfTokenVerificationResult.Valid
        code == HttpURLConnection.HTTP_UNAUTHORIZED || code == HttpURLConnection.HTTP_FORBIDDEN ->
          HfTokenVerificationResult.Rejected(code)
        else -> HfTokenVerificationResult.Unreachable
      }
    } catch (_: Exception) {
      HfTokenVerificationResult.Unreachable
    } finally {
      connection?.disconnect()
    }
  }

  fun readStoredHfToken(): String? {
    val data = dataStoreRepository.readAccessTokenData() ?: return null
    val normalized = normalizeHfToken(data.accessToken)
    return normalized.takeIf { it.isNotBlank() }
  }

  fun saveHfToken(token: String) {
    val normalized = normalizeHfToken(token)
    if (normalized.isEmpty()) {
      dataStoreRepository.clearAccessTokenData()
    } else {
      // Manual PATs do not carry an OAuth expiry; store far-future expiration so existing UI/repo checks accept it.
      dataStoreRepository.saveAccessTokenData(
        accessToken = normalized,
        refreshToken = "",
        expiresAt = Long.MAX_VALUE / 2,
      )
    }
  }
}
