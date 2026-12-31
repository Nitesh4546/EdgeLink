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

package com.google.ai.edge.gallery.ui.serverchats

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.google.ai.edge.gallery.server.ChatDetailResponse
import com.google.ai.edge.gallery.server.ChatSummaryDto
import com.google.ai.edge.gallery.server.ServerChatHistoryStore
import com.google.ai.edge.gallery.server.UpdateChatRequest
import dagger.hilt.android.lifecycle.HiltViewModel
import java.time.Instant
import java.time.ZoneId
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class ServerChatSection(
  val label: String,
  val chats: List<ChatSummaryDto>,
)

internal fun filterServerChats(chats: List<ChatSummaryDto>, query: String): List<ChatSummaryDto> {
  val normalizedQuery = query.trim().lowercase()
  if (normalizedQuery.isEmpty()) return chats
  return chats.filter { chat ->
    chat.title.lowercase().contains(normalizedQuery) ||
      chat.lastMessagePreview.lowercase().contains(normalizedQuery) ||
      chat.modelId.lowercase().contains(normalizedQuery)
  }
}

fun groupServerChatsByDay(
  chats: List<ChatSummaryDto>,
  nowMs: Long = System.currentTimeMillis(),
  zoneId: ZoneId = ZoneId.systemDefault(),
): List<ServerChatSection> {
  val todayStartMs =
    Instant.ofEpochMilli(nowMs)
      .atZone(zoneId)
      .toLocalDate()
      .atStartOfDay(zoneId)
      .toInstant()
      .toEpochMilli()
  val yesterdayStartMs =
    Instant.ofEpochMilli(nowMs)
      .atZone(zoneId)
      .toLocalDate()
      .minusDays(1)
      .atStartOfDay(zoneId)
      .toInstant()
      .toEpochMilli()

  val pinned = mutableListOf<ChatSummaryDto>()
  val today = mutableListOf<ChatSummaryDto>()
  val yesterday = mutableListOf<ChatSummaryDto>()
  val earlier = mutableListOf<ChatSummaryDto>()

  for (chat in chats.sortedByDescending { it.updatedAt }) {
    when {
      chat.pinned -> pinned.add(chat)
      chat.updatedAt >= todayStartMs -> today.add(chat)
      chat.updatedAt >= yesterdayStartMs -> yesterday.add(chat)
      else -> earlier.add(chat)
    }
  }

  return buildList {
    if (pinned.isNotEmpty()) add(ServerChatSection(label = "Pinned", chats = pinned))
    if (today.isNotEmpty()) add(ServerChatSection(label = "Today", chats = today))
    if (yesterday.isNotEmpty()) add(ServerChatSection(label = "Yesterday", chats = yesterday))
    if (earlier.isNotEmpty()) add(ServerChatSection(label = "Earlier", chats = earlier))
  }
}

@HiltViewModel
class ServerChatsViewModel
@Inject
constructor(
  private val chatHistoryStore: ServerChatHistoryStore,
) : ViewModel() {

  val chats: StateFlow<List<ChatSummaryDto>> = chatHistoryStore.chatSummaries

  private val _selectedChat = MutableStateFlow<ChatDetailResponse?>(null)
  val selectedChat: StateFlow<ChatDetailResponse?> = _selectedChat.asStateFlow()

  private val _loadingDetail = MutableStateFlow(false)
  val loadingDetail: StateFlow<Boolean> = _loadingDetail.asStateFlow()

  fun refresh() {
    viewModelScope.launch {
      _selectedChat.value?.chat?.id?.let { openId ->
        _selectedChat.value = chatHistoryStore.getChat(openId)
      }
    }
  }

  fun openChat(chatId: String) {
    viewModelScope.launch {
      _loadingDetail.value = true
      try {
        _selectedChat.value = chatHistoryStore.getChat(chatId)
      } finally {
        _loadingDetail.value = false
      }
    }
  }

  fun closeDetail() {
    _selectedChat.value = null
  }

  fun renameChat(chatId: String, newTitle: String) {
    val trimmed = newTitle.trim()
    if (trimmed.isEmpty()) return
    viewModelScope.launch {
      val updated = chatHistoryStore.updateChat(chatId, UpdateChatRequest(title = trimmed))
      if (updated != null && _selectedChat.value?.chat?.id == chatId) {
        _selectedChat.value = _selectedChat.value?.copy(chat = updated)
      }
    }
  }

  fun togglePin(chatId: String, currentPinned: Boolean) {
    viewModelScope.launch {
      val updated = chatHistoryStore.updateChat(chatId, UpdateChatRequest(pinned = !currentPinned))
      if (updated != null && _selectedChat.value?.chat?.id == chatId) {
        _selectedChat.value = _selectedChat.value?.copy(chat = updated)
      }
    }
  }

  fun deleteChat(chatId: String) {
    viewModelScope.launch {
      chatHistoryStore.deleteChat(chatId)
      if (_selectedChat.value?.chat?.id == chatId) {
        _selectedChat.value = null
      }
    }
  }
}
