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
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private const val CHATS_DIR_NAME = "headless_chats"
private const val MAX_TITLE_CHARS = 40
private const val MAX_PREVIEW_CHARS = 120
private const val DEFAULT_CHAT_TITLE = "New chat"

@Serializable
private data class StoredChatFile(
  val chat: ChatRecordDto,
  val messages: List<ChatMessageRecordDto> = emptyList(),
)

/**
 * Atomic per-chat JSON file store in app-private storage (`filesDir/headless_chats/<uuid>.json`).
 * Zero extra Android permissions or Room schema migrations required.
 */
@Singleton
class ServerChatHistoryStore
internal constructor(
  private val storageDir: File,
  private val nowProvider: () -> Long = { System.currentTimeMillis() },
) {
  @Inject
  constructor(@ApplicationContext context: Context) : this(
    storageDir = File(context.filesDir, CHATS_DIR_NAME),
  )

  private val mutex = Mutex()
  private val json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
  }

  private val _recentChats = MutableStateFlow<List<ChatSummaryDto>>(emptyList())
  val recentChats: StateFlow<List<ChatSummaryDto>> = _recentChats.asStateFlow()

  private val _chatSummaries = MutableStateFlow<List<ChatSummaryDto>>(emptyList())
  val chatSummaries: StateFlow<List<ChatSummaryDto>> = _chatSummaries.asStateFlow()

  init {
    refreshSnapshotUnlocked()
  }

  suspend fun createChat(
    request: CreateChatRequest,
    defaultModelId: String = "",
    defaultTaskId: String = "llm_chat",
  ): ChatRecordDto =
    mutex.withLock {
      val now = nowProvider()
      val requestedId = request.id?.trim()?.takeIf { isSafeChatId(it) }
      val chatId = requestedId ?: UUID.randomUUID().toString()
      val existing = readChatFileUnlocked(chatId)
      if (existing != null) {
        if (existing.messages.isEmpty() && request.messages.isNotEmpty()) {
          val importedMsgs =
            request.messages.mapIndexed { idx, msg ->
              msg.copy(
                id = msg.id.ifBlank { UUID.randomUUID().toString() },
                chatId = chatId,
                createdAt = if (msg.createdAt > 0L) msg.createdAt else now + idx,
              )
            }
          val patched =
            existing.chat.copy(
              pinned = request.pinned ?: existing.chat.pinned,
              updatedAt = maxOf(existing.chat.updatedAt, request.updatedAt ?: now),
            )
          writeChatFileUnlocked(StoredChatFile(chat = patched, messages = importedMsgs))
          refreshSnapshotUnlocked()
          return@withLock patched
        }
        return@withLock existing.chat
      }
      val title =
        request.title?.trim()?.takeIf { it.isNotEmpty() }?.take(80) ?: DEFAULT_CHAT_TITLE
      val createdTs = request.createdAt?.takeIf { it > 0L } ?: now
      val updatedTs = request.updatedAt?.takeIf { it > 0L } ?: createdTs
      val importedMsgs =
        request.messages.mapIndexed { idx, msg ->
          msg.copy(
            id = msg.id.ifBlank { UUID.randomUUID().toString() },
            chatId = chatId,
            createdAt = if (msg.createdAt > 0L) msg.createdAt else createdTs + idx,
          )
        }
      val chat =
        ChatRecordDto(
          id = chatId,
          title = title,
          modelId = request.modelId?.trim().orEmpty().ifEmpty { defaultModelId },
          taskId = request.taskId?.trim().orEmpty().ifEmpty { defaultTaskId },
          systemPrompt = request.systemPrompt?.trim().orEmpty(),
          settings = request.settings ?: ChatSettingsDto(),
          createdAt = createdTs,
          updatedAt = updatedTs,
          pinned = request.pinned ?: false,
        )
      writeChatFileUnlocked(StoredChatFile(chat = chat, messages = importedMsgs))
      refreshSnapshotUnlocked()
      chat
    }

  suspend fun listChats(limit: Int = 50, offset: Int = 0): ChatListResponse =
    mutex.withLock {
      val clampedLimit = limit.coerceIn(1, 200)
      val safeOffset = offset.coerceAtLeast(0)
      val all = readAllSortedUnlocked().map { it.toSummary() }
      val slice = all.drop(safeOffset).take(clampedLimit)
      ChatListResponse(
        chats = slice,
        total = all.size,
        limit = clampedLimit,
        offset = safeOffset,
        hasMore = safeOffset + slice.size < all.size,
      )
    }

  suspend fun searchChats(query: String, limit: Int = 50): ChatListResponse =
    mutex.withLock {
      val clampedLimit = limit.coerceIn(1, 200)
      val q = query.trim().lowercase()
      val all = readAllSortedUnlocked()
      val matched =
        if (q.isEmpty()) {
          all
        } else {
          all.filter { file ->
            file.chat.title.lowercase().contains(q) ||
              file.messages.any { msg -> msg.content.lowercase().contains(q) }
          }
        }
      val summaries = matched.take(clampedLimit).map { it.toSummary() }
      ChatListResponse(
        chats = summaries,
        total = matched.size,
        limit = clampedLimit,
        offset = 0,
        hasMore = summaries.size < matched.size,
      )
    }

  suspend fun getChat(id: String): ChatDetailResponse? =
    mutex.withLock {
      if (!isSafeChatId(id)) return@withLock null
      val stored = readChatFileUnlocked(id) ?: return@withLock null
      ChatDetailResponse(chat = stored.chat, messages = stored.messages)
    }

  suspend fun updateChat(id: String, request: UpdateChatRequest): ChatRecordDto? =
    mutex.withLock {
      if (!isSafeChatId(id)) return@withLock null
      val stored = readChatFileUnlocked(id) ?: return@withLock null
      val newTitle = request.title?.trim()?.takeIf { it.isNotEmpty() }?.take(80) ?: stored.chat.title
      val newPinned = request.pinned ?: stored.chat.pinned
      val updated =
        stored.chat.copy(
          title = newTitle,
          pinned = newPinned,
          updatedAt = nowProvider(),
        )
      writeChatFileUnlocked(stored.copy(chat = updated))
      refreshSnapshotUnlocked()
      updated
    }

  suspend fun deleteChat(id: String): Boolean =
    mutex.withLock {
      if (!isSafeChatId(id)) return@withLock false
      val file = chatFile(id)
      val deleted = file.exists() && file.delete()
      if (deleted) {
        refreshSnapshotUnlocked()
      }
      deleted
    }

  suspend fun clearAll(): Int =
    mutex.withLock {
      if (!storageDir.exists()) return@withLock 0
      var count = 0
      storageDir.listFiles()?.forEach { file ->
        if (file.isFile && file.name.endsWith(".json") && file.delete()) {
          count++
        }
      }
      if (count > 0) {
        refreshSnapshotUnlocked()
      }
      count
    }

  suspend fun recordUserMessage(
    chatId: String?,
    prompt: String,
    modelId: String,
    taskId: String,
    systemPrompt: String,
    settings: ChatSettingsDto,
  ): Pair<ChatRecordDto, ChatMessageRecordDto> =
    mutex.withLock {
      val now = nowProvider()
      val requestedId = chatId?.trim()?.takeIf { isSafeChatId(it) }
      val existing = requestedId?.let { readChatFileUnlocked(it) }
      val resolvedId = existing?.chat?.id ?: requestedId ?: UUID.randomUUID().toString()

      val baseChat =
        existing?.chat
          ?: ChatRecordDto(
            id = resolvedId,
            title = deriveTitle(prompt),
            modelId = modelId,
            taskId = taskId,
            systemPrompt = systemPrompt,
            settings = settings,
            createdAt = now,
            updatedAt = now,
            pinned = false,
          )

      val resolvedTitle =
        if (baseChat.title == DEFAULT_CHAT_TITLE && (existing?.messages?.isEmpty() != false)) {
          deriveTitle(prompt)
        } else {
          baseChat.title
        }

      val msg =
        ChatMessageRecordDto(
          id = UUID.randomUUID().toString(),
          chatId = resolvedId,
          role = "user",
          content = prompt,
          thinking = null,
          stopped = false,
          createdAt = now,
        )
      val updatedChat =
        baseChat.copy(
          title = resolvedTitle,
          modelId = modelId,
          taskId = taskId,
          systemPrompt = systemPrompt,
          settings = settings,
          updatedAt = now,
        )
      val updatedMessages = (existing?.messages ?: emptyList()) + msg
      writeChatFileUnlocked(StoredChatFile(chat = updatedChat, messages = updatedMessages))
      refreshSnapshotUnlocked()
      updatedChat to msg
    }

  suspend fun recordAssistantMessage(
    chatId: String,
    content: String,
    thinking: String?,
    stopped: Boolean,
  ): ChatMessageRecordDto? =
    mutex.withLock {
      if (!isSafeChatId(chatId)) return@withLock null
      val stored = readChatFileUnlocked(chatId) ?: return@withLock null
      val now = nowProvider()
      val msg =
        ChatMessageRecordDto(
          id = UUID.randomUUID().toString(),
          chatId = chatId,
          role = "assistant",
          content = content,
          thinking = thinking?.takeIf { it.isNotBlank() },
          stopped = stopped,
          createdAt = now,
        )
      val updatedChat = stored.chat.copy(updatedAt = now)
      writeChatFileUnlocked(stored.copy(chat = updatedChat, messages = stored.messages + msg))
      refreshSnapshotUnlocked()
      msg
    }

  private fun readAllSortedUnlocked(): List<StoredChatFile> {
    if (!storageDir.exists()) return emptyList()
    return storageDir
      .listFiles()
      .orEmpty()
      .filter { it.isFile && it.name.endsWith(".json") && !it.name.endsWith(".tmp") }
      .mapNotNull { file ->
        runCatching { json.decodeFromString<StoredChatFile>(file.readText()) }.getOrNull()
      }
      .sortedWith(
        compareByDescending<StoredChatFile> { it.chat.updatedAt }.thenByDescending { it.chat.createdAt }
      )
  }

  private fun refreshSnapshotUnlocked() {
    val summaries = readAllSortedUnlocked().map { it.toSummary() }
    _recentChats.value = summaries.take(20)
    _chatSummaries.value = summaries
  }

  private fun readChatFileUnlocked(id: String): StoredChatFile? {
    val file = chatFile(id)
    if (!file.exists()) return null
    return runCatching { json.decodeFromString<StoredChatFile>(file.readText()) }.getOrNull()
  }

  private fun writeChatFileUnlocked(data: StoredChatFile) {
    if (!storageDir.exists()) {
      storageDir.mkdirs()
    }
    val target = chatFile(data.chat.id)
    val tmp = File(storageDir, "${data.chat.id}.json.tmp")
    tmp.writeText(json.encodeToString(data))
    try {
      Files.move(
        tmp.toPath(),
        target.toPath(),
        StandardCopyOption.REPLACE_EXISTING,
        StandardCopyOption.ATOMIC_MOVE,
      )
    } catch (_: Exception) {
      Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }
  }

  private fun chatFile(id: String): File = File(storageDir, "$id.json")

  private fun StoredChatFile.toSummary(): ChatSummaryDto {
    val last = messages.lastOrNull()
    val preview =
      last?.content?.replace(Regex("\\s+"), " ")?.trim()?.let { text ->
        if (text.length > MAX_PREVIEW_CHARS) text.take(MAX_PREVIEW_CHARS - 1).trimEnd() + "…" else text
      }.orEmpty()
    return ChatSummaryDto(
      id = chat.id,
      title = chat.title,
      modelId = chat.modelId,
      taskId = chat.taskId,
      systemPrompt = chat.systemPrompt,
      settings = chat.settings,
      createdAt = chat.createdAt,
      updatedAt = chat.updatedAt,
      pinned = chat.pinned,
      lastMessagePreview = preview,
      messageCount = messages.size,
    )
  }

  companion object {
    internal fun isSafeChatId(id: String): Boolean {
      if (id.isBlank() || id.length > 80) return false
      return id.all { ch -> ch.isLetterOrDigit() || ch == '-' || ch == '_' }
    }

    internal fun deriveTitle(firstMessage: String): String {
      val collapsed = firstMessage.replace(Regex("\\s+"), " ").trim()
      if (collapsed.isEmpty()) return DEFAULT_CHAT_TITLE
      if (collapsed.length <= MAX_TITLE_CHARS) return collapsed
      return collapsed.take(MAX_TITLE_CHARS - 1).trimEnd() + "…"
    }
  }
}
