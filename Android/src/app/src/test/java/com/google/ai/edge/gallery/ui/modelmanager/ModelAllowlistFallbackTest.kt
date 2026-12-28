package com.google.ai.edge.gallery.ui.modelmanager

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelAllowlistFallbackTest {

  private fun validJson(modelName: String): String =
    """
    {
      "models": [
        {
          "name": "$modelName",
          "modelId": "litert-community/$modelName",
          "modelFile": "$modelName.litertlm",
          "description": "Test model",
          "sizeInBytes": 1024,
          "taskTypes": ["llm_chat"]
        }
      ]
    }
    """.trimIndent()

  @Test
  fun remoteSuccessSavesToCacheAndLogsRemoteSource() {
    var cached: String? = null
    val loggedSources = mutableListOf<String>()

    val res =
      ModelAllowlistLoader.resolveAllowlistWithFallback(
        readLocalTestJson = { null },
        fetchRemoteJson = { validJson("RemoteModel") },
        readCachedJson = { cached },
        writeCachedJson = { cached = it },
        readBundledJson = { validJson("BundledModel") },
        onSourceResolved = { loggedSources.add(it) },
      )

    assertEquals("remote", res.source)
    assertEquals(listOf("remote"), loggedSources)
    assertNotNull(res.allowlist)
    assertEquals("RemoteModel", res.allowlist?.models?.single()?.name)
    assertNotNull(cached)
    assertTrue(cached!!.contains("RemoteModel"))
  }

  @Test
  fun invalidOrEmptyRemoteDoesNotOverwriteValidCacheAndFallsBackToCache() {
    val existingCache = validJson("CachedModel")
    var cacheContent = existingCache
    var writeCount = 0

    for (badRemote in listOf(null, "", "{}", """{"models":[]}""", """{"models":null}""", "not-json")) {
      val sources = mutableListOf<String>()
      val res =
        ModelAllowlistLoader.resolveAllowlistWithFallback(
          readLocalTestJson = { null },
          fetchRemoteJson = { badRemote },
          readCachedJson = { cacheContent },
          writeCachedJson = {
            writeCount += 1
            cacheContent = it
          },
          readBundledJson = { validJson("BundledModel") },
          onSourceResolved = { sources.add(it) },
        )

      assertEquals("cache", res.source)
      assertEquals(listOf("cache"), sources)
      assertEquals("CachedModel", res.allowlist?.models?.single()?.name)
      assertEquals(existingCache, cacheContent)
      assertEquals(0, writeCount)
    }
  }

  @Test
  fun missingOrCorruptCacheFallsBackToBundledAndLogsBundled() {
    val sources = mutableListOf<String>()

    val res =
      ModelAllowlistLoader.resolveAllowlistWithFallback(
        readLocalTestJson = { null },
        fetchRemoteJson = { null },
        readCachedJson = { """{"models":[]}""" },
        writeCachedJson = {},
        readBundledJson = { validJson("BundledModel") },
        onSourceResolved = { sources.add(it) },
      )

    assertEquals("bundled", res.source)
    assertEquals(listOf("bundled"), sources)
    assertEquals("BundledModel", res.allowlist?.models?.single()?.name)
  }

  @Test
  fun returnsNullWhenAllSourcesFail() {
    val sources = mutableListOf<String>()

    val res =
      ModelAllowlistLoader.resolveAllowlistWithFallback(
        readLocalTestJson = { null },
        fetchRemoteJson = { null },
        readCachedJson = { "corrupt" },
        writeCachedJson = {},
        readBundledJson = { "{}" },
        onSourceResolved = { sources.add(it) },
      )

    assertNull(res.allowlist)
    assertEquals("none", res.source)
    assertEquals(listOf("none"), sources)
  }
}
