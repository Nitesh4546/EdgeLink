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

import android.os.Build
import com.google.ai.edge.gallery.server.ChatSettingsDto
import com.google.ai.edge.gallery.server.ChatSummaryDto
import java.time.LocalDateTime
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerChatsGroupingTest {

  private fun summary(id: String, updatedAt: Long, pinned: Boolean = false): ChatSummaryDto =
    ChatSummaryDto(
      id = id,
      title = "Chat $id",
      modelId = "Gemma3-1B-IT",
      taskId = "llm_chat",
      systemPrompt = "",
      settings = ChatSettingsDto(),
      createdAt = updatedAt,
      updatedAt = updatedAt,
      pinned = pinned,
      lastMessagePreview = "Preview",
      messageCount = 2,
    )

  @Test
  fun groupsIntoPinnedTodayYesterdayAndEarlier() {
    val zone = ZoneOffset.UTC
    val now = LocalDateTime.of(2026, 12, 3, 15, 0).toInstant(zone).toEpochMilli()
    val todayTs = LocalDateTime.of(2026, 12, 3, 9, 0).toInstant(zone).toEpochMilli()
    val yesterdayTs = LocalDateTime.of(2026, 12, 2, 18, 0).toInstant(zone).toEpochMilli()
    val earlierTs = LocalDateTime.of(2026, 11, 25, 12, 0).toInstant(zone).toEpochMilli()

    val sections =
      groupServerChatsByDay(
        chats =
          listOf(
            summary("earlier", earlierTs),
            summary("yesterday", yesterdayTs),
            summary("today", todayTs),
            summary("pinned-old", earlierTs - 1000, pinned = true),
          ),
        nowMs = now,
        zoneId = zone,
      )

    assertEquals(listOf("Pinned", "Today", "Yesterday", "Earlier"), sections.map { it.label })
    assertEquals(listOf("pinned-old"), sections[0].chats.map { it.id })
    assertEquals(listOf("today"), sections[1].chats.map { it.id })
    assertEquals(listOf("yesterday"), sections[2].chats.map { it.id })
    assertEquals(listOf("earlier"), sections[3].chats.map { it.id })
  }

  @Test
  fun clipboardSnackbarSuppressedOnAndroid13Plus() {
    assertTrue(shouldShowClipboardSnackbar(Build.VERSION_CODES.S_V2))
    assertFalse(shouldShowClipboardSnackbar(Build.VERSION_CODES.TIRAMISU))
    assertFalse(shouldShowClipboardSnackbar(Build.VERSION_CODES.UPSIDE_DOWN_CAKE))
  }
}
