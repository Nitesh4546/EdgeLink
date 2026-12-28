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

import android.os.Build
import android.util.Log
import com.google.ai.edge.gallery.BuildConfig
import com.google.ai.edge.gallery.data.ModelDownloadStatusType
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondText
import io.ktor.server.response.respondTextWriter
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeStringUtf8
import java.io.ByteArrayOutputStream
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.routing
import java.io.IOException
import java.io.Writer
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

private const val TAG = "AGEmbeddedHttpServer"
private const val BIND_HOST = "127.0.0.1"
private const val BIND_PORT = 8080
private const val SSE_HEARTBEAT_MS = 15_000L
private const val CHAT_SSE_HEARTBEAT_MS = 200L

internal const val MAX_BODY_BYTES_DEFAULT = 256 * 1024
internal const val MAX_BODY_BYTES_TOKEN = 4 * 1024
internal const val MAX_CHAT_TITLE_CHARS = 200
internal const val MAX_SYSTEM_PROMPT_CHARS = 16 * 1024
internal const val MAX_MESSAGE_CONTENT_CHARS = 64 * 1024
internal const val MAX_CHAT_MESSAGES_COUNT = 200

internal class RequestPayloadTooLargeException(
  val limitBytes: Int,
  val observedBytes: Long,
) : IOException("Request body exceeds maximum allowed size of $limitBytes bytes (observed $observedBytes).")

internal suspend fun readLimitedBodyText(
  channel: ByteReadChannel,
  declaredContentLength: Long?,
  maxBytes: Int,
): String {
  if (declaredContentLength != null && declaredContentLength > maxBytes) {
    throw RequestPayloadTooLargeException(maxBytes, declaredContentLength)
  }
  val out = ByteArrayOutputStream(minOf(declaredContentLength?.toInt()?.coerceAtLeast(0) ?: 1024, maxBytes))
  val buffer = ByteArray(8 * 1024)
  var total = 0
  while (!channel.isClosedForRead) {
    val maxToRead = minOf(buffer.size, (maxBytes - total) + 1)
    val read = channel.readAvailable(buffer, 0, maxToRead)
    if (read < 0) break
    if (read == 0) continue
    total += read
    if (total > maxBytes) {
      throw RequestPayloadTooLargeException(maxBytes, total.toLong())
    }
    out.write(buffer, 0, read)
  }
  return out.toByteArray().toString(Charsets.UTF_8)
}

internal fun validateChatFieldLimits(
  title: String? = null,
  systemPrompt: String? = null,
  content: String? = null,
  messages: List<String>? = null,
): String? {
  if (title != null && title.length > MAX_CHAT_TITLE_CHARS) {
    return "title exceeds maximum length of $MAX_CHAT_TITLE_CHARS characters."
  }
  if (systemPrompt != null && systemPrompt.length > MAX_SYSTEM_PROMPT_CHARS) {
    return "systemPrompt exceeds maximum length of $MAX_SYSTEM_PROMPT_CHARS characters."
  }
  if (content != null && content.length > MAX_MESSAGE_CONTENT_CHARS) {
    return "message content exceeds maximum length of $MAX_MESSAGE_CONTENT_CHARS characters."
  }
  if (messages != null) {
    if (messages.size > MAX_CHAT_MESSAGES_COUNT) {
      return "messages exceeds maximum count of $MAX_CHAT_MESSAGES_COUNT entries."
    }
    if (messages.any { it.length > MAX_MESSAGE_CONTENT_CHARS }) {
      return "message content exceeds maximum length of $MAX_MESSAGE_CONTENT_CHARS characters."
    }
  }
  return null
}

/**
 * Localhost-only Ktor CIO HTTP server bound strictly to `127.0.0.1:8080`.
 *
 * Every request requires `Authorization: Bearer <token>` matching the in-memory token held by
 * [ServerSessionManager].
 */
