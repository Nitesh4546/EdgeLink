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

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import com.google.ai.edge.gallery.common.HardwareUtils
import com.google.ai.edge.gallery.data.Accelerator
import com.google.ai.edge.gallery.data.Model
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

data class MemorySnapshot(
  val availMemBytes: Long,
  val totalMemBytes: Long,
  val lowMemory: Boolean,
) {
  val availMemMb: Long
    get() = availMemBytes / BYTES_IN_MB

  val totalMemMb: Long
    get() = totalMemBytes / BYTES_IN_MB
}

data class BatterySnapshot(
  val percent: Int,
  val tempCelsius: Float,
  val isUsbPlugged: Boolean,
)

data class ThermalSnapshot(
  val statusCode: Int,
  val statusLabel: String,
  val headroom: Float?,
)

data class LoadPreflightResult(
  val canLoad: Boolean,
  val availMemMb: Long,
  val totalMemMb: Long = 0L,
  val estimatedRequiredMb: Long,
  val lowMemory: Boolean = false,
  val thermalStatus: String = "NONE",
  val thermalStatusCode: Int = 0,
  val thermalHeadroom: Float? = null,
  val warning: String? = null,
  val reason: String? = null,
  val modelFileSizeMb: Long = 0L,
  val modelWeightsEstimateMb: Long = 0L,
  val kvCacheEstimateMb: Long = 0L,
  val runtimeOverheadMb: Long = 0L,
  val androidReserveMb: Long = ANDROID_RESERVE_MB,
  val usableAvailMb: Long = availMemMb,
  val estimateMaxTokens: Int = DEFAULT_RECOMMENDED_MAX_TOKENS,
)

private const val BYTES_IN_MB = 1024L * 1024L
private const val BYTES_IN_GB = 1024L * 1024L * 1024L
internal const val DEFAULT_RECOMMENDED_MAX_TOKENS = 1024
internal const val ANDROID_RESERVE_MB = 400L
internal const val RUNTIME_OVERHEAD_MB = 300L
internal const val KV_CACHE_KB_PER_TOKEN = 128L

/**
 * Monitors device memory, battery, USB power state, and thermal status via [PowerManager] and
 * [ActivityManager], and provides conservative defaults for low-RAM CPU devices such as Galaxy A22.
 */
