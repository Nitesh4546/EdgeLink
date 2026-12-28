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

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

@Serializable
data class ConnectionRequest(
  val deviceId: String,
  val deviceName: String,
  val model: String,
  val manufacturer: String,
  val androidVersion: String,
  val sdkInt: Int,
  val appVersion: String,
  val pairingCode: String,
  val freeRamMb: Long,
  val totalRamMb: Long,
  val batteryPercent: Int,
  val batteryTempC: Float,
  val thermalStatus: String,
)

@Serializable
data class ConnectionResponse(
  val allowed: Boolean = false,
  val token: String? = null,
  val message: String? = null,
)

@Serializable
data class HandshakeBye(
  val type: String = "bye",
  val deviceId: String,
  val reason: String = "server_stopped",
)

@Serializable
data class TaskSummaryDto(
  val id: String,
  val label: String,
  val shortDescription: String,
  val description: String,
  val supported: Boolean,
  val unsupportedReason: String? = null,
  val modelCount: Int = 0,
)

@Serializable
data class DeviceStatusResponse(
  val deviceId: String,
  val deviceName: String,
  val model: String,
  val androidVersion: String,
  val appVersion: String,
  val usbConnected: Boolean,
  val paired: Boolean,
  val loadedModel: String? = null,
  val loadedModelTaskId: String? = null,
  val freeRamMb: Long,
  val availMemMb: Long,
  val totalRamMb: Long,
  val lowMemory: Boolean,
  val batteryPercent: Int,
  val batteryTempC: Float,
  val batteryOptimized: Boolean = false,
  val thermalStatus: String,
  val thermalStatusCode: Int,
  val thermalHeadroom: Float? = null,
  val defaultBackend: String,
  val recommendedMaxTokens: Int,
  val maxTokensMin: Int = 128,
  val maxTokensMax: Int = 2048,
  val allowlistSource: String,
  val supportedTasks: List<String>,
  val unsupportedTasks: List<TaskSummaryDto>,
)

@Serializable
data class ApiErrorResponse(
  val error: String,
  val message: String,
  val preflight: LoadPreflightDto? = null,
  val canForce: Boolean = false,
  val estimatedTokens: Int? = null,
  val maxTokensLimit: Int? = null,
)

@Serializable
data class TasksResponse(
  val allowlistSource: String,
  val tasks: List<TaskSummaryDto>,
)

@Serializable
data class ModelDownloadStatusDto(
  val status: String,
  val receivedBytes: Long = 0L,
  val totalBytes: Long = 0L,
  val bytesPerSecond: Long = 0L,
  val remainingMs: Long = 0L,
  val progressPercent: Float = 0f,
  val errorMessage: String? = null,
  val authError: String? = null,
  val failureReason: String? = null,
  val updatedAtMs: Long = 0L,
)

@Serializable
data class ServerModelDto(
  val name: String,
  val normalizedName: String,
  val modelId: String,
  val displayName: String,
  val description: String,
  val sizeInBytes: Long,
  val totalBytes: Long,
  val minDeviceMemoryInGb: Int? = null,
  val recommendedForDevice: Boolean,
  val taskIds: List<String>,
  val bestForTaskIds: List<String>,
  val supportsImage: Boolean,
  val supportsAudio: Boolean,
  val isZip: Boolean,
  val recommendedMaxTokens: Int,
  val defaultBackend: String,
  val downloadUrl: String,
  val downloadFileName: String,
  val version: String,
  val loaded: Boolean,
  val downloadStatus: ModelDownloadStatusDto,
)

@Serializable
data class ModelsResponse(
  val allowlistSource: String,
  val freeStorageMb: Long? = null,
  val hfTokenConfigured: Boolean,
  val loadedModel: String? = null,
  val models: List<ServerModelDto>,
)

@Serializable
data class HfTokenStatusResponse(
  val configured: Boolean,
  val message: String? = null,
)

@Serializable
data class SetHfTokenRequest(
  val token: String,
)

@Serializable
data class StartDownloadRequest(
  val taskId: String? = null,
  val includeExtraDataFiles: Boolean = true,
)

@Serializable
data class DownloadActionResponse(
  val modelName: String,
  val accepted: Boolean,
  val status: ModelDownloadStatusDto,
  val message: String? = null,
)

@Serializable
data class DeleteModelResponse(
  val modelName: String,
  val deleted: Boolean,
  val status: ModelDownloadStatusDto,
  val message: String? = null,
)

