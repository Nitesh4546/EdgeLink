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

import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerChatHistoryStoreTest {

  @Test
  fun createRecordPaginationSearchPatchDeleteAndClear() = runBlocking {
    val tmpDir = Files.createTempDirectory("chat-history-store-test").toFile()
    try {
      var fakeClock = 1_000_000L
      val store = ServerChatHistoryStore(storageDir = tmpDir, nowProvider = { fakeClock += 100L; fakeClock })

      // 1. Recording user message without chatId creates a chat and derives ~40 char title cleanly
      val longPrompt = "Explain the differences between quantized 4-bit and 8-bit weights on ARM CPUs"
      val (chat1, userMsg1) =
        store.recordUserMessage(
          chatId = null,
          prompt = longPrompt,
          modelId = "Gemma3-1B-IT",
          taskId = "llm_chat",
          systemPrompt = "Be concise.",
          settings = ChatSettingsDto(temperature = 0.7f, topK = 32, topP = 0.9f, maxTokens = 1024),
        )
      assertTrue(chat1.title.length <= 40)
      assertTrue(chat1.title.startsWith("Explain the differences"))
      assertEquals("user", userMsg1.role)

      // 2. Stopped assistant reply (e.g. cancelled or desktop disconnect mid-reply) is persisted
      val stoppedReply =
        store.recordAssistantMessage(
          chatId = chat1.id,
          content = "4-bit quantization cuts memory bandwidth in",
          thinking = "Comparing INT4 vs INT8",
          stopped = true,
        )
      assertNotNull(stoppedReply)
      assertTrue(stoppedReply!!.stopped)

      // 3. Create a second chat explicitly and append a turn
      val created2 =
        store.createChat(
          CreateChatRequest(title = "Fish Shell Notes", modelId = "Qwen2.5-1.5B-Instruct", taskId = "llm_chat")
        )
      store.recordUserMessage(
        chatId = created2.id,
        prompt = "Write a fish alias",
        modelId = "Qwen2.5-1.5B-Instruct",
        taskId = "llm_chat",
        systemPrompt = "",
        settings = ChatSettingsDto(),
      )
      store.recordAssistantMessage(
        chatId = created2.id,
        content = "alias g='git status'",
        thinking = null,
        stopped = false,
      )

      // 4. List newest first + pagination
      val page1 = store.listChats(limit = 1, offset = 0)
      assertEquals(2, page1.total)
      assertTrue(page1.hasMore)
      assertEquals(created2.id, page1.chats.single().id)
      assertEquals("alias g='git status'", page1.chats.single().lastMessagePreview)

      val page2 = store.listChats(limit = 1, offset = 1)
      assertFalse(page2.hasMore)
      assertEquals(chat1.id, page2.chats.single().id)

      // 5. Search matches title and message text
      val searchByMsg = store.searchChats("bandwidth")
      assertEquals(1, searchByMsg.total)
      assertEquals(chat1.id, searchByMsg.chats.single().id)

      val searchByTitle = store.searchChats("Fish Shell")
      assertEquals(1, searchByTitle.total)
      assertEquals(created2.id, searchByTitle.chats.single().id)

      // 6. Patch rename + pin
      val patched = store.updateChat(chat1.id, UpdateChatRequest(title = "Quantization Deep Dive", pinned = true))
      assertNotNull(patched)
      assertEquals("Quantization Deep Dive", patched!!.title)
      assertTrue(patched.pinned)

      // 7. Re-loading from disk preserves everything accurately
      val reloadedStore = ServerChatHistoryStore(storageDir = tmpDir)
      val detail = reloadedStore.getChat(chat1.id)
      assertNotNull(detail)
      assertEquals("Quantization Deep Dive", detail!!.chat.title)
      assertEquals(2, detail.messages.size)
      assertEquals("user", detail.messages[0].role)
      assertEquals("assistant", detail.messages[1].role)
      assertTrue(detail.messages[1].stopped)

      // 8. Path traversal IDs rejected
      assertNull(reloadedStore.getChat("../escape"))

      // 9. Delete single and clear remaining
      assertTrue(reloadedStore.deleteChat(created2.id))
      assertNull(reloadedStore.getChat(created2.id))
      assertEquals(1, reloadedStore.clearAll())
      assertEquals(0, reloadedStore.listChats().total)

      // 10. Create with pre-existing desktop cached messages backfills cleanly
      val imported =
        reloadedStore.createChat(
          CreateChatRequest(
            id = "imported-desktop-1",
            title = "Imported Chat",
            modelId = "Gemma3-1B-IT",
            taskId = "llm_chat",
            pinned = true,
            messages =
              listOf(
                ChatMessageRecordDto(
                  id = "m-u1",
                  chatId = "imported-desktop-1",
                  role = "user",
                  content = "Hi from desktop cache",
                  createdAt = 2_000_000L,
                ),
                ChatMessageRecordDto(
                  id = "m-a1",
                  chatId = "imported-desktop-1",
                  role = "assistant",
                  content = "Hello back",
                  createdAt = 2_000_100L,
                ),
              ),
          )
        )
      assertTrue(imported.pinned)
      val importedDetail = reloadedStore.getChat("imported-desktop-1")
      assertNotNull(importedDetail)
      assertEquals(2, importedDetail!!.messages.size)
    } finally {
      tmpDir.deleteRecursively()
    }
  }
}