@Singleton
class DeviceHealthMonitor
@Inject
constructor(@ApplicationContext private val context: Context) {

  private val activityManager =
    context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
  private val powerManager =
    context.getSystemService(Context.POWER_SERVICE) as? PowerManager

  @SuppressLint("HardwareIds")
  fun getDeviceId(): String {
    val androidId =
      Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
        ?.takeIf { it.isNotBlank() }
    return androidId ?: "${Build.MANUFACTURER}-${Build.MODEL}-${Build.DEVICE}"
  }

  fun getDeviceDisplayName(): String {
    val manufacturer = Build.MANUFACTURER.orEmpty().trim()
    val model = Build.MODEL.orEmpty().trim()
    return if (model.startsWith(manufacturer, ignoreCase = true)) {
      model
    } else {
      "$manufacturer $model".trim()
    }
  }

  fun readMemorySnapshot(): MemorySnapshot {
    val info = ActivityManager.MemoryInfo()
    activityManager?.getMemoryInfo(info)
    return MemorySnapshot(
      availMemBytes = info.availMem,
      totalMemBytes = info.totalMem,
      lowMemory = info.lowMemory,
    )
  }

  fun readBatterySnapshot(): BatterySnapshot {
    val batteryIntent =
      context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    return parseBatteryIntent(batteryIntent)
  }

  fun parseBatteryIntent(intent: Intent?): BatterySnapshot {
    if (intent == null) {
      return BatterySnapshot(percent = -1, tempCelsius = 0f, isUsbPlugged = false)
    }
    val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
    val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
    val percent =
      if (level >= 0 && scale > 0) {
        ((level * 100f) / scale).toInt().coerceIn(0, 100)
      } else {
        -1
      }
    val tempTenths = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0)
    val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
    val isUsbPlugged = (plugged and BatteryManager.BATTERY_PLUGGED_USB) != 0
    return BatterySnapshot(
      percent = percent,
      tempCelsius = tempTenths / 10f,
      isUsbPlugged = isUsbPlugged,
    )
  }

  fun readThermalSnapshot(): ThermalSnapshot {
    val code =
      try {
        powerManager?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE
      } catch (_: Exception) {
        PowerManager.THERMAL_STATUS_NONE
      }
    val label =
      when (code) {
        PowerManager.THERMAL_STATUS_NONE -> "NONE"
        PowerManager.THERMAL_STATUS_LIGHT -> "LIGHT"
        PowerManager.THERMAL_STATUS_MODERATE -> "MODERATE"
        PowerManager.THERMAL_STATUS_SEVERE -> "SEVERE"
        PowerManager.THERMAL_STATUS_CRITICAL -> "CRITICAL"
        PowerManager.THERMAL_STATUS_EMERGENCY -> "EMERGENCY"
        PowerManager.THERMAL_STATUS_SHUTDOWN -> "SHUTDOWN"
        else -> "UNKNOWN($code)"
      }
    val headroom =
      try {
        powerManager?.getThermalHeadroom(0)?.takeIf { !it.isNaN() && it >= 0f }
      } catch (_: Exception) {
        null
      }
    return ThermalSnapshot(statusCode = code, statusLabel = label, headroom = headroom)
  }

  /**
   * Returns `true` when Android battery optimization (Doze / App Standby) restricts this app.
   */
  fun isBatteryOptimized(): Boolean =
    try {
      powerManager?.isIgnoringBatteryOptimizations(context.packageName) == false
    } catch (_: Exception) {
      false
    }

  /** Headless mode targets weak-GPU/NPU phones (e.g. Galaxy A22) and defaults to CPU. */
  fun defaultBackend(): Accelerator {
    if (HardwareUtils.isOldMaliGpu()) {
      return Accelerator.CPU
    }
    return Accelerator.CPU
  }

  /** Default maxNumTokens: 1024 on <=6.5 GB devices (e.g. Galaxy A22), 2048 on higher-RAM phones. */
  fun recommendedMaxTokens(): Int {
    val totalMb = readMemorySnapshot().totalMemMb
    return if (totalMb <= 6656L) DEFAULT_RECOMMENDED_MAX_TOKENS else 2048
  }

  /** Upper safety bound configurable from settings for reloading the model. */
  fun maxAllowedTokens(): Int {
    val totalMb = readMemorySnapshot().totalMemMb
    return if (totalMb in 1L..6656L) 2048 else 4096
  }

  /**
   * Checks [ActivityManager.MemoryInfo.availMem] and thermal status before initializing a model.
   */
  fun canLoadModel(model: Model, maxTokens: Int = recommendedMaxTokens()): LoadPreflightResult {
    val memory = readMemorySnapshot()
    val thermal = readThermalSnapshot()
    return evaluatePreflight(
      memory = memory,
      thermal = thermal,
      modelSizeBytes = model.downloadInfo.effectiveSizeInBytes,
      maxTokens = maxTokens,
      minDeviceMemoryInGb = model.minDeviceMemoryInGb,
      modelName = model.name,
    )
  }

  fun currentPreflightSnapshot(
    model: Model? = null,
    maxTokens: Int = recommendedMaxTokens(),
  ): LoadPreflightResult {
    val memory = readMemorySnapshot()
    val thermal = readThermalSnapshot()
    if (model == null) {
      val usableAvailMb = (memory.availMemMb - ANDROID_RESERVE_MB).coerceAtLeast(0L)
      return LoadPreflightResult(
        canLoad = !memory.lowMemory && thermal.statusCode < PowerManager.THERMAL_STATUS_CRITICAL,
        availMemMb = memory.availMemMb,
        totalMemMb = memory.totalMemMb,
        estimatedRequiredMb = 0L,
        lowMemory = memory.lowMemory,
        thermalStatus = thermal.statusLabel,
        thermalStatusCode = thermal.statusCode,
        thermalHeadroom = thermal.headroom,
        androidReserveMb = ANDROID_RESERVE_MB,
        usableAvailMb = usableAvailMb,
        estimateMaxTokens = maxTokens,
      )
    }
    return evaluatePreflight(
      memory = memory,
      thermal = thermal,
      modelSizeBytes = model.downloadInfo.effectiveSizeInBytes,
      maxTokens = maxTokens,
      minDeviceMemoryInGb = model.minDeviceMemoryInGb,
      modelName = model.name,
    )
  }

  companion object {
    internal fun evaluatePreflight(
      memory: MemorySnapshot,
      thermal: ThermalSnapshot,
      modelSizeBytes: Long,
      maxTokens: Int = DEFAULT_RECOMMENDED_MAX_TOKENS,
      @Suppress("UNUSED_PARAMETER") minDeviceMemoryInGb: Int? = null,
      modelName: String,
    ): LoadPreflightResult {
      val availMb = memory.availMemMb
      val totalMb = memory.totalMemMb
      val effectiveTokens = maxTokens.coerceAtLeast(128)
      val modelFileSizeMb =
        if (modelSizeBytes > 0L) (modelSizeBytes + BYTES_IN_MB - 1L) / BYTES_IN_MB else 0L
      val modelWeightsEstimateMb =
        if (modelSizeBytes > 0L) {
          ((modelSizeBytes * 13L) + (10L * BYTES_IN_MB - 1L)) / (10L * BYTES_IN_MB)
        } else {
          500L
        }
      val kvCacheEstimateMb =
        ((effectiveTokens.toLong() * KV_CACHE_KB_PER_TOKEN) + 1023L) / 1024L
      val estimatedRequiredMb = modelWeightsEstimateMb + kvCacheEstimateMb + RUNTIME_OVERHEAD_MB
      val usableAvailMb = (availMb - ANDROID_RESERVE_MB).coerceAtLeast(0L)

      val breakdown =
        "file=${modelFileSizeMb}MB (*1.3=${modelWeightsEstimateMb}MB) + " +
          "kv_cache=${kvCacheEstimateMb}MB (${effectiveTokens}tok) + " +
          "overhead=${RUNTIME_OVERHEAD_MB}MB = ${estimatedRequiredMb}MB est; " +
          "MemAvailable=${availMb}MB - ${ANDROID_RESERVE_MB}MB reserve = ${usableAvailMb}MB usable"

      fun resultWith(
        canLoad: Boolean,
        lowMemoryFlag: Boolean,
        warning: String? = null,
        reason: String? = null,
      ) =
        LoadPreflightResult(
          canLoad = canLoad,
          availMemMb = availMb,
          totalMemMb = totalMb,
          estimatedRequiredMb = estimatedRequiredMb,
          lowMemory = lowMemoryFlag,
          thermalStatus = thermal.statusLabel,
          thermalStatusCode = thermal.statusCode,
          thermalHeadroom = thermal.headroom,
          warning = warning,
          reason = reason,
          modelFileSizeMb = modelFileSizeMb,
          modelWeightsEstimateMb = modelWeightsEstimateMb,
          kvCacheEstimateMb = kvCacheEstimateMb,
          runtimeOverheadMb = RUNTIME_OVERHEAD_MB,
          androidReserveMb = ANDROID_RESERVE_MB,
          usableAvailMb = usableAvailMb,
          estimateMaxTokens = effectiveTokens,
        )

      if (thermal.statusCode >= PowerManager.THERMAL_STATUS_CRITICAL) {
        return resultWith(
          canLoad = false,
          lowMemoryFlag = memory.lowMemory,
          reason = "Device thermal status is ${thermal.statusLabel}; refusing model load.",
        )
      }
      if (memory.lowMemory) {
        return resultWith(
          canLoad = false,
          lowMemoryFlag = true,
          reason =
            "Device is in Android low-memory state ($breakdown). Pass force=true to override.",
        )
      }
      if (estimatedRequiredMb > usableAvailMb) {
        return resultWith(
          canLoad = false,
          lowMemoryFlag = false,
          reason =
            "Estimated RAM exceeds usable available memory for '$modelName' ($breakdown). Pass force=true to load anyway.",
        )
      }

      val warnings = mutableListOf<String>()
      if (thermal.statusCode >= PowerManager.THERMAL_STATUS_MODERATE) {
        warnings.add("Thermal status is ${thermal.statusLabel}; inference may throttle.")
      }
      if (estimatedRequiredMb * 100L >= usableAvailMb * 80L) {
        warnings.add("low memory, expect slowness ($breakdown).")
      }

      return resultWith(
        canLoad = true,
        lowMemoryFlag = false,
        warning = warnings.joinToString(" ").takeIf { it.isNotBlank() },
      )
    }
  }

  fun isRecommendedForDevice(model: Model): Boolean {
    if (!model.isLlm) return false
    val totalGb = readMemorySnapshot().totalMemBytes.toFloat() / BYTES_IN_GB
    val minMem = model.minDeviceMemoryInGb
    if (minMem != null && totalGb > 0f && minMem > totalGb + 0.5f) {
      return false
    }
    val sizeBytes = model.downloadInfo.effectiveSizeInBytes
    return sizeBytes in 1L..2_000_000_000L
  }
}