@Serializable
data class DownloadProgressEvent(
  val modelName: String,
  val normalizedName: String,
  val downloadStatus: ModelDownloadStatusDto,
)

@Serializable
data class DownloadSnapshotEvent(
  val models: List<DownloadProgressEvent>,
)

@Serializable
data class LoadPreflightDto(
  val canLoad: Boolean,
  val availMemMb: Long,
  val totalMemMb: Long,
  val estimatedRequiredMb: Long,
  val lowMemory: Boolean,
  val thermalStatus: String,
  val thermalStatusCode: Int,
  val thermalHeadroom: Float? = null,
  val warning: String? = null,
  val reason: String? = null,
  val modelFileSizeMb: Long = 0L,
  val modelWeightsEstimateMb: Long = 0L,
  val kvCacheEstimateMb: Long = 0L,
  val runtimeOverheadMb: Long = 0L,
  val androidReserveMb: Long = 400L,
  val usableAvailMb: Long = availMemMb,
  val estimateMaxTokens: Int = 1024,
)

@Serializable
data class ModelRuntimeResponse(
  val state: String,
  val modelName: String? = null,
  val taskId: String? = null,
  val backend: String? = null,
  val maxTokens: Int? = null,
  val loadDurationMs: Long? = null,
  val supportImage: Boolean = false,
  val supportAudio: Boolean = false,
  val preflight: LoadPreflightDto,
  val lastError: String? = null,
  val updatedAtMs: Long = 0L,
)

@Serializable
data class LoadModelRequest(
  val taskId: String? = null,
  val forceUnloadExisting: Boolean = true,
  val maxTokens: Int? = null,
  val force: Boolean = false,
)

@Serializable
data class LoadModelResponse(
  val loaded: Boolean,
  val runtime: ModelRuntimeResponse,
  val message: String? = null,
  val warning: String? = null,
  val warnings: List<String> = emptyList(),
)

@Serializable
data class UnloadModelResponse(
  val unloaded: Boolean,
  val previousModelName: String? = null,
  val runtime: ModelRuntimeResponse,
  val message: String? = null,
)

@Serializable
data class ChatRequest(
  val prompt: String,
  val chatId: String? = null,
  val taskId: String? = null,
  val systemInstruction: String? = null,
  val temperature: Float? = null,
  val topK: Int? = null,
  val topP: Float? = null,
  val maxTokens: Int? = null,
  val enableThinking: Boolean = false,
  val resetConversation: Boolean = false,
)

@Serializable
data class ResetConversationRequest(
  val taskId: String? = null,
  val systemInstruction: String? = null,
  val temperature: Float? = null,
  val topK: Int? = null,
  val topP: Float? = null,
  val maxTokens: Int? = null,
)

@Serializable
data class ChatStreamStartDto(
  val chatId: String = "",
  val modelName: String,
  val taskId: String,
  val maxTokens: Int,
  val temperature: Float,
  val topK: Int,
  val topP: Float,
)

@Serializable
data class ChatStreamTokenDto(
  val token: String,
  val thinking: String? = null,
)

@Serializable
data class ChatStreamDoneDto(
  val chatId: String = "",
  val finalResponse: String,
  val thinking: String? = null,
  val durationMs: Long,
  val ttftMs: Long? = null,
  val chunkCount: Int,
  val cancelled: Boolean = false,
  val availMemMb: Long,
  val thermalStatus: String,
)

@Serializable
data class ChatSettingsDto(
  val temperature: Float = 0.8f,
  val topK: Int = 40,
  val topP: Float = 0.95f,
  val maxTokens: Int = 1024,
)

@Serializable
data class ChatRecordDto(
  val id: String,
  val title: String,
  val modelId: String,
  val taskId: String,
  val systemPrompt: String = "",
  val settings: ChatSettingsDto = ChatSettingsDto(),
  val createdAt: Long,
  val updatedAt: Long,
  val pinned: Boolean = false,
)

@Serializable
data class ChatSummaryDto(
  val id: String,
  val title: String,
  val modelId: String,
  val taskId: String,
  val systemPrompt: String = "",
  val settings: ChatSettingsDto = ChatSettingsDto(),
  val createdAt: Long,
  val updatedAt: Long,
  val pinned: Boolean = false,
  val lastMessagePreview: String = "",
  val messageCount: Int = 0,
)

