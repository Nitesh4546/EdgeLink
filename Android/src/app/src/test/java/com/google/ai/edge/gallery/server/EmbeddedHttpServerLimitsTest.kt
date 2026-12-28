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

import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EmbeddedHttpServerLimitsTest {
  @Test
  fun readLimitedBodyTextAcceptsExactLimit() = runBlocking {
    val payload = "a".repeat(MAX_BODY_BYTES_TOKEN)
    val channel = ByteReadChannel(payload.toByteArray(Charsets.UTF_8))
    val result =
      readLimitedBodyText(
        channel = channel,
        declaredContentLength = payload.length.toLong(),
        maxBytes = MAX_BODY_BYTES_TOKEN,
      )
    assertEquals(payload, result)
  }

  @Test
  fun readLimitedBodyTextRejectsDeclaredContentLengthOverLimit() = runBlocking {
    val channel = ByteReadChannel("small".toByteArray(Charsets.UTF_8))
    var caught: RequestPayloadTooLargeException? = null
    try {
      readLimitedBodyText(
        channel = channel,
        declaredContentLength = (MAX_BODY_BYTES_DEFAULT + 1).toLong(),
        maxBytes = MAX_BODY_BYTES_DEFAULT,
      )
    } catch (e: RequestPayloadTooLargeException) {
      caught = e
    }
    assertNotNull(caught)
    assertEquals(MAX_BODY_BYTES_DEFAULT, caught?.limitBytes)
  }

  @Test
  fun readLimitedBodyTextRejectsChunkedStreamWithoutContentLengthOverLimit() = runBlocking {
    val payload = "x".repeat(MAX_BODY_BYTES_TOKEN + 64)
    val channel = ByteReadChannel(payload.toByteArray(Charsets.UTF_8))
    var caught: RequestPayloadTooLargeException? = null
    try {
      readLimitedBodyText(
        channel = channel,
        declaredContentLength = null,
        maxBytes = MAX_BODY_BYTES_TOKEN,
      )
    } catch (e: RequestPayloadTooLargeException) {
      caught = e
    }
    assertNotNull(caught)
    assertTrue((caught?.observedBytes ?: 0L) > MAX_BODY_BYTES_TOKEN)
  }

  @Test
  fun validateChatFieldLimitsEnforcesAllBounds() {
    assertNull(
      validateChatFieldLimits(
        title = "t".repeat(MAX_CHAT_TITLE_CHARS),
        systemPrompt = "s".repeat(MAX_SYSTEM_PROMPT_CHARS),
        content = "c".repeat(MAX_MESSAGE_CONTENT_CHARS),
        messages = List(MAX_CHAT_MESSAGES_COUNT) { "ok" },
      )
    )
    assertNotNull(validateChatFieldLimits(title = "t".repeat(MAX_CHAT_TITLE_CHARS + 1)))
    assertNotNull(
      validateChatFieldLimits(systemPrompt = "s".repeat(MAX_SYSTEM_PROMPT_CHARS + 1))
    )
    assertNotNull(
      validateChatFieldLimits(content = "c".repeat(MAX_MESSAGE_CONTENT_CHARS + 1))
    )
    assertNotNull(
      validateChatFieldLimits(messages = List(MAX_CHAT_MESSAGES_COUNT + 1) { "ok" })
    )
  }
}
