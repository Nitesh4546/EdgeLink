package com.google.ai.edge.gallery.ui.serverchats

import com.google.ai.edge.gallery.server.ChatMessageRecordDto
import com.google.ai.edge.gallery.server.CreateChatRequest
import com.google.ai.edge.gallery.server.ServerChatHistoryStore
import com.google.ai.edge.gallery.server.UpdateChatRequest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ServerChatsHistoryTest {
  @get:Rule val temporaryFolder = TemporaryFolder()

  @Test
  fun historyListsAndSearchesBeyondTheRecentChats(): Unit = runBlocking {
    var timestamp = 1_000L
    val store = ServerChatHistoryStore(temporaryFolder.root) { timestamp++ }
    val older =
      store.createChat(
        CreateChatRequest(
          id = "older-chat",
          title = "Archived notebook",
          modelId = "OlderModel",
          messages = listOf(
            ChatMessageRecordDto(
              id = "older-message",
              chatId = "older-chat",
              role = "assistant",
              content = "Reference for the old project",
              createdAt = timestamp,
            ),
          ),
        )
      )
    repeat(21) { index -> store.createChat(CreateChatRequest(title = "Newer chat $index")) }

    val history = ServerChatsViewModel(store).chats
    assertEquals(20, store.recentChats.value.size)
    assertFalse(store.recentChats.value.any { it.id == older.id })
    assertEquals(22, filterServerChats(history.value, "  ").size)
    assertEquals(older.id, history.value.last().id)
    for (query in listOf("  ARCHIVED  ", "old project", "oldermodel")) {
      assertEquals(older.id, filterServerChats(history.value, query).single().id)
    }
    val reloaded = ServerChatsViewModel(ServerChatHistoryStore(temporaryFolder.root)).chats
    assertEquals(older.id, filterServerChats(reloaded.value, "Archived").single().id)

    store.updateChat(older.id, UpdateChatRequest(title = "Renamed notebook", pinned = true))
    assertTrue(filterServerChats(history.value, "Archived").isEmpty())
    val renamed = filterServerChats(history.value, "Renamed").single()
    assertTrue(renamed.pinned)
    assertEquals(older.id, store.getChat(renamed.id)?.chat?.id)

    assertTrue(store.deleteChat(older.id))
    assertTrue(filterServerChats(history.value, "Renamed").isEmpty())
  }
}
