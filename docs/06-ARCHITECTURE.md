# 06 — Technical Architecture

## 1. System Architecture
```mermaid
flowchart LR
  subgraph Laptop["Desktop Client (com.edgelink.desktop)"]
    UI["React + TS UI (Vite)"]
    Store["chatStore.ts & Offline Cache"]
    Rust["Tauri Rust Backend (edgelink_desktop_lib)"]
    ADB["adb.rs (Device Watcher & Tunnels)"]
    HS_Server["handshake.rs (TCP 127.0.0.1:9000)"]
    HTTP_Client["api_client.rs / chat.rs / sse.rs"]
    UI <--> Store
    UI <--> Rust
    Rust --> ADB
    Rust --> HS_Server
    Rust --> HTTP_Client
  end

  subgraph USB["USB ADB Tunnels"]
    Rev["adb -d reverse tcp:9000 tcp:9000"]
    Fwd["adb -d forward tcp:8080 tcp:8080"]
  end

  subgraph Phone["Android App (com.edgelink.app)"]
    Svc["ServerService (Foreground + WakeLock)"]
    HS_Client["UsbHandshakeManager"]
    Ktor["EmbeddedHttpServer (Ktor CIO 127.0.0.1:8080)"]
    Coord["ServerRuntimeCoordinator"]
    Preflight["DeviceHealthMonitor (RAM & Thermal)"]
    History["ServerChatHistoryStore (headless_chats/*.json)"]
    MobileUI["LlmChatViewModel & ServerChatsScreen"]
    LiteRT["LiteRT-LM Native Conversation"]

    Svc --> HS_Client
    Svc --> Ktor
    Ktor --> Coord
    Ktor --> History
    Coord --> Preflight
    Coord --> LiteRT
    MobileUI --> History
    MobileUI --> LiteRT
  end

  HS_Client -- "ConnectionRequest / bye" --> Rev --> HS_Server
  HTTP_Client -- "HTTPS/HTTP + Bearer Token + SSE" --> Fwd --> Ktor
```

## 2. USB Pairing Sequence
```mermaid
sequenceDiagram
  participant Phone as Android (UsbHandshakeManager)
  participant ADB as USB ADB (reverse:9000 / forward:8080)
  participant Desktop as Desktop (handshake.rs + UI)

  Note over Phone: USB_STATE connected=true -> generates 6-digit pairingCode
  Phone->>ADB: TCP connect 127.0.0.1:9000
  ADB->>Desktop: ConnectionRequest (deviceName, model, pairingCode)
  alt Device in trusted_devices.json
    Desktop-->>Phone: ConnectionResponse (approved=true, token=<random>)
  else Untrusted device
    Desktop->>Desktop: Show approval dialog with 6-digit code
    alt User clicks Allow / Always allow
      Desktop-->>Phone: ConnectionResponse (approved=true, token=<random>)
    else User clicks Deny
      Desktop-->>Phone: ConnectionResponse (approved=false)
    end
  end
  Note over Phone: Token stored in memory only (never written to disk)
```

## 3. Model Download & Loading Workflow
```mermaid
flowchart TD
  Start["Desktop: Click Download"] --> PostDL["POST /api/models/{name}/download"]
  PostDL --> CheckStorage{"Enough Phone Storage?"}
  CheckStorage -- "No" --> Err507S["507 insufficient_storage"]
  CheckStorage -- "Yes" --> PhoneDL["Phone downloads from Hugging Face (SSE /api/downloads/events)"]
  PhoneDL -- "Offline" --> ErrNet["Error: Phone needs internet connection"]
  PhoneDL -- "401/403" --> ErrAuth["NEEDS_SIGN_IN / NEEDS_LICENSE_ACCEPTANCE"]
  PhoneDL -- "Success" --> ClickLoad["Desktop: Click Load -> POST /api/models/{name}/load"]
  ClickLoad --> UnloadPrev["Unload any active model first"]
  UnloadPrev --> CheckPreflight["DeviceHealthMonitor RAM & Thermal Preflight"]
  CheckPreflight -- "Thermal >= CRITICAL" --> Err503["503 thermal_throttling"]
  CheckPreflight -- "RAM insufficient & !force" --> Err507R["507 insufficient_ram (offers Load anyway)"]
  CheckPreflight -- "OK or force=true" --> InitLiteRT["Initialize LiteRT-LM Runtime (clamping maxTokens if > ceiling)"]
  InitLiteRT --> Ready["200 Loaded + warnings[]"]
```

## 4. Chat Inference & SSE Streaming Workflow
```mermaid
sequenceDiagram
  participant UI as Desktop ChatScreen / chatStore
  participant Rust as chat.rs
  participant Ktor as EmbeddedHttpServer (:8080)
  participant Coord as ServerRuntimeCoordinator
  participant Store as ServerChatHistoryStore

  UI->>Rust: start_chat_stream(chatId, prompt, settings)
  Rust->>Ktor: POST /api/chat (Bearer token, max 256 KB)
  Ktor->>Coord: Validate prompt length <= maxTokens
  alt Prompt exceeds limit
    Coord-->>Ktor: prompt_too_long (native Conversation untouched)
    Ktor-->>UI: error event (no session poisoning)
  else Valid prompt
    Coord->>Store: recordUserMessage()
    Coord->>Ktor: emit SSE event: start
    loop Token streaming
      Coord->>Ktor: emit SSE event: token (delta + optional thinking)
      Ktor-->>UI: stream chunks + 200ms heartbeat disconnect check
    end
    alt Completed normally
      Coord->>Store: recordAssistantMessage(stopped=false)
      Coord->>Ktor: emit SSE event: done (durationMs, ttftMs)
    else User clicks Stop (/api/chat/stop) or socket closes
      Coord->>Coord: cancelProcess() + release lock
      Coord->>Store: recordAssistantMessage(stopped=true)
      Coord->>Coord: Re-seed Conversation from Store on next turn
    end
  end
```

## 5. Disconnect & Reconnection Workflow
```mermaid
flowchart TD
  Connected["Desktop State: Connected"] --> Probe["5s Health Probe: GET /api/status (2s timeout)"]
  PhoneStop["Phone ServerService stops"] --> Bye["Best-effort 'bye' to :9000"] --> Offline
  CableUnplug["USB unplugged"] --> ClearToken["Phone clears in-memory token"]
  Probe -- "2 consecutive failures or 401" --> Offline["Desktop: Waiting for Handshake (Composer disabled, read-only cache)"]
  Offline --> Watch["adb.rs recreates reverse:9000 & forward:8080"]
  Watch --> Poke["POST /api/pair/reconnect (unauthenticated only when unpaired)"]
  Poke --> Backoff["Phone resets backoff (3s/5s/10s/30s) & retries :9000"]
  Backoff --> RePair["Auto-approve if trusted, else prompt user -> Sync chats"]
```

---
**See also:** [07 — API Reference](07-API-REFERENCE.md) | [08 — Model Management](08-MODEL-MANAGEMENT.md) | [09 — Security](09-SECURITY.md)
