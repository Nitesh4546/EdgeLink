# 07 — API Reference

All routes are served by **Ktor CIO** on `127.0.0.1:8080` (`EmbeddedHttpServer.kt`), accessed from Desktop via `adb -d forward tcp:8080 tcp:8080`.

## Authentication & Request Limits
- **Header:** `Authorization: Bearer <session_token>` (required on all endpoints except `POST /api/pair/reconnect` when no session is active). Invalid/missing tokens return `401 Unauthorized` (`{"error":"unauthorized","message":"Missing or invalid bearer token"}`).
- **Body Limits:** `256 KB` (`262,144` bytes) for chat and chat-management routes; `4 KB` (`4,096` bytes) for `PUT /api/hf-token`. Enforced on both `Content-Length` and chunked streams (`413 Payload Too Large`).

---

## 1. Pairing & Device Status

### `POST /api/pair/reconnect`
- **Auth:** Unauthenticated **only** when unpaired/waiting; requires valid bearer token when a session is active (`401` otherwise). Rate-limited (`1` request per `2` seconds).
- **Response:** `202 Accepted` (`{"requested":true}`) or `200 OK` (`{"requested":false}`).

### `GET /api/status`
- **Auth:** Bearer token.
- **Response (`200 OK`):**
```json
{
  "deviceModel": "SM-A226B",
  "androidVersion": "13",
  "ramFreeBytes": 1450000000,
  "ramTotalBytes": 4096000000,
  "lowMemory": false,
  "batteryPercent": 98,
  "batteryTempC": 29.4,
  "thermalStatus": "NONE",
  "batteryOptimized": true,
  "maxTokensMin": 128,
  "maxTokensMax": 2048,
  "supportedTasks": ["llm_chat", "llm_prompt_lab"],
  "loadedModel": "Gemma3-1B-IT"
}
```

---

## 2. Tasks, Catalog & Hugging Face Token

### `GET /api/tasks`
- **Response (`200 OK`):** Lists active tasks (`llm_chat`, `llm_prompt_lab`, `llm_tiny_garden`) with `id`, `label`, `shortDescription`, `description`, `supported`, `unsupportedReason`, and `modelCount`.

### `GET /api/models`
- **Response (`200 OK`):** Lists catalog entries (`allowlistSource`: `"remote:..."`, `"cached"`, or `"bundled"`), file sizes, `minDeviceMemoryInGb`, `taskIds`, `downloadStatus`, `requiresHfAuth`, and gated-auth state.

### `GET /api/hf-token` / `PUT /api/hf-token` / `DELETE /api/hf-token`
- **`GET`:** Returns `{"configured": true|false}`.
- **`PUT`:** Body `{"token":"hf_..."}` (max `4 KB`). Verifies token against Hugging Face `/api/whoami-v2` and saves it (`200 OK`), or returns `400` / `401` on invalid token.
- **`DELETE`:** Clears saved token (`200 OK`).

---

## 3. Model Downloads & Lifecycle

### `GET /api/downloads/events` & `GET /api/models/{name}/download/events`
- **Response (`text/event-stream`):** SSE snapshots of download progress (`status`, `receivedBytes`, `totalBytes`, `bytesPerSecond`, `remainingMs`, `authError`, `failureReason`, `errorMessage`) with 15s keepalive comments.

### `GET /api/models/{name}/download`
- **Response (`200 OK`):** Current `ModelDownloadStatusDto` snapshot (`404` if model not in catalog).

### `POST /api/models/{name}/download`
- **Response:** `202 Accepted` when queued; `404 Not Found` if unknown; `507 Insufficient Storage` if phone free storage is too low.

### `DELETE /api/models/{name}/download` & `DELETE /api/models/{name}`
- **`DELETE .../download`:** Cancels an active download (`200 OK`).
- **`DELETE /api/models/{name}`:** Deletes the local model file (`409 Conflict` if the model is currently loaded or inference is active).

### `GET /api/models/runtime`
- **Response (`200 OK`):** Current loaded model name, `taskId`, `state` (`IDLE`, `LOADING`, `LOADED`, `ERROR`), `maxTokens`, and `preflight` breakdown.

### `POST /api/models/{name}/load`
- **Request Body:** `{"taskId":"llm_chat","force":false,"maxTokens":1024}`
- **Response (`200 OK`):** Runtime state including `warnings[]` (e.g., if `maxTokens` exceeded device ceiling and was clamped).
- **Errors:** `400` (`maxTokens < 128`), `404` (missing model/file), `409` (inference busy), `503` (`thermal_throttling` at `CRITICAL`+), `507` (`insufficient_ram` unless `force: true`).

### `POST /api/models/unload`
- **Response (`200 OK`):** Unloads active model (`409 Conflict` if generation is running).

---

## 4. Inference & Chat

### `POST /api/chat`
- **Request Body:**
```json
{
  "chatId": "optional-uuid",
  "prompt": "Hello!",
  "model": "Gemma3-1B-IT",
  "taskId": "llm_chat",
  "systemPrompt": "",
  "temperature": 0.8,
  "topK": 40,
  "topP": 0.95,
  "maxTokens": 1024
}
```
- **Field Limits:** `systemPrompt <= 16 KB`, `prompt <= 64 KB`, `temperature`/`topK`/`topP`/`maxTokens` validated against `128..maxTokensMax` (`400` on out-of-range). Oversized prompts return `prompt_too_long` before mutating native `Conversation`.
- **SSE Events (`text/event-stream`):**
  - `event: start` → `{"chatId":"...","modelName":"...","taskId":"llm_chat"}`
  - `event: token` → `{"token":"...","thinking":null}`
  - `event: done` → `{"chatId":"...","finalResponse":"...","thinking":null,"cancelled":false,"durationMs":1840,"ttftMs":310}`
  - `event: error` → `{"error":"...","message":"..."}`

### `POST /api/chat/stop` & `POST /api/chat/reset`
- **`POST /api/chat/stop`:** Interrupts active inference, saves partial reply (`stopped: true`), and releases lock (`200 OK`).
- **`POST /api/chat/reset`:** Resets native conversation (`{"reset":true}`).

---

## 5. OpenAI-Compatible Endpoints

### `GET /v1/models`
- **Response (`200 OK`):** `{"object":"list","data":[{"id":"...","object":"model","owned_by":"edgelink"}]}`

### `POST /v1/chat/completions`
- **Headers:** Optional `X-Save-Chat: true` (stateless by default).
- **Request Body:** `{"model":"...","messages":[{"role":"user","content":"..."}],"temperature":0.8,"top_p":0.95,"max_tokens":1024,"stream":true}` (max `200` messages, each `<= 64 KB`).
- **Response:**
  - `stream: true`: SSE `data: {"id":"...","object":"chat.completion.chunk","choices":[{"index":0,"delta":{"content":"..."}}]}` ending with `data: [DONE]`.
  - `stream: false`: JSON `chat.completion` with `choices[0].message` and estimated `usage` counts.

---

## 6. Unified Chat History (`/api/chats`)
- `GET /api/chats?limit=50&offset=0` — Paginated `ChatListResponse` ordered by `pinned` then `updatedAt`.
- `GET /api/chats/search?q=...&limit=50` — Searches titles and message contents.
- `GET /api/chats/{id}` — Full `ChatDetailResponse` (`chat` + `messages[]`).
- `POST /api/chats` — Creates/imports a chat (`title <= 200` chars).
- `PATCH /api/chats/{id}` — Updates `title` and/or `pinned`.
- `DELETE /api/chats/{id}` — Deletes a single chat.
- `DELETE /api/chats` — Deletes all chats.
