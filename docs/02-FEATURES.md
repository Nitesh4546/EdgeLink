# 02 — Features (Version 1)

See [01 — Overview](01-OVERVIEW.md) for project scope and [07 — API Reference](07-API-REFERENCE.md) for route schemas.

## Android Application (`com.edgelink.app`)
- **Foreground Inference Server (`ServerService`):** Runs Ktor CIO on `127.0.0.1:8080`, holds a partial wake lock (`EdgeLink::HeadlessServerWakeLock`), and surfaces pairing codes and live status via notification channel `edgelink_inference_server`.
- **Unified Chat History (`ServerChatsScreen`):** Lists mobile and desktop conversations grouped by day (`Today`, `Yesterday`, `Previous 7 days`, `Older`), with search, pin/unpin, rename, delete, message copy, and **Continue chat** (opens `LlmChatScreen` with restored history).
- **Mobile AI Chat Persistence:** `LlmChatViewModel` records `llm_chat` turns to `ServerChatHistoryStore` so mobile chats sync to Desktop.
- **Settings & Compliance:** Theme selector (Auto/Light/Dark), **Auto start on boot** on Android 12–14, **Battery optimization** Doze exemption check/request, and **About EdgeLink** with a bundled Open-Source Licenses viewer (`assets/licenses/oss_licenses.txt`).
- **Telemetry Removed:** Firebase Analytics, FCM, Play Services OSS Licenses, and upstream allowlist/release polling are disabled or removed.

## Desktop Application (`com.edgelink.desktop`)
- **Navigation & Shell:** Pinned top app bar and collapsible side navigation rail (`Connection`, `Home`, `Models`, `Chat`, `About`) with EdgeLink Teal Material 3 light/dark themes and bundled `Nunito` typography.
- **Connection Screen:** Live ADB status, USB device info, 6-digit pairing approval dialog (`Allow`, `Deny`, `Always allow`), trusted-device management (`Forget`), Doze warning with copyable ADB command, and legacy phone app detection (`"Install the new EdgeLink app on the phone"`).
- **Models Screen:** Catalog view with bundled preview fallback, Hugging Face token input/clear, download progress/cancel/delete, load/unload controls, `maxTokens` slider (`128` to device ceiling), and `Load anyway` (`force`) override for low-RAM `507` responses.
- **Chat Workspace:** Centered empty composer docking to bottom after first turn, Markdown + KaTeX + syntax-highlighted code blocks, Stop button (`/api/chat/stop`), response/thinking duration pill next to Copy/Regenerate, sampler settings drawer (`temperature`, `topK`, `topP`, `maxTokens`, `systemPrompt`), and offline read-only cache with post-reconnect sync.
- **Background Notifications (Linux):** Sends a `notify-send` alert with the EdgeLink icon when generation finishes while the desktop window is unfocused or minimized.
- **Legacy Data Migration:** On first run, copies `trusted_devices.json` and `chat_history_cache.json` from `com.google.aiedge.gallery.desktop` if present.

## USB Connectivity, Pairing & Recovery
- Automatic `adb -d reverse tcp:9000 tcp:9000` and `adb -d forward tcp:8080 tcp:8080` tunnel setup.
- Exponential backoff (`3s -> 5s -> 10s -> 30s`) on handshake connection refused, reset immediately on `USB_STATE` changes or `/api/pair/reconnect`.
- Desktop health probe polls `GET /api/status` every 5 seconds (2-second timeout) and transitions to disconnected after 2 consecutive failures or `401`.
- Phone sends a best-effort `"bye"` control message on `ServerService` stop so Desktop transitions immediately.
- On Android 12–14, `BootReceiver` starts `ServerService` after reboot when enabled and permitted. On Android 15 and later, open EdgeLink and tap **Start Desktop Connection**. [Android foreground-service types](https://developer.android.com/develop/background-work/services/fgs/service-types#data-sync)

## Model Management, Preflight & Inference
- **Bundled Allowlist + Hugging Face:** Loads `model_allowlist_bundled.json` (plus cached allowlist if present) and verifies/stores `hf_...` tokens on the phone (`PUT /api/hf-token`).
- **RAM & Thermal Preflight:** Estimates required RAM (weights * 1.3 + KV cache + 300 MB overhead) against `MemAvailable - 400 MB` reserve, blocking at `THERMAL_STATUS_CRITICAL` (`503`) or low RAM (`507`).
- **SSE Streaming & OpenAI Endpoint:** Streams `start`, `token`, `done`, `error` events on `/api/chat`; exposes `GET /v1/models` and `POST /v1/chat/completions` (stateless unless `X-Save-Chat: true`).
- **Session Recovery:** Prompt-length validation (`prompt_too_long`) prevents native `Conversation` corruption; failed/cancelled turns re-seed persisted history cleanly.

## Feature Matrix: Supported vs. Deferred
| Capability | Status | Notes |
| :--- | :--- | :--- |
| `llm_chat` (AI Chat) | **Supported (v1)** | Full mobile & desktop support + shared history |
| `llm_prompt_lab` (Prompt Lab) | **Supported (v1)** | Single-turn prompt engineering on mobile & desktop |
| `llm_tiny_garden` (Tiny Garden) | **Phone-only (v1)** | Available on Android; not exposed for remote desktop inference |
| `llm_agent_chat`, `llm_ask_image`, `llm_ask_audio`, `smart_album`, `llm_mobile_actions`, `mp_scrapbook`, `video_moment_finder`, `llm_xr_language_teacher` | **Deferred** | Removed from v1 task lists; planned for future versions |
| Wi-Fi / LAN server mode | **Not Supported (v1)** | USB ADB loopback only (`127.0.0.1`) |