@Serializable
data class ChatMessageRecordDto(
  val id: String,
  val chatId: String,
  val role: String,
  val content: String,
  val thinking: String? = null,
  val stopped: Boolean = false,
  val createdAt: Long,
)

@Serializable
data class ChatListResponse(
  val chats: List<ChatSummaryDto>,
  val total: Int,
  val limit: Int,
  val offset: Int,
  val hasMore: Boolean,
)

@Serializable
data class ChatDetailResponse(
  val chat: ChatRecordDto,
  val messages: List<ChatMessageRecordDto>,
)

@Serializable
data class CreateChatRequest(
  val id: String? = null,
  val title: String? = null,
  val modelId: String? = null,
  val taskId: String? = null,
  val systemPrompt: String? = null,
  val settings: ChatSettingsDto? = null,
  val pinned: Boolean? = null,
  val createdAt: Long? = null,
  val updatedAt: Long? = null,
  val messages: List<ChatMessageRecordDto> = emptyList(),
)

@Serializable
data class UpdateChatRequest(
  val title: String? = null,
  val pinned: Boolean? = null,
)

@Serializable
data class DeleteChatResponse(
  val id: String,
  val deleted: Boolean,
)

@Serializable
data class ClearChatsResponse(
  val deletedCount: Int,
  val cleared: Boolean = true,
)

@Serializable
data class StopChatResponse(
  val stopped: Boolean,
  val message: String,
)

@Serializable
data class ResetConversationResponse(
  val reset: Boolean,
  val modelName: String? = null,
  val taskId: String? = null,
  val message: String,
)

@Serializable
data class OpenAiModelDto(
  val id: String,
  val `object`: String = "model",
  val created: Long = 1735689600L,
  @SerialName("owned_by") val ownedBy: String = "edgelink",
  val loaded: Boolean = false,
  val downloaded: Boolean = false,
)

@Serializable
data class OpenAiModelsResponse(
  val `object`: String = "list",
  val data: List<OpenAiModelDto>,
)

@Serializable
data class OpenAiChatMessageInput(
  val role: String,
  val content: JsonElement? = null,
)

@Serializable
data class OpenAiStreamOptions(
  @SerialName("include_usage") val includeUsage: Boolean = false,
)

@Serializable
data class OpenAiChatCompletionRequest(
  val model: String? = null,
  val messages: List<OpenAiChatMessageInput> = emptyList(),
  val stream: Boolean = false,
  @SerialName("stream_options") val streamOptions: OpenAiStreamOptions? = null,
  val temperature: Float? = null,
  @SerialName("top_p") val topP: Float? = null,
  @SerialName("top_k") val topK: Int? = null,
  @SerialName("max_tokens") val maxTokens: Int? = null,
  @SerialName("max_completion_tokens") val maxCompletionTokens: Int? = null,
)

@Serializable
data class OpenAiAssistantMessage(
  val role: String = "assistant",
  val content: String,
)

@Serializable
data class OpenAiChoice(
  val index: Int = 0,
  val message: OpenAiAssistantMessage,
  @SerialName("finish_reason") val finishReason: String,
)

@Serializable
data class OpenAiUsage(
  @SerialName("prompt_tokens") val promptTokens: Int,
  @SerialName("completion_tokens") val completionTokens: Int,
  @SerialName("total_tokens") val totalTokens: Int,
)

@Serializable
data class OpenAiChatCompletionResponse(
  val id: String,
  val `object`: String = "chat.completion",
  val created: Long,
  val model: String,
  val choices: List<OpenAiChoice>,
  val usage: OpenAiUsage,
)

@Serializable
data class OpenAiDelta(
  val role: String? = null,
  val content: String? = null,
)

@Serializable
data class OpenAiStreamChoice(
  val index: Int = 0,
  val delta: OpenAiDelta,
  @SerialName("finish_reason") val finishReason: String? = null,
)

@Serializable
data class OpenAiChatCompletionChunk(
  val id: String,
  val `object`: String = "chat.completion.chunk",
  val created: Long,
  val model: String,
  val choices: List<OpenAiStreamChoice>,
  val usage: OpenAiUsage? = null,
)

@Serializable
data class OpenAiErrorDetail(
  val message: String,
  val type: String,
  val code: String? = null,
)

@Serializable
data class OpenAiErrorEnvelope(
  val error: OpenAiErrorDetail,
)