@Singleton
class EmbeddedHttpServer
@Inject
constructor(
  private val sessionManager: ServerSessionManager,
  private val healthMonitor: DeviceHealthMonitor,
  private val modelCatalog: ServerModelCatalog,
  private val downloadCoordinator: ServerDownloadCoordinator,
  private val runtimeCoordinator: ServerRuntimeCoordinator,
  private val chatHistoryStore: ServerChatHistoryStore,
) {
  private val json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
  }

  private var server: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null

  @Synchronized
  fun start() {
    if (server != null) return
    Log.i(TAG, "Starting Ktor CIO server on $BIND_HOST:$BIND_PORT")
    val created =
      embeddedServer(CIO, port = BIND_PORT, host = BIND_HOST) {
        intercept(ApplicationCallPipeline.Plugins) {
          val authHeader = call.request.headers[HttpHeaders.Authorization]
          val isReconnectPoke =
            call.request.httpMethod == HttpMethod.Post &&
              call.request.path() == "/api/pair/reconnect"
          val authorized =
            if (isReconnectPoke) {
              sessionManager.canAcceptReconnectRequest(authHeader)
            } else {
              sessionManager.validateAuthorizationHeader(authHeader)
            }
          if (!authorized) {
            call.respondJson(
              HttpStatusCode.Unauthorized,
              ApiErrorResponse(
                error = "unauthorized",
                message = "Missing or invalid bearer token",
              ),
            )
            finish()
            return@intercept
          }
        }

        routing {
          post("/api/pair/reconnect") {
            val requested = sessionManager.requestHandshakeReconnect()
            val code = if (requested) HttpStatusCode.Accepted else HttpStatusCode.OK
            call.respondText(
              text = """{"requested":$requested}""",
              contentType = ContentType.Application.Json,
              status = code,
            )
          }

          get("/api/status") {
            modelCatalog.ensureLoaded()
            val memory = healthMonitor.readMemorySnapshot()
            val battery = healthMonitor.readBatterySnapshot()
            val thermal = healthMonitor.readThermalSnapshot()
            val loaded = modelCatalog.loadedModelState
            val taskSummaries = modelCatalog.getTaskSummaries()

            val response =
              DeviceStatusResponse(
                deviceId = healthMonitor.getDeviceId(),
                deviceName = healthMonitor.getDeviceDisplayName(),
                model = Build.MODEL.orEmpty(),
                androidVersion = Build.VERSION.RELEASE.orEmpty(),
                appVersion = BuildConfig.VERSION_NAME,
                usbConnected = sessionManager.isUsbConnected,
                paired = sessionManager.isPaired,
                loadedModel = loaded?.model?.name,
                loadedModelTaskId = loaded?.taskId,
                freeRamMb = memory.availMemMb,
                availMemMb = memory.availMemMb,
                totalRamMb = memory.totalMemMb,
                lowMemory = memory.lowMemory,
                batteryPercent = battery.percent,
                batteryTempC = battery.tempCelsius,
                batteryOptimized = healthMonitor.isBatteryOptimized(),
                thermalStatus = thermal.statusLabel,
                thermalStatusCode = thermal.statusCode,
                thermalHeadroom = thermal.headroom,
                defaultBackend = healthMonitor.defaultBackend().label,
                recommendedMaxTokens = healthMonitor.recommendedMaxTokens(),
                maxTokensMin = MIN_ALLOWED_TOKENS,
                maxTokensMax = healthMonitor.maxAllowedTokens(),
                allowlistSource = modelCatalog.allowlistSource,
                supportedTasks = taskSummaries.filter { it.supported }.map { it.id },
                unsupportedTasks = taskSummaries.filter { !it.supported },
              )
            call.respondJson(HttpStatusCode.OK, response)
          }

          get("/api/tasks") {
            val refresh = call.request.queryParameters["refresh"]?.toBooleanStrictOrNull() ?: false
            call.respondJson(HttpStatusCode.OK, modelCatalog.getTasksResponse(refresh = refresh))
          }

          get("/api/models") {
            val refresh = call.request.queryParameters["refresh"]?.toBooleanStrictOrNull() ?: false
            call.respondJson(
              HttpStatusCode.OK,
              downloadCoordinator.buildModelsResponse(refresh = refresh),
            )
          }

          get("/api/hf-token") {
            val configured = withContext(Dispatchers.IO) { modelCatalog.hasHfToken() }
            call.respondJson(
              HttpStatusCode.OK,
              HfTokenStatusResponse(
                configured = configured,
                message =
                  if (configured) {
                    "Hugging Face token is configured on phone."
                  } else {
                    "No Hugging Face token saved."
                  },
              ),
            )
          }

          put("/api/hf-token") {
            val bodyText = receiveTextOrRespondTooLarge(call, MAX_BODY_BYTES_TOKEN) ?: return@put
            val req =
              try {
                json.decodeFromString<SetHfTokenRequest>(bodyText)
              } catch (_: Exception) {
                call.respondJson(
                  HttpStatusCode.BadRequest,
                  ApiErrorResponse(
                    error = "invalid_request",
                    message = "Expected JSON body with non-empty 'token' field.",
                  ),
                )
                return@put
              }
            val normalizedToken = modelCatalog.normalizeHfToken(req.token)
            if (normalizedToken.isBlank()) {
              call.respondJson(
                HttpStatusCode.BadRequest,
                ApiErrorResponse(
                  error = "invalid_token",
                  message = "Hugging Face token must not be empty.",
                ),
              )
              return@put
            }
            val verification = withContext(Dispatchers.IO) { modelCatalog.verifyHfToken(normalizedToken) }
            if (verification is HfTokenVerificationResult.Rejected) {
              Log.w(
                TAG,
                "Rejected Hugging Face token verification (HTTP ${verification.httpCode}, value redacted)",
              )
              call.respondJson(
                HttpStatusCode.BadRequest,
                ApiErrorResponse(
                  error = "invalid_hf_token",
                  message =
                    "Hugging Face rejected this token (HTTP ${verification.httpCode}). Generate a valid Read token starting with hf_ at huggingface.co/settings/tokens and try again.",
                ),
              )
              return@put
            }
            withContext(Dispatchers.IO) {
              modelCatalog.saveHfToken(normalizedToken)
            }
            downloadCoordinator.clearAuthFailureMarkers()
            Log.i(TAG, "Updated Hugging Face access token in local DataStore (value redacted)")
            call.respondJson(
              HttpStatusCode.OK,
              HfTokenStatusResponse(
                configured = true,
                message =
                  if (verification == HfTokenVerificationResult.Valid) {
                    "Hugging Face token verified and saved."
                  } else {
                    "Hugging Face token saved (offline; verification skipped)."
                  },
              ),
            )
          }

          delete("/api/hf-token") {
            withContext(Dispatchers.IO) {
              modelCatalog.saveHfToken("")
            }
            downloadCoordinator.clearAuthFailureMarkers()
            Log.i(TAG, "Cleared Hugging Face access token from local DataStore")
            call.respondJson(
              HttpStatusCode.OK,
              HfTokenStatusResponse(
                configured = false,
                message = "Hugging Face token cleared.",
              ),
            )
          }

          get("/api/downloads/events") {
            streamDownloadEvents(call = call, filterModelName = null)
          }

          get("/api/models/{name}/download") {
            val modelKey = call.parameters["name"].orEmpty()
            modelCatalog.ensureLoaded()
            val entry = modelCatalog.findModel(modelKey)
            if (entry == null) {
              call.respondJson(
                HttpStatusCode.NotFound,
                ApiErrorResponse(error = "not_found", message = "Model '$modelKey' not found."),
              )
              return@get
            }
            call.respondJson(
              HttpStatusCode.OK,
              downloadCoordinator.getDownloadStatusDto(entry.model),
            )
          }

          get("/api/models/{name}/download/events") {
            val modelKey = call.parameters["name"].orEmpty()
            modelCatalog.ensureLoaded()
            val entry = modelCatalog.findModel(modelKey)
            if (entry == null) {
              call.respondJson(
                HttpStatusCode.NotFound,
                ApiErrorResponse(error = "not_found", message = "Model '$modelKey' not found."),
              )
              return@get
            }
            streamDownloadEvents(call = call, filterModelName = entry.model.name)
          }

          post("/api/models/{name}/download") {
            val modelKey = call.parameters["name"].orEmpty()
            val bodyText = receiveTextOrRespondTooLarge(call) ?: return@post
            val req =
              if (bodyText.isBlank()) {
                StartDownloadRequest()
              } else {
                try {
                  json.decodeFromString<StartDownloadRequest>(bodyText)
                } catch (_: Exception) {
                  call.respondJson(
                    HttpStatusCode.BadRequest,
                    ApiErrorResponse(
                      error = "invalid_request",
                      message = "Invalid JSON payload for download request.",
                    ),
                  )
                  return@post
                }
              }

            when (val outcome = downloadCoordinator.startDownload(modelKey, req)) {
              is StartDownloadOutcome.Success ->
                call.respondJson(HttpStatusCode.Accepted, outcome.response)
              is StartDownloadOutcome.NotFound ->
                call.respondJson(
                  HttpStatusCode.NotFound,
                  ApiErrorResponse(error = "not_found", message = outcome.message),
                )
              is StartDownloadOutcome.InsufficientStorage ->
                call.respondJson(
                  HttpStatusCode.InsufficientStorage,
                  ApiErrorResponse(error = "insufficient_storage", message = outcome.message),
                )
            }
          }

          delete("/api/models/{name}/download") {
            val modelKey = call.parameters["name"].orEmpty()
            val cancelled = downloadCoordinator.cancelDownload(modelKey)
            if (cancelled == null) {
              call.respondJson(
                HttpStatusCode.NotFound,
                ApiErrorResponse(error = "not_found", message = "Model '$modelKey' not found."),
              )
              return@delete
            }
            call.respondJson(HttpStatusCode.OK, cancelled)
          }

          delete("/api/models/{name}") {
            val modelKey = call.parameters["name"].orEmpty()
            when (val outcome = downloadCoordinator.deleteModel(modelKey)) {
              is DeleteModelOutcome.Success ->
                call.respondJson(HttpStatusCode.OK, outcome.response)
              is DeleteModelOutcome.NotFound ->
                call.respondJson(
                  HttpStatusCode.NotFound,
                  ApiErrorResponse(error = "not_found", message = outcome.message),
                )
              is DeleteModelOutcome.Conflict ->
                call.respondJson(
                  HttpStatusCode.Conflict,
                  ApiErrorResponse(error = "conflict", message = outcome.message),
                )
            }
          }

          get("/api/models/runtime") {
            modelCatalog.ensureLoaded()
            call.respondJson(HttpStatusCode.OK, runtimeCoordinator.getRuntimeResponse())
          }

          post("/api/models/{name}/load") {
            val modelKey = call.parameters["name"].orEmpty()
            val queryForce = call.request.queryParameters["force"]?.toBooleanStrictOrNull() ?: false
            val bodyText = receiveTextOrRespondTooLarge(call) ?: return@post
            val parsedReq =
              if (bodyText.isBlank()) {
                LoadModelRequest()
              } else {
                try {
                  json.decodeFromString<LoadModelRequest>(bodyText)
                } catch (_: Exception) {
                  call.respondJson(
                    HttpStatusCode.BadRequest,
                    ApiErrorResponse(
                      error = "invalid_request",
                      message = "Invalid JSON payload for load request.",
                    ),
                  )
                  return@post
                }
              }
            val req = if (queryForce && !parsedReq.force) parsedReq.copy(force = true) else parsedReq

            when (val outcome = runtimeCoordinator.loadModel(modelKey, req)) {
              is LoadModelOutcome.Success ->
                call.respondJson(HttpStatusCode.OK, outcome.response)
              is LoadModelOutcome.NotFound ->
                call.respondJson(
                  HttpStatusCode.NotFound,
                  ApiErrorResponse(error = "not_found", message = outcome.message),
                )
              is LoadModelOutcome.InvalidRequest ->
                call.respondJson(
                  HttpStatusCode.BadRequest,
                  ApiErrorResponse(error = "invalid_request", message = outcome.message),
                )
              is LoadModelOutcome.Conflict ->
                call.respondJson(
                  HttpStatusCode.Conflict,
                  ApiErrorResponse(error = "conflict", message = outcome.message),
                )
              is LoadModelOutcome.PreflightRejected ->
                call.respondJson(
                  HttpStatusCode.fromValue(outcome.httpStatusCode),
                  ApiErrorResponse(
                    error = outcome.errorCode,
                    message = outcome.message,
                    preflight = outcome.runtime.preflight,
                    canForce = outcome.canForce,
                  ),
                )
              is LoadModelOutcome.Failure ->
                call.respondJson(
                  HttpStatusCode.InsufficientStorage,
                  ApiErrorResponse(
                    error = outcome.errorCode,
                    message = outcome.message,
                    preflight = outcome.runtime.preflight,
                    canForce = false,
                  ),
                )
            }
          }

          post("/api/models/unload") {
            when (val outcome = runtimeCoordinator.unloadModel()) {
              is UnloadModelOutcome.Success ->
                call.respondJson(HttpStatusCode.OK, outcome.response)
              is UnloadModelOutcome.Busy ->
                call.respondJson(
                  HttpStatusCode.Conflict,
                  ApiErrorResponse(
                    error = "inference_busy",
                    message = outcome.message,
                  ),
                )
            }
          }

          post("/api/chat") {
            val bodyText = receiveTextOrRespondTooLarge(call) ?: return@post
            if (bodyText.isBlank()) {
              call.respondJson(
                HttpStatusCode.BadRequest,
                ApiErrorResponse(
                  error = "invalid_request",
                  message = "Chat request body is required.",
                ),
              )
              return@post
            }
            val req =
              try {
                json.decodeFromString<ChatRequest>(bodyText)
              } catch (_: Exception) {
                call.respondJson(
                  HttpStatusCode.BadRequest,
                  ApiErrorResponse(
                    error = "invalid_request",
                    message = "Invalid JSON payload for chat request.",
                  ),
                )
                return@post
              }
            val fieldErr =
              validateChatFieldLimits(
                systemPrompt = req.systemInstruction,
                content = req.prompt,
              )
            if (fieldErr != null) {
              call.respondJson(
                HttpStatusCode.BadRequest,
                ApiErrorResponse(error = "invalid_request", message = fieldErr),
              )
              return@post
            }

            when (val outcome = runtimeCoordinator.startChatTurn(req)) {
              is StartChatOutcome.InvalidRequest ->
                call.respondJson(
                  HttpStatusCode.BadRequest,
                  ApiErrorResponse(error = "invalid_request", message = outcome.message),
                )
              is StartChatOutcome.Conflict ->
                call.respondJson(
                  HttpStatusCode.Conflict,
                  ApiErrorResponse(error = "conflict", message = outcome.message),
                )
              is StartChatOutcome.ThermalRejected ->
                call.respondJson(
                  HttpStatusCode.ServiceUnavailable,
                  ApiErrorResponse(error = "thermal_throttling", message = outcome.message),
                )
              is StartChatOutcome.PromptTooLong ->
                call.respondJson(
                  HttpStatusCode.PayloadTooLarge,
                  ApiErrorResponse(
                    error = "prompt_too_long",
                    message = outcome.message,
                    estimatedTokens = outcome.estimatedTokens,
                    maxTokensLimit = outcome.limit,
                  ),
                )
              is StartChatOutcome.StreamReady -> {
                streamChatTurn(call, outcome.events)
              }
            }
          }

          post("/api/chat/stop") {
            val res = runtimeCoordinator.stopGeneration()
            call.respondJson(HttpStatusCode.OK, res)
          }

          post("/api/chat/reset") {
            val bodyText = receiveTextOrRespondTooLarge(call) ?: return@post
            val req =
              if (bodyText.isBlank()) {
                ResetConversationRequest()
              } else {
                try {
                  json.decodeFromString<ResetConversationRequest>(bodyText)
                } catch (_: Exception) {
                  call.respondJson(
                    HttpStatusCode.BadRequest,
                    ApiErrorResponse(
                      error = "invalid_request",
                      message = "Invalid JSON payload for chat reset request.",
                    ),
                  )
                  return@post
                }
              }
            val resetFieldErr = validateChatFieldLimits(systemPrompt = req.systemInstruction)
            if (resetFieldErr != null) {
              call.respondJson(
                HttpStatusCode.BadRequest,
                ApiErrorResponse(error = "invalid_request", message = resetFieldErr),
              )
              return@post
            }

            when (val outcome = runtimeCoordinator.resetConversation(req)) {
              is ResetChatOutcome.Success -> call.respondJson(HttpStatusCode.OK, outcome.response)
              is ResetChatOutcome.InvalidRequest ->
                call.respondJson(
                  HttpStatusCode.BadRequest,
                  ApiErrorResponse(error = "invalid_request", message = outcome.message),
                )
              is ResetChatOutcome.Conflict ->
                call.respondJson(
                  HttpStatusCode.Conflict,
                  ApiErrorResponse(error = "conflict", message = outcome.message),
                )
            }
          }

          get("/api/chats") {
            val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 50
            val offset = call.request.queryParameters["offset"]?.toIntOrNull() ?: 0
            call.respondJson(HttpStatusCode.OK, chatHistoryStore.listChats(limit = limit, offset = offset))
          }

          get("/api/chats/search") {
            val q = call.request.queryParameters["q"].orEmpty()
            val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 50
            call.respondJson(HttpStatusCode.OK, chatHistoryStore.searchChats(query = q, limit = limit))
          }

          get("/api/chats/{id}") {
            val chatId = call.parameters["id"].orEmpty()
            val detail = chatHistoryStore.getChat(chatId)
            if (detail == null) {
              call.respondJson(
                HttpStatusCode.NotFound,
                ApiErrorResponse(error = "not_found", message = "Chat '$chatId' not found."),
              )
            } else {
              call.respondJson(HttpStatusCode.OK, detail)
            }
          }

          post("/api/chats") {
            val bodyText = receiveTextOrRespondTooLarge(call) ?: return@post
            val req =
              if (bodyText.isBlank()) {
                CreateChatRequest()
              } else {
                try {
                  json.decodeFromString<CreateChatRequest>(bodyText)
                } catch (_: Exception) {
                  call.respondJson(
                    HttpStatusCode.BadRequest,
                    ApiErrorResponse(
                      error = "invalid_request",
                      message = "Invalid JSON payload for chat creation.",
                    ),
                  )
                  return@post
                }
              }
            val fieldErr =
              validateChatFieldLimits(
                title = req.title,
                systemPrompt = req.systemPrompt,
                messages = req.messages.map { it.content },
              )
            if (fieldErr != null) {
              call.respondJson(
                HttpStatusCode.BadRequest,
                ApiErrorResponse(error = "invalid_request", message = fieldErr),
              )
              return@post
            }
            val rt = runtimeCoordinator.getRuntimeResponse()
            val created =
              chatHistoryStore.createChat(
                request = req,
                defaultModelId = rt.modelName.orEmpty(),
                defaultTaskId = rt.taskId ?: "llm_chat",
              )
            val detail =
              chatHistoryStore.getChat(created.id)
                ?: ChatDetailResponse(chat = created, messages = emptyList())
            call.respondJson(HttpStatusCode.Created, detail)
          }

          patch("/api/chats/{id}") {
            val chatId = call.parameters["id"].orEmpty()
            val bodyText = receiveTextOrRespondTooLarge(call) ?: return@patch
            val req =
              try {
                json.decodeFromString<UpdateChatRequest>(bodyText)
              } catch (_: Exception) {
                call.respondJson(
                  HttpStatusCode.BadRequest,
                  ApiErrorResponse(
                    error = "invalid_request",
                    message = "Invalid JSON payload for chat update.",
                  ),
                )
                return@patch
              }
            val patchFieldErr = validateChatFieldLimits(title = req.title)
            if (patchFieldErr != null) {
              call.respondJson(
                HttpStatusCode.BadRequest,
                ApiErrorResponse(error = "invalid_request", message = patchFieldErr),
              )
              return@patch
            }
            val updated = chatHistoryStore.updateChat(chatId, req)
            if (updated == null) {
              call.respondJson(
                HttpStatusCode.NotFound,
                ApiErrorResponse(error = "not_found", message = "Chat '$chatId' not found."),
              )
            } else {
              call.respondJson(HttpStatusCode.OK, updated)
            }
          }

          delete("/api/chats/{id}") {
            val chatId = call.parameters["id"].orEmpty()
            val deleted = chatHistoryStore.deleteChat(chatId)
            if (!deleted) {
              call.respondJson(
                HttpStatusCode.NotFound,
                ApiErrorResponse(error = "not_found", message = "Chat '$chatId' not found."),
              )
            } else {
              call.respondJson(HttpStatusCode.OK, DeleteChatResponse(id = chatId, deleted = true))
            }
          }

          delete("/api/chats") {
            val deletedCount = chatHistoryStore.clearAll()
            call.respondJson(HttpStatusCode.OK, ClearChatsResponse(deletedCount = deletedCount))
          }

          get("/v1/models") {
            val refresh = call.request.queryParameters["refresh"]?.toBooleanStrictOrNull() ?: false
            val catalog = downloadCoordinator.buildModelsResponse(refresh = refresh)
            val available =
              catalog.models.filter {
                it.loaded || it.downloadStatus.status == ModelDownloadStatusType.SUCCEEDED.name
              }
            val listSource = available.ifEmpty { catalog.models }
            call.respondJson(
              HttpStatusCode.OK,
              OpenAiModelsResponse(
                data =
                  listSource.map { model ->
                    OpenAiModelDto(
                      id = model.name,
                      loaded = model.loaded,
                      downloaded = model.downloadStatus.status == ModelDownloadStatusType.SUCCEEDED.name,
                    )
                  }
              ),
            )
          }

          post("/v1/chat/completions") {
            handleOpenAiChatCompletions(call)
          }
        }
      }
    created.start(wait = false)
    server = created
    Log.i(TAG, "Ktor CIO server listening on http://$BIND_HOST:$BIND_PORT")
  }

  @Synchronized
  fun stop() {
    val active = server ?: return
    server = null
    try {
      active.stop(gracePeriodMillis = 500, timeoutMillis = 2_000)
    } catch (e: Exception) {
      Log.w(TAG, "Error stopping HTTP server: ${e.message}")
    }
  }

  private suspend fun receiveTextOrRespondTooLarge(
    call: ApplicationCall,
    maxBytes: Int = MAX_BODY_BYTES_DEFAULT,
    openAiFormat: Boolean = false,
  ): String? {
    val declaredLength = call.request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
    return try {
      readLimitedBodyText(
        channel = call.receiveChannel(),
        declaredContentLength = declaredLength,
        maxBytes = maxBytes,
      )
    } catch (e: RequestPayloadTooLargeException) {
      call.response.header(HttpHeaders.Connection, "close")
      if (openAiFormat) {
        respondOpenAiError(
          call,
          HttpStatusCode.PayloadTooLarge,
          message = e.message ?: "Request body exceeds maximum allowed size of $maxBytes bytes.",
          type = "invalid_request_error",
          code = "payload_too_large",
        )
      } else {
        call.respondJson(
          HttpStatusCode.PayloadTooLarge,
          ApiErrorResponse(
            error = "payload_too_large",
            message = e.message ?: "Request body exceeds maximum allowed size of $maxBytes bytes.",
          ),
        )
      }
      null
    }
  }

  private suspend fun handleOpenAiChatCompletions(call: ApplicationCall) {
    val bodyText = receiveTextOrRespondTooLarge(call, openAiFormat = true) ?: return
    if (bodyText.isBlank()) {
      respondOpenAiError(
        call,
        HttpStatusCode.BadRequest,
        message = "Request body must not be empty.",
        type = "invalid_request_error",
        code = "invalid_request",
      )
      return
    }
    val req =
      try {
        json.decodeFromString<OpenAiChatCompletionRequest>(bodyText)
      } catch (e: Exception) {
        respondOpenAiError(
          call,
          HttpStatusCode.BadRequest,
          message = "Invalid JSON payload: ${e.message}",
          type = "invalid_request_error",
          code = "invalid_json",
        )
        return
      }

    val parsed =
      parseOpenAiMessages(req.messages)
        ?: run {
          respondOpenAiError(
            call,
            HttpStatusCode.BadRequest,
            message =
              "Invalid messages array: must end with a non-empty 'user' message and contain valid text content.",
            type = "invalid_request_error",
            code = "invalid_messages",
          )
          return
        }

    val openAiFieldErr =
      validateChatFieldLimits(
        systemPrompt = parsed.systemInstruction,
        content = parsed.prompt,
        messages = parsed.historyPairs.flatMap { listOf(it.first, it.second) } + parsed.prompt,
      )
    if (openAiFieldErr != null || req.messages.size > MAX_CHAT_MESSAGES_COUNT) {
      respondOpenAiError(
        call,
        HttpStatusCode.BadRequest,
        message = openAiFieldErr ?: "messages exceeds maximum count of $MAX_CHAT_MESSAGES_COUNT entries.",
        type = "invalid_request_error",
        code = "invalid_request",
      )
      return
    }

    val requestedMaxCompletionTokens = req.maxCompletionTokens ?: req.maxTokens
    if (requestedMaxCompletionTokens != null && requestedMaxCompletionTokens <= 0) {
      respondOpenAiError(
        call,
        HttpStatusCode.BadRequest,
        message = "max_tokens must be a positive integer.",
        type = "invalid_request_error",
        code = "invalid_request",
      )
      return
    }

    val saveChat = "true".equals(call.request.headers["X-Save-Chat"], ignoreCase = true)
    val requestedChatId = call.request.headers["X-Chat-Id"]?.trim()?.takeIf { it.isNotEmpty() }
    val chatRequest =
      ChatRequest(
        prompt = parsed.prompt,
        chatId = if (saveChat) requestedChatId else null,
        systemInstruction = parsed.systemInstruction,
        temperature = req.temperature,
        topK = req.topK,
        topP = req.topP,
        // LiteRT maxTokens is total KV cache window (>= 128), while OpenAI max_tokens is output budget.
        maxTokens = null,
      )

    when (
      val outcome =
        runtimeCoordinator.startChatTurn(
          request = chatRequest,
          expectedModelName = req.model,
          overrideHistoryPairs = parsed.historyPairs,
          persistToHistory = saveChat,
        )
    ) {
      is StartChatOutcome.InvalidRequest ->
        respondOpenAiError(
          call,
          HttpStatusCode.BadRequest,
          message = outcome.message,
          type = "invalid_request_error",
          code = "invalid_request",
        )
      is StartChatOutcome.Conflict ->
        respondOpenAiError(
          call,
          HttpStatusCode.Conflict,
          message = outcome.message,
          type = "conflict_error",
          code = "model_conflict",
        )
      is StartChatOutcome.ThermalRejected ->
        respondOpenAiError(
          call,
          HttpStatusCode.ServiceUnavailable,
          message = outcome.message,
          type = "server_error",
          code = "thermal_throttling",
        )
      is StartChatOutcome.PromptTooLong ->
        respondOpenAiError(
          call,
          HttpStatusCode.PayloadTooLarge,
          message = outcome.message,
          type = "invalid_request_error",
          code = "prompt_too_long",
        )
      is StartChatOutcome.StreamReady -> {
        val estimatedPromptTokens = estimateOpenAiInputTokens(parsed)
        call.response.header("X-Token-Count-Estimated", "true")
        val completionId = "chatcmpl-${UUID.randomUUID().toString().replace("-", "").take(24)}"
        val createdSec = System.currentTimeMillis() / 1000L
        if (req.stream) {
          streamOpenAiChatTurn(
            call = call,
            completionId = completionId,
            createdSec = createdSec,
            estimatedPromptTokens = estimatedPromptTokens,
            maxCompletionTokens = requestedMaxCompletionTokens,
            includeUsage = req.streamOptions?.includeUsage == true,
            events = outcome.events,
          )
        } else {
          handleOpenAiNonStreaming(
            call = call,
            completionId = completionId,
            createdSec = createdSec,
            estimatedPromptTokens = estimatedPromptTokens,
            maxCompletionTokens = requestedMaxCompletionTokens,
            events = outcome.events,
          )
        }
      }
    }
  }

  private data class ParsedOpenAiConversation(
    val systemInstruction: String?,
    val historyPairs: List<Pair<String, String>>,
    val prompt: String,
  )

  private fun parseOpenAiMessages(
    messages: List<OpenAiChatMessageInput>,
  ): ParsedOpenAiConversation? {
    if (messages.isEmpty()) return null
    val systemParts = mutableListOf<String>()
    val conversational = mutableListOf<Pair<String, String>>()
    for (msg in messages) {
      val role = msg.role.trim().lowercase()
      val text = extractOpenAiMessageText(msg.content) ?: return null
      when (role) {
        "system", "developer" -> if (text.isNotBlank()) systemParts.add(text.trim())
        "user", "assistant" -> conversational.add(role to text)
        else -> return null
      }
    }
    if (conversational.isEmpty()) return null
    val last = conversational.last()
    if (last.first != "user" || last.second.isBlank()) return null

    val historyPairs = mutableListOf<Pair<String, String>>()
    var pendingUser: String? = null
    for (i in 0 until conversational.size - 1) {
      val (role, text) = conversational[i]
      when (role) {
        "user" -> pendingUser = text
        "assistant" -> {
          val u = pendingUser
          if (u != null && text.isNotEmpty()) {
            historyPairs.add(u to text)
            pendingUser = null
          }
        }
      }
    }
    return ParsedOpenAiConversation(
      systemInstruction = systemParts.takeIf { it.isNotEmpty() }?.joinToString("\n\n"),
      historyPairs = historyPairs,
      prompt = last.second,
    )
  }

  private fun extractOpenAiMessageText(content: JsonElement?): String? {
    if (content == null || content is JsonNull) return ""
    return when (content) {
      is JsonPrimitive -> if (content.isString) content.content else content.contentOrNull ?: ""
      is JsonArray -> {
        val parts = mutableListOf<String>()
        for (item in content) {
          if (item !is JsonObject) return null
          val type = (item["type"] as? JsonPrimitive)?.contentOrNull
          if (type == "text") {
            val text = (item["text"] as? JsonPrimitive)?.contentOrNull ?: return null
            parts.add(text)
          }
        }
        parts.joinToString("\n")
      }
      else -> null
    }
  }

  private fun estimateOpenAiInputTokens(parsed: ParsedOpenAiConversation): Int {
    var total = runtimeCoordinator.estimatePromptTokens(parsed.prompt)
    parsed.systemInstruction?.let { total += runtimeCoordinator.estimatePromptTokens(it) }
    for ((u, a) in parsed.historyPairs) {
      total += runtimeCoordinator.estimatePromptTokens(u) + runtimeCoordinator.estimatePromptTokens(a)
    }
    return total
  }

  private suspend fun handleOpenAiNonStreaming(
    call: ApplicationCall,
    completionId: String,
    createdSec: Long,
    estimatedPromptTokens: Int,
    maxCompletionTokens: Int?,
    events: kotlinx.coroutines.flow.Flow<ChatTurnEvent>,
  ) {
    var resolvedModel = "unknown"
    var finalText = ""
    var failure: ChatTurnEvent.Failed? = null
    var doneEvent: ChatTurnEvent.Done? = null
    var hitLengthLimit = false
    val fallbackBuffer = StringBuilder()

    try {
      events.collect { event ->
        when (event) {
          is ChatTurnEvent.Started -> resolvedModel = event.info.modelName
          is ChatTurnEvent.Token -> {
            fallbackBuffer.append(event.data.token)
            if (
              maxCompletionTokens != null &&
                !hitLengthLimit &&
                runtimeCoordinator.estimatePromptTokens(fallbackBuffer.toString()) >= maxCompletionTokens
            ) {
              hitLengthLimit = true
              runtimeCoordinator.cancelActiveTurnOnDisconnect()
            }
          }
          is ChatTurnEvent.Done -> {
            doneEvent = event
            finalText = event.info.finalResponse
          }
          is ChatTurnEvent.Failed -> failure = event
        }
      }
    } catch (e: CancellationException) {
      runtimeCoordinator.cancelActiveTurnOnDisconnect()
      throw e
    }

    val err = failure
    if (err != null) {
      respondOpenAiError(
        call,
        HttpStatusCode.InternalServerError,
        message = err.message,
        type = "server_error",
        code = err.error,
      )
      return
    }

    val content = if (doneEvent != null && !hitLengthLimit) finalText else fallbackBuffer.toString()
    val completionTokens = runtimeCoordinator.estimatePromptTokens(content)
    call.respondJson(
      HttpStatusCode.OK,
      OpenAiChatCompletionResponse(
        id = completionId,
        created = createdSec,
        model = resolvedModel,
        choices =
          listOf(
            OpenAiChoice(
              index = 0,
              message = OpenAiAssistantMessage(content = content),
              finishReason = if (hitLengthLimit) "length" else "stop",
            )
          ),
        usage =
          OpenAiUsage(
            promptTokens = estimatedPromptTokens,
            completionTokens = completionTokens,
            totalTokens = estimatedPromptTokens + completionTokens,
          ),
      ),
    )
  }

  private suspend fun streamOpenAiChatTurn(
    call: ApplicationCall,
    completionId: String,
    createdSec: Long,
    estimatedPromptTokens: Int,
    maxCompletionTokens: Int?,
    includeUsage: Boolean,
    events: kotlinx.coroutines.flow.Flow<ChatTurnEvent>,
  ) {
    var resolvedModel = "unknown"
    var hitLengthLimit = false
    val streamedBuffer = StringBuilder()
    streamEventsWithDisconnectGuard(call, events) { channel, writeMutex, event ->
      when (event) {
        is ChatTurnEvent.Started -> {
          resolvedModel = event.info.modelName
          val chunk =
            OpenAiChatCompletionChunk(
              id = completionId,
              created = createdSec,
              model = resolvedModel,
              choices =
                listOf(
                  OpenAiStreamChoice(
                    delta = OpenAiDelta(role = "assistant", content = ""),
                    finishReason = null,
                  )
                ),
            )
          writeOpenAiDataToChannel(channel, writeMutex, json.encodeToString(chunk))
        }
        is ChatTurnEvent.Token -> {
          if (event.data.token.isNotEmpty() && !hitLengthLimit) {
            streamedBuffer.append(event.data.token)
            val chunk =
              OpenAiChatCompletionChunk(
                id = completionId,
                created = createdSec,
                model = resolvedModel,
                choices =
                  listOf(
                    OpenAiStreamChoice(
                      delta = OpenAiDelta(content = event.data.token),
                      finishReason = null,
                    )
                  ),
              )
            writeOpenAiDataToChannel(channel, writeMutex, json.encodeToString(chunk))
            if (
              maxCompletionTokens != null &&
                runtimeCoordinator.estimatePromptTokens(streamedBuffer.toString()) >= maxCompletionTokens
            ) {
              hitLengthLimit = true
              runtimeCoordinator.cancelActiveTurnOnDisconnect()
            }
          }
        }
        is ChatTurnEvent.Done -> {
          val finishChunk =
            OpenAiChatCompletionChunk(
              id = completionId,
              created = createdSec,
              model = resolvedModel,
              choices =
                listOf(
                  OpenAiStreamChoice(
                    delta = OpenAiDelta(),
                    finishReason = if (hitLengthLimit) "length" else "stop",
                  )
                ),
            )
          writeOpenAiDataToChannel(channel, writeMutex, json.encodeToString(finishChunk))
          if (includeUsage) {
            val effectiveOutput =
              if (hitLengthLimit) streamedBuffer.toString() else event.info.finalResponse
            val completionTokens =
              runtimeCoordinator.estimatePromptTokens(effectiveOutput)
            val usageChunk =
              OpenAiChatCompletionChunk(
                id = completionId,
                created = createdSec,
                model = resolvedModel,
                choices = emptyList(),
                usage =
                  OpenAiUsage(
                    promptTokens = estimatedPromptTokens,
                    completionTokens = completionTokens,
                    totalTokens = estimatedPromptTokens + completionTokens,
                  ),
              )
            writeOpenAiDataToChannel(channel, writeMutex, json.encodeToString(usageChunk))
          }
          writeOpenAiDataToChannel(channel, writeMutex, "[DONE]")
        }
        is ChatTurnEvent.Failed -> {
          writeOpenAiDataToChannel(
            channel,
            writeMutex,
            json.encodeToString(
              OpenAiErrorEnvelope(
                OpenAiErrorDetail(
                  message = event.message,
                  type = "server_error",
                  code = event.error,
                )
              )
            ),
          )
          writeOpenAiDataToChannel(channel, writeMutex, "[DONE]")
        }
      }
    }
  }

  private suspend fun respondOpenAiError(
    call: ApplicationCall,
    status: HttpStatusCode,
    message: String,
    type: String,
    code: String? = null,
  ) {
    call.respondJson(
      status,
      OpenAiErrorEnvelope(error = OpenAiErrorDetail(message = message, type = type, code = code)),
    )
  }

  private suspend fun streamChatTurn(
    call: ApplicationCall,
    events: kotlinx.coroutines.flow.Flow<ChatTurnEvent>,
  ) {
    streamEventsWithDisconnectGuard(call, events) { channel, writeMutex, event ->
      when (event) {
        is ChatTurnEvent.Started ->
          writeSseEventToChannel(channel, writeMutex, "start", json.encodeToString(event.info))
        is ChatTurnEvent.Token ->
          writeSseEventToChannel(channel, writeMutex, "token", json.encodeToString(event.data))
        is ChatTurnEvent.Done ->
          writeSseEventToChannel(channel, writeMutex, "done", json.encodeToString(event.info))
        is ChatTurnEvent.Failed ->
          writeSseEventToChannel(
            channel,
            writeMutex,
            "error",
            json.encodeToString(ApiErrorResponse(error = event.error, message = event.message)),
          )
      }
    }
  }

  private suspend fun streamEventsWithDisconnectGuard(
    call: ApplicationCall,
    events: kotlinx.coroutines.flow.Flow<ChatTurnEvent>,
    emitEvent: suspend (ByteWriteChannel, Mutex, ChatTurnEvent) -> Unit,
  ) {
    call.response.header(HttpHeaders.CacheControl, "no-cache")
    call.response.header(HttpHeaders.Connection, "keep-alive")
    call.response.header("X-Accel-Buffering", "no")

    var streamCompleted = false
    try {
      call.respondBytesWriter(contentType = ContentType.Text.EventStream) {
        val channel: ByteWriteChannel = this
        val writeMutex = Mutex()
        coroutineScope {
          val pairingWatcherJob =
            launch {
              sessionManager.pairingState.collect { state ->
                if (state !is PairingState.Paired) {
                  runtimeCoordinator.cancelActiveTurnOnDisconnect()
                  this@coroutineScope.cancel("Session unpaired")
                }
              }
            }

          val heartbeatJob =
            launch {
              while (isActive) {
                delay(CHAT_SSE_HEARTBEAT_MS)
                try {
                  writeMutex.withLock {
                    if (channel.isClosedForWrite) {
                      throw IOException("SSE channel closed for write")
                    }
                    channel.writeStringUtf8(": keep-alive\n\n")
                    channel.flush()
                  }
                } catch (t: Throwable) {
                  if (t is CancellationException) throw t
                  runtimeCoordinator.cancelActiveTurnOnDisconnect()
                  throw IOException("Chat SSE client disconnected: ${t.message}", t)
                }
              }
            }

          try {
            events.collect { event -> emitEvent(channel, writeMutex, event) }
            streamCompleted = true
          } finally {
            pairingWatcherJob.cancel()
            heartbeatJob.cancel()
          }
        }
      }
    } catch (_: CancellationException) {
      runtimeCoordinator.cancelActiveTurnOnDisconnect()
    } catch (e: Throwable) {
      Log.d(TAG, "Chat SSE stream closed: ${e.message}")
      runtimeCoordinator.cancelActiveTurnOnDisconnect()
    } finally {
      if (!streamCompleted) {
        runtimeCoordinator.cancelActiveTurnOnDisconnect()
      }
    }
  }

  private suspend fun streamDownloadEvents(call: ApplicationCall, filterModelName: String?) {
    call.response.header(HttpHeaders.CacheControl, "no-cache")
    call.response.header(HttpHeaders.Connection, "keep-alive")
    call.response.header("X-Accel-Buffering", "no")

    call.respondTextWriter(contentType = ContentType.Text.EventStream) {
      val writer = this
      val writeMutex = Mutex()
      try {
        val snapshot = downloadCoordinator.currentDownloadSnapshot()
        val filteredSnapshot =
          if (filterModelName == null) {
            snapshot
          } else {
            val entry = modelCatalog.findModel(filterModelName)
            val list =
              if (entry != null) {
                listOf(
                  DownloadProgressEvent(
                    modelName = entry.model.name,
                    normalizedName = entry.model.normalizedName,
                    downloadStatus = downloadCoordinator.getDownloadStatusDto(entry.model),
                  )
                )
              } else {
                emptyList()
              }
            DownloadSnapshotEvent(models = list)
          }

        writeSseEvent(writer, writeMutex, "snapshot", json.encodeToString(filteredSnapshot))

        coroutineScope {
          launch {
            sessionManager.pairingState.collect { state ->
              if (state !is PairingState.Paired) {
                this@coroutineScope.cancel("Session unpaired")
              }
            }
          }

          launch {
            while (isActive) {
              delay(SSE_HEARTBEAT_MS)
              writeMutex.withLock {
                writer.write(": keep-alive\n\n")
                writer.flush()
              }
            }
          }

          downloadCoordinator.downloadEvents
            .filter { filterModelName == null || it.modelName == filterModelName }
            .collect { event ->
              writeSseEvent(
                writer = writer,
                mutex = writeMutex,
                eventName = "download-progress",
                dataJson = json.encodeToString(event),
              )
            }
        }
      } catch (_: CancellationException) {
        // Closed on unpair or client disconnect.
      } catch (e: IOException) {
        Log.d(TAG, "Download SSE stream closed: ${e.message}")
      }
    }
  }

  private suspend fun writeOpenAiDataToChannel(
    channel: ByteWriteChannel,
    mutex: Mutex,
    dataPayload: String,
  ) {
    mutex.withLock {
      if (channel.isClosedForWrite) {
        throw IOException("SSE channel closed for write")
      }
      channel.writeStringUtf8("data: $dataPayload\n\n")
      channel.flush()
    }
  }

  private suspend fun writeSseEventToChannel(
    channel: ByteWriteChannel,
    mutex: Mutex,
    eventName: String,
    dataJson: String,
  ) {
    mutex.withLock {
      if (channel.isClosedForWrite) {
        throw IOException("SSE channel closed for write")
      }
      channel.writeStringUtf8("event: $eventName\ndata: $dataJson\n\n")
      channel.flush()
    }
  }

  private suspend fun writeSseEvent(
    writer: Writer,
    mutex: Mutex,
    eventName: String,
    dataJson: String,
  ) {
    mutex.withLock {
      writer.write("event: ")
      writer.write(eventName)
      writer.write("\n")
      writer.write("data: ")
      writer.write(dataJson)
      writer.write("\n\n")
      writer.flush()
    }
  }

  private suspend inline fun <reified T> ApplicationCall.respondJson(
    status: HttpStatusCode,
    payload: T,
  ) {
    respondText(
      text = json.encodeToString(payload),
      contentType = ContentType.Application.Json,
      status = status,
    )
  }
}
