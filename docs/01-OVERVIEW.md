# 01 — EdgeLink Overview

## What EdgeLink Is
**EdgeLink** is a local AI application consisting of an **Android server application** (`com.edgelink.app`) and a **desktop client** (`com.edgelink.desktop`). The Android device executes on-device AI models locally, while the desktop client connects over USB via Android Debug Bridge (`ADB`) to manage models and run multi-turn chat sessions from a laptop.

## The Problem It Solves
Modern open-weight LLMs can run locally on mid-range Android hardware, but typing long prompts, reading formatted Markdown/code, and managing sessions on a phone touchscreen is cumbersome—especially on spare or older devices. EdgeLink turns an Android phone into a dedicated local inference appliance controlled from your laptop without sending prompts or telemetry to external cloud servers.

## Intended Users
- **Developers and power users** who want a private, offline-capable local LLM setup using existing Android hardware.
- **Tinkerers** repurposing a spare Android phone as a USB-tethered AI inference node.

## How Android and Desktop Work Together
1. **Android (`ServerService`)** runs an embedded **Ktor CIO** HTTP/SSE server bound strictly to `127.0.0.1:8080` and a USB handshake client targeting `127.0.0.1:9000`.
2. **Desktop (Tauri + React)** watches `adb devices -l`, establishes `adb -d reverse tcp:9000 tcp:9000` and `adb -d forward tcp:8080 tcp:8080`, presents the 6-digit pairing prompt, and communicates with the phone API using an in-memory bearer token.
3. **Unified Storage:** Conversations from both mobile (`AI Chat`) and desktop are persisted on the phone in `ServerChatHistoryStore` (`filesDir/headless_chats/<uuid>.json`), allowing chats to be continued across devices.

## Main Technologies
| Layer | Stack |
| :--- | :--- |
| **Android App** | Kotlin `2.2.21`, Jetpack Compose + Material 3, Hilt, Protobuf DataStore, Ktor CIO (`3.4.3`), `litertlm-android` (`0.18.1`), MediaPipe Tasks |
| **Desktop Backend** | Rust (Edition 2021), Tauri v2, Tokio, Reqwest (`rustls-tls`), Serde |
| **Desktop Frontend** | React `18.3.1`, TypeScript `5.7.2`, Vite `6.0.7`, `markdown-it`, `highlight.js`, `KaTeX`, `DOMPurify` |
| **Transport** | USB ADB port forwarding (`8080`) and reverse tunneling (`9000`) |

## Version 1 Scope & Limitations
- **Supported Desktop Workflows:** `AI Chat` (`llm_chat`) and `Prompt Lab` (`llm_prompt_lab`). `Tiny Garden` (`llm_tiny_garden`) is available on phone only.
- **Deferred Tasks:** Multimodal/agentic tasks (`Agent Skills`, `Ask Image`, `Audio Scribe`, `Instant media search`, `Mobile Actions`, `Scrapbook`, `Video Moment Finder`, `XR Language Teacher`) are disabled in v1 for a future release.
- **Single Active Model:** Only one model can be loaded in phone RAM at a time; loading a new model unloads the previous one.
- **Single-Turn Serialization:** Inference requests are serialized by a mutex on the phone; concurrent chat turns return `409 Conflict`.
- **Desktop Notifications:** Background completion alerts (`notify-send`) are implemented for Linux; non-Linux desktop targets return `false`.

## Upstream Attribution
EdgeLink is licensed under the **Apache License, Version 2.0** (see [../LICENSE](../LICENSE) and [../NOTICE](../NOTICE)).  
Based on **Google AI Edge Gallery** (Copyright 2025 Google LLC, Apache License 2.0). EdgeLink is an independent project and is **not** an official Google product or affiliated with or endorsed by Google.

---
**Next:** [02 — Features](02-FEATURES.md) | [03 — User Guide](03-USER-GUIDE.md) | [06 — Architecture](06-ARCHITECTURE.md)
