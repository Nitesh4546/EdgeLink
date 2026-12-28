# 08 — Model Management

## Model Catalog & Allowlist Fallback
`ServerModelCatalog.kt` resolves the model catalog in the following order:
1. **Local test override** (if a local test allowlist file is present).
2. **Remote versioned allowlist:** Disabled by default (`ALLOWLIST_BASE_URL = ""`) so EdgeLink makes no unsolicited requests to upstream GitHub repos.
3. **Cached allowlist:** `model_allowlist.json` in app-specific storage (if previously cached).
4. **Bundled asset fallback:** `Android/src/app/src/main/assets/model_allowlist_bundled.json`.

## Hugging Face Authentication & Gated Models
- Models hosted on Hugging Face without gating download directly.
- Gated models (such as Gemma) require:
  1. Accepting the model's license terms on Hugging Face (`NEEDS_LICENSE_ACCEPTANCE` if unaccepted).
  2. Saving a valid `hf_...` read token via `PUT /api/hf-token` (`NEEDS_SIGN_IN` on HTTP `401`).
- Tokens are verified against `https://huggingface.co/api/whoami-v2` before saving.

## Downloads & Storage
- Downloads execute **directly on the Android phone** via `ServerDownloadCoordinator` (`POST /api/models/{name}/download`).
- Free internal storage is checked before starting (`507 Insufficient Storage` if insufficient).
- Progress streams over SSE (`/api/downloads/events`). Active downloads can be cancelled via `DELETE /api/models/{name}/download`.
- Deleting a model file (`DELETE /api/models/{name}`) is blocked (`409 Conflict`) while that model is loaded or inference is active.

## RAM Estimation & Memory Preflight
Before loading a model (after unloading any previously loaded model), `DeviceHealthMonitor.kt` computes:

$$\text{modelWeightsEstimateMb} = \left\lceil \frac{\text{modelSizeBytes} \times 1.3}{1024 \times 1024} \right\rceil \quad (\text{fallback } 500\text{ MB if size unknown})$$

$$\text{kvCacheEstimateMb} = \left\lceil \frac{\max(\text{maxTokens}, 128) \times 128\text{ KB}}{1024} \right\rceil$$

$$\text{estimatedRequiredMb} = \text{modelWeightsEstimateMb} + \text{kvCacheEstimateMb} + 300\text{ MB}$$

$$\text{usableAvailMb} = \max(\text{availMemMb} - 400\text{ MB}, 0)$$

- **Rejection (`507 insufficient_ram`):** Triggered if `lowMemory == true` or `estimatedRequiredMb > usableAvailMb`.
- **Warning (`80%` threshold):** If `estimatedRequiredMb >= 0.80 * usableAvailMb`, loading succeeds with warning `"low memory, expect slowness"`.
- **Force-load (`force: true`):** Bypasses RAM preflight rejection with a low-memory warning; however, Android's low-memory killer (LMK) may still terminate the process under severe memory pressure.

## Thermal Checks
- `PowerManager.currentThermalStatus` is evaluated during preflight and inference:
  - **`>= THERMAL_STATUS_CRITICAL`:** Refuses model load (`503 thermal_throttling`).
  - **`>= THERMAL_STATUS_MODERATE`:** Attaches a throttling warning to runtime status.

## `maxTokens` Contract & Session Recovery
- **Allowed range:** `128` (`MIN_ALLOWED_TOKENS`) up to the device ceiling (`maxTokensMax`, e.g., `2048` on 4 GB RAM devices like `SM-A226B`).
- **Load clamping:** Requesting `maxTokens > maxTokensMax` during `/load` clamps to the ceiling and returns a `warnings` entry. Requesting `< 128` returns `400 Bad Request`.
- **Prompt length guard & recovery:** Before invoking LiteRT-LM, `ServerRuntimeCoordinator` validates the prompt token estimate against `maxTokens`. Oversized prompts return `prompt_too_long` without touching the native `Conversation`. If any native error or cancellation occurs mid-turn, the next turn recreates the native `Conversation` and replays completed user/assistant pairs from `ServerChatHistoryStore`.
