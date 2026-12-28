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

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Forum
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.google.ai.edge.gallery.server.ChatDetailResponse
import com.google.ai.edge.gallery.server.ChatMessageRecordDto
import com.google.ai.edge.gallery.server.ChatSummaryDto
import com.google.ai.edge.gallery.ui.common.chat.ChatMessageText
import com.google.ai.edge.gallery.ui.common.chat.ChatSide
import com.google.ai.edge.gallery.ui.common.chat.MessageBodyText
import com.google.ai.edge.gallery.ui.common.chat.MessageBodyThinking
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.launch

internal fun shouldShowClipboardSnackbar(sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
  sdkInt < Build.VERSION_CODES.TIRAMISU

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ServerChatsScreen(
  navigateUp: () -> Unit,
  modifier: Modifier = Modifier,
  onContinueChat: (chatId: String, modelId: String, taskId: String) -> Unit = { _, _, _ -> },
  viewModel: ServerChatsViewModel = hiltViewModel(),
) {
  val chats by viewModel.chats.collectAsState()
  val selectedChat by viewModel.selectedChat.collectAsState()
  val loadingDetail by viewModel.loadingDetail.collectAsState()
  var searchQuery by remember { mutableStateOf("") }
  var renameTarget by remember { mutableStateOf<ChatSummaryDto?>(null) }
  var renameText by remember { mutableStateOf("") }
  var deleteTarget by remember { mutableStateOf<ChatSummaryDto?>(null) }

  val snackbarHostState = remember { SnackbarHostState() }
  val scope = rememberCoroutineScope()
  val context = LocalContext.current

  val copyText: (String) -> Unit = { text ->
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    clipboard.setPrimaryClip(ClipData.newPlainText("Message", text))
    if (shouldShowClipboardSnackbar()) {
      scope.launch {
        snackbarHostState.showSnackbar("Copied to clipboard")
      }
    }
  }

  LaunchedEffect(Unit) { viewModel.refresh() }

  BackHandler(enabled = selectedChat != null) {
    viewModel.closeDetail()
  }

  val filteredChats =
    remember(chats, searchQuery) {
      val q = searchQuery.trim().lowercase()
      if (q.isEmpty()) {
        chats
      } else {
        chats.filter {
          it.title.lowercase().contains(q) ||
            it.lastMessagePreview.lowercase().contains(q) ||
            it.modelId.lowercase().contains(q)
        }
      }
    }
  val sections = remember(filteredChats) { groupServerChatsByDay(filteredChats) }

  Scaffold(
    modifier = modifier.fillMaxSize(),
    snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
    topBar = {
      TopAppBar(
        title = {
          Text(
            text = selectedChat?.chat?.title ?: "Chat history",
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        },
        navigationIcon = {
          IconButton(
            onClick = {
              if (selectedChat != null) {
                viewModel.closeDetail()
              } else {
                navigateUp()
              }
            },
            modifier = Modifier.size(48.dp),
          ) {
            Icon(
              imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
              contentDescription = "Back",
            )
          }
        },
        actions = {
          selectedChat?.chat?.let { currentChat ->
            val summary =
              ChatSummaryDto(
                id = currentChat.id,
                title = currentChat.title,
                modelId = currentChat.modelId,
                taskId = currentChat.taskId,
                systemPrompt = currentChat.systemPrompt,
                settings = currentChat.settings,
                createdAt = currentChat.createdAt,
                updatedAt = currentChat.updatedAt,
                pinned = currentChat.pinned,
                lastMessagePreview = "",
                messageCount = selectedChat?.messages?.size ?: 0,
              )
            IconButton(
              onClick = {
                renameTarget = summary
                renameText = summary.title
              },
              modifier = Modifier.size(48.dp),
            ) {
              Icon(imageVector = Icons.Rounded.Edit, contentDescription = "Rename chat")
            }
            IconButton(
              onClick = { deleteTarget = summary },
              modifier = Modifier.size(48.dp),
            ) {
              Icon(imageVector = Icons.Rounded.DeleteOutline, contentDescription = "Delete chat")
            }
          }
        },
      )
    },
  ) { innerPadding ->
    when {
      loadingDetail -> {
        Box(
          modifier = Modifier.fillMaxSize().padding(innerPadding),
          contentAlignment = Alignment.Center,
        ) {
          CircularProgressIndicator()
        }
      }
      selectedChat != null -> {
        ServerChatDetailContent(
          detail = selectedChat!!,
          contentPadding = innerPadding,
          onCopyText = copyText,
          onContinueChat = {
            val chat = selectedChat!!.chat
            onContinueChat(chat.id, chat.modelId, chat.taskId)
          },
        )
      }
      else -> {
        ServerChatListContent(
          sections = sections,
          searchQuery = searchQuery,
          onSearchQueryChange = { searchQuery = it },
          contentPadding = innerPadding,
          onChatClick = { chat -> viewModel.openChat(chat.id) },
          onRenameClick = { chat ->
            renameTarget = chat
            renameText = chat.title
          },
          onDeleteClick = { chat -> deleteTarget = chat },
        )
      }
    }
  }

  renameTarget?.let { target ->
    AlertDialog(
      onDismissRequest = { renameTarget = null },
      title = { Text("Rename conversation") },
      text = {
        OutlinedTextField(
          value = renameText,
          onValueChange = { renameText = it },
          singleLine = true,
          label = { Text("Title") },
          modifier = Modifier.fillMaxWidth(),
        )
      },
      confirmButton = {
        Button(
          onClick = {
            viewModel.renameChat(target.id, renameText)
            renameTarget = null
          },
          enabled = renameText.trim().isNotEmpty(),
          modifier = Modifier.heightIn(min = 44.dp),
        ) {
          Text("Save")
        }
      },
      dismissButton = {
        TextButton(
          onClick = { renameTarget = null },
          modifier = Modifier.heightIn(min = 44.dp),
        ) {
          Text("Cancel")
        }
      },
    )
  }

  deleteTarget?.let { target ->
    AlertDialog(
      onDismissRequest = { deleteTarget = null },
      title = { Text("Delete conversation?") },
      text = {
        Text(
          "\"${target.title}\" will be deleted from this phone's server storage. This cannot be undone.",
        )
      },
      confirmButton = {
        Button(
          onClick = {
            viewModel.deleteChat(target.id)
            deleteTarget = null
          },
          colors =
            ButtonDefaults.buttonColors(
              containerColor = MaterialTheme.colorScheme.error,
              contentColor = MaterialTheme.colorScheme.onError,
            ),
          modifier = Modifier.heightIn(min = 44.dp),
        ) {
          Text("Delete")
        }
      },
      dismissButton = {
        TextButton(
          onClick = { deleteTarget = null },
          modifier = Modifier.heightIn(min = 44.dp),
        ) {
          Text("Cancel")
        }
      },
    )
  }
}

@Composable
private fun ServerChatListContent(
  sections: List<ServerChatSection>,
  searchQuery: String,
  onSearchQueryChange: (String) -> Unit,
  contentPadding: PaddingValues,
  onChatClick: (ChatSummaryDto) -> Unit,
  onRenameClick: (ChatSummaryDto) -> Unit,
  onDeleteClick: (ChatSummaryDto) -> Unit,
) {
  Column(
    modifier =
      Modifier.fillMaxSize()
        .padding(top = contentPadding.calculateTopPadding(), bottom = contentPadding.calculateBottomPadding())
        .padding(horizontal = 16.dp),
  ) {
    OutlinedTextField(
      value = searchQuery,
      onValueChange = onSearchQueryChange,
      singleLine = true,
      placeholder = { Text("Search chats...") },
      leadingIcon = { Icon(imageVector = Icons.Rounded.Search, contentDescription = null) },
      trailingIcon = {
        if (searchQuery.isNotEmpty()) {
          IconButton(onClick = { onSearchQueryChange("") }, modifier = Modifier.size(48.dp)) {
            Icon(imageVector = Icons.Rounded.Close, contentDescription = "Clear search")
          }
        }
      },
      shape = RoundedCornerShape(28.dp),
      modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
    )

    if (sections.isEmpty()) {
      Box(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        contentAlignment = Alignment.Center,
      ) {
        Column(
          horizontalAlignment = Alignment.CenterHorizontally,
          verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          Icon(
            imageVector = Icons.Rounded.Forum,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(48.dp),
          )
          Text(
            text =
              if (searchQuery.isNotBlank()) "No matching chats" else "No chats yet",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
          )
          Text(
            text =
              if (searchQuery.isNotBlank()) {
                "Try another keyword."
              } else {
                "Conversations from mobile and desktop will appear here."
              },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
      }
      return
    }

    LazyColumn(
      modifier = Modifier.fillMaxSize(),
      contentPadding = PaddingValues(vertical = 8.dp),
      verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      sections.forEach { section ->
        item(key = "header-${section.label}") {
          Text(
            text = section.label,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
          )
        }
        items(items = section.chats, key = { it.id }) { chat ->
          ServerChatSummaryCard(
            chat = chat,
            onClick = { onChatClick(chat) },
            onRenameClick = { onRenameClick(chat) },
            onDeleteClick = { onDeleteClick(chat) },
          )
        }
      }
    }
  }
}

@Composable
private fun ServerChatSummaryCard(
  chat: ChatSummaryDto,
  onClick: () -> Unit,
  onRenameClick: () -> Unit,
  onDeleteClick: () -> Unit,
) {
  val dateLabel =
    remember(chat.updatedAt) {
      DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
        .format(Date(chat.updatedAt))
    }

  Card(
    shape = RoundedCornerShape(20.dp),
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    modifier = Modifier.fillMaxWidth().heightIn(min = 76.dp).clickable(onClick = onClick),
  ) {
    Row(
      modifier = Modifier.fillMaxWidth().padding(start = 16.dp, top = 12.dp, bottom = 12.dp, end = 8.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Column(
        modifier = Modifier.weight(1f),
        verticalArrangement = Arrangement.spacedBy(4.dp),
      ) {
        Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
          if (chat.pinned) {
            Icon(
              imageVector = Icons.Rounded.PushPin,
              contentDescription = "Pinned",
              tint = MaterialTheme.colorScheme.primary,
              modifier = Modifier.size(16.dp),
            )
          }
          Text(
            text = chat.title,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }

        if (chat.lastMessagePreview.isNotBlank()) {
          Text(
            text = chat.lastMessagePreview,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
          )
        }

        Text(
          text =
            listOfNotNull(
                chat.modelId.takeIf { it.isNotBlank() },
                "${chat.messageCount} msgs",
                dateLabel,
              )
              .joinToString(" · "),
          style = MaterialTheme.typography.labelSmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      }

      IconButton(onClick = onRenameClick, modifier = Modifier.size(48.dp)) {
        Icon(
          imageVector = Icons.Rounded.Edit,
          contentDescription = "Rename",
          tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
      IconButton(onClick = onDeleteClick, modifier = Modifier.size(48.dp)) {
        Icon(
          imageVector = Icons.Rounded.DeleteOutline,
          contentDescription = "Delete",
          tint = MaterialTheme.colorScheme.error,
        )
      }
    }
  }
}

@Composable
private fun ServerChatDetailContent(
  detail: ChatDetailResponse,
  contentPadding: PaddingValues,
  onCopyText: (String) -> Unit,
  onContinueChat: () -> Unit,
) {
  LazyColumn(
    modifier =
      Modifier.fillMaxSize()
        .padding(top = contentPadding.calculateTopPadding(), bottom = contentPadding.calculateBottomPadding()),
    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
    verticalArrangement = Arrangement.spacedBy(16.dp),
  ) {
    item(key = "chat-meta") {
      Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth(),
      ) {
        Row(
          modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Text(
            text =
              buildString {
                append(detail.chat.modelId.ifBlank { "Unknown model" })
                append(" · ")
                append(detail.messages.size)
                append(if (detail.messages.size == 1) " message" else " messages")
              },
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f).padding(end = 8.dp),
          )
          Button(onClick = onContinueChat) {
            Text("Continue chat")
          }
        }
      }
    }

    if (detail.messages.isEmpty()) {
      item(key = "chat-empty-detail") {
        Text(
          text = "No messages recorded in this conversation yet.",
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
    } else {
      items(items = detail.messages, key = { it.id }) { msg ->
        ReadOnlyServerMessageItem(message = msg, onCopyText = onCopyText)
      }
    }
  }
}

@Composable
private fun ReadOnlyServerMessageItem(
  message: ChatMessageRecordDto,
  onCopyText: (String) -> Unit,
) {
  val isUser = message.role == "user"

  if (isUser) {
    Column(
      modifier = Modifier.fillMaxWidth(),
      horizontalAlignment = Alignment.End,
      verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
      Surface(
        shape = RoundedCornerShape(20.dp, 20.dp, 6.dp, 20.dp),
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.fillMaxWidth(0.86f),
      ) {
        MessageBodyText(
          message = ChatMessageText(content = message.content, side = ChatSide.USER),
          inProgress = false,
          onCopyClicked = onCopyText,
        )
      }
      OutlinedButton(
        onClick = { onCopyText(message.content) },
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
        modifier = Modifier.heightIn(min = 40.dp),
      ) {
        Icon(
          imageVector = Icons.Rounded.ContentCopy,
          contentDescription = null,
          modifier = Modifier.size(16.dp),
        )
        Spacer(modifier = Modifier.width(6.dp))
        Text("Copy")
      }
    }
  } else {
    Column(
      modifier = Modifier.fillMaxWidth(),
      horizontalAlignment = Alignment.Start,
      verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
      if (!message.thinking.isNullOrBlank()) {
        MessageBodyThinking(
          thinkingText = message.thinking,
          inProgress = false,
          onCopyClicked = onCopyText,
        )
      }
      MessageBodyText(
        message = ChatMessageText(content = message.content, side = ChatSide.AGENT),
        inProgress = false,
        horizontalPadding = 4.dp,
        onCopyClicked = onCopyText,
      )
      if (message.stopped) {
        Text(
          text = "Stopped",
          style = MaterialTheme.typography.labelSmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = Modifier.padding(horizontal = 4.dp),
        )
      }
      OutlinedButton(
        onClick = { onCopyText(message.content) },
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
        modifier = Modifier.heightIn(min = 40.dp),
      ) {
        Icon(
          imageVector = Icons.Rounded.ContentCopy,
          contentDescription = null,
          modifier = Modifier.size(16.dp),
        )
        Spacer(modifier = Modifier.width(6.dp))
        Text("Copy response")
      }
    }
  }
}
