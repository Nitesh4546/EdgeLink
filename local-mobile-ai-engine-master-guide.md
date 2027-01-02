# Local Mobile AI Engine: Master Feature Specification & Beginner's Build Guide

This document consolidates every feature, architectural decision, technical constraint, and learning milestone for your forked **Google AI Edge Gallery** project. It is designed specifically for a **pre-final year student** building with **Codex** and **AntiGravity**, starting from beginner-level Android development and model architecture knowledge.

---

## 1. Project Vision & Architectural Boundaries

* **Core Concept:** Turn an Android phone into a private, offline, USB-tethered local AI engine that serves both the mobile UI and your laptop (client-server model).
* **Base Codebase:** Forked open-source **Google AI Edge Gallery**, currently running local models (typically up to ~1B parameters via `llama.cpp` / LiteRT / MediaPipe).
* **Explicit Non-Goal (Scope Boundary):** **Do NOT build a custom mobile OS.** Building an OS introduces massive engineering overhead with little practical return. Stick strictly to the Android app + USB client-server architecture.
* **Key Hardware Reality:** Android imposes strict per-app heap/RAM limits regardless of total device RAM. Offloading heavy laptop builds (e.g., compiling APKs) to a phone is a net performance loss; instead, focus the phone on **lightweight, specialized, offline AI & automation tasks**.

---

## 2. Core & Future Features (Sorted by Priority)

| Priority | Feature | Category | Complexity | Key Learning Area |
| :--- | :--- | :--- | :--- | :--- |
| **P0** | **USB Client-Server & Shared Chat State** | Foundation (Existing/Enhance) | Low–Medium | `adb reverse`, SQLite, Foreground Services |
| **P0** | **Local API Proxy (OpenAI-Compatible)** | Core Infrastructure | Low–Medium | HTTP/SSE servers (Ktor/NanoHTTPD), Mutex queueing |
| **P1** | **Local File Indexing & Vector Database (Offline RAG)** | Core Intelligence | Medium | Chunking, Embeddings, SQLite FTS5 / `sqlite-vec` |
| **P2** | **Lightweight Workflow Engine (n8n-Lite)** | Automation | High | JSON DAG parsing, Android background execution |
| **P2** | **Model Chaining & Multi-Modal Orchestration** | High-Impact Feature | Medium–High | Input/output pipelines, specialized small models |
| **P2** | **Encrypted Local Vault** | Privacy & Security | Low–Medium | Android Keystore, `EncryptedSharedPreferences` |
| **P3** | **Local Task Scheduler** | Background Utility | Low–Medium | Android `WorkManager`, battery/thermal constraints |
| **Future** | **Specialized Small Models (Docs, VLM, Image Gen)** | Model Expansion | High | Distilled diffusion, vision-language adapters, fine-tuning |

---

## 3. In-Depth Feature Breakdown

### 3.1 USB Client-Server & Shared Chat State (P0 — Foundation)
* **What it does:** Keeps a persistent USB link between your laptop and phone so prompts sent from either device execute on the phone's local model and sync immediately in a shared chat history.
* **How it works:**
  * Uses `adb reverse tcp:8080 tcp:8080` (or `adb forward`) over USB to avoid Wi-Fi latency and keep traffic strictly local (`127.0.0.1`).
  * Stores all conversations in a single local **SQLite** database on the phone (single source of truth).
* **Why it matters:** Establishes the transport layer required by every other desktop-facing feature.

### 3.2 Local API Proxy (P0 — Core Infrastructure)
* **What it does:** Embeds a lightweight HTTP/WebSocket server inside the Android app that exposes your phone's local LLM using an **OpenAI-compatible REST API**. This allows desktop apps, IDEs, CLI tools, and scripts to use your phone as a drop-in local inference server.
* **Key Endpoints:**
  * `POST /v1/chat/completions` — supports streaming tokens (`stream: true`) via Server-Sent Events (SSE).
  * `GET /v1/models` — returns currently loaded model metadata and context limits.
  * `GET /health` — reports battery level, RAM pressure, thermal status (`PowerManager.getThermalStatus()`), and request queue depth.
* **Technical Guardrails:**
  * **FIFO Request Queue:** Mobile SoCs handle one inference stream reliably at a time. Serialize incoming desktop + mobile requests with a mutex/queue so the app does not crash under concurrent calls.
  * **Foreground Service:** Run the server inside an Android Foreground Service with a persistent notification so the OS does not kill it when the screen locks.
  * **Security:** Bind strictly to `127.0.0.1` over the USB tunnel; optionally add a session Bearer token.

### 3.3 Local File Indexing & Vector Database / Offline RAG (P1 — Core Intelligence)
* **What it does:** Lets the phone index your personal documents (`.md`, `.txt`, `.pdf`, `.csv`) and answer questions grounded in your actual files—completely offline.
* **What is a Vector Database (in simple terms)?**
  * A model cannot read all your files every time you ask a question. Instead, you convert chunks of your documents into lists of numbers called **embeddings** (vectors) that represent their *meaning*. A **vector database** stores those numbers so your app can quickly search and pull out the 2–3 most relevant chunks to feed into your prompt.
* **Implementation Pipeline:**
  1. **Folder Access:** Use Android's Storage Access Framework (`ACTION_OPEN_DOCUMENT_TREE`) for scoped-storage compliance.
  2. **Parsing & Chunking:** Split documents into overlapping ~300–500 token chunks (~50-token overlap) so they fit inside the tight context windows of ~1B models.
  3. **Hybrid Retrieval:**
     * *Step 1 (Fast & Low RAM):* SQLite **FTS5** (keyword/BM25 search).
     * *Step 2 (Semantic):* Lightweight quantized embedding model (~20–50 MB) stored in `sqlite-vec` or an in-memory flat index.
  4. **Incremental Updates:** Track `SHA-256` file hashes and `lastModified` timestamps so only changed files are re-indexed.

### 3.4 Lightweight Workflow Engine / n8n-Lite (P2 — Automation)
* **What it does:** Lets users export a lightweight workflow JSON from desktop **n8n** and execute it directly on the phone without self-hosting a full n8n server.
* **MVP Node Types:**
  * **Triggers:** Manual Run, Local Webhook (via the P0 API Proxy), or Schedule (via the P3 Scheduler).
  * **Core Logic:** `HTTP Request`, `Set / Edit Fields`, `IF / Switch`, lightweight JS expression evaluation (e.g., QuickJS).
  * **AI & Device Nodes:** `Local LLM Prompt`, `RAG Query`, `Read/Write Local File`, `Android Notification`.
* **Execution Design:** Parse n8n's `nodes` and `connections` JSON into a Directed Acyclic Graph (DAG). Validate on import and gracefully warn users if a workflow contains unsupported cloud-heavy nodes. Persist execution logs (status, duration, I/O payload) in SQLite.

### 3.5 Model Chaining & Multi-Modal Orchestration (P2 — High-Impact Feature)
* **What it does:** Links multiple small, specialized models in sequence so the output of one becomes the input of the next.
* **What is Model Chaining (in simple terms)?**
  * Instead of forcing one giant model to do everything, you create an assembly line of small models. Example: *PDF Analyzer Model extracts raw text & tables → Summarizer Model condenses it into bullet points → Local API/Notification saves or sends the digest.*
* **Why it stands out for a pre-final year project:** Shows systems engineering maturity—working *within* hardware constraints rather than ignoring them.
* **Execution Tip:** Unload/free the previous model from RAM (or use `mmap` swapping) before loading the next heavy model to stay under Android's memory ceiling.

### 3.6 Encrypted Local Vault (P2 — Privacy & Security)
* **What it does:** Protects sensitive user assets—external API tokens used in n8n workflows, indexed document metadata, and local chat history—so nothing sits in plaintext on the device.
* **Implementation:** Use Android **Keystore** + `EncryptedSharedPreferences` for credentials/tokens, and optionally encrypt the SQLite database (e.g., via SQLCipher) for high-sensitivity deployments.

### 3.7 Local Task Scheduler (P3 — Background Utility)
* **What it does:** Automates periodic jobs (daily note summaries, document re-indexing, log pruning) reliably without draining the battery.
* **Implementation:**
  * Use Android **`WorkManager`** (`PeriodicWorkRequest` for intervals ≥ 15 minutes; `OneTimeWorkRequest` for deferred jobs).
  * Enforce constraints: **Battery Not Low**, **Only While Charging** (for heavy batch indexing/chaining), and **Network Connected** (only for workflows with external HTTP nodes).

### 3.8 Future: Specialized Small Models & Memory Strategy (P3 / Future)
* **Engine Choice (`llama.cpp` vs. `baremetal.cpp`):**
  * **Keep `llama.cpp`.** While bare-metal engines can squeeze out raw decode speed by stripping OS abstractions and using rigid hardware-locked kernels, they sacrifice portability, broad model support, and prefill optimization. For an app running across diverse Android devices, `llama.cpp` is far more practical.
* **Handling Android's RAM Limit:**
  * Use **memory-mapped weights (`mmap`)** so the OS pages weights from storage instead of loading everything eagerly into app heap.
  * Balance **quantization** (e.g., Q4/Q8 reduces RAM at some reasoning cost) by deploying **smaller, task-specific models** instead of trying to shrink a huge general-purpose model.
* **Target Model Categories:**
  * **Document / PDF Analyzers:** Lightweight vision-language adapters (VLMs) or OCR + small text models.
  * **Small Text / Summarization:** ~0.5B–1B instruction-tuned models, optionally fine-tuned on your local document schemas.
  * **Image Generation:** Distilled diffusion architectures optimized for mobile NPU/GPU execution.

---

## 4. How to Start: Building with Codex & AntiGravity (While Learning)

Because you are starting with limited Android and model-architecture experience, **treat Codex and AntiGravity as your pair-programmer and tutor—not a black-box code generator.** Never merge a large PR you cannot explain in 2 sentences.

### 4.1 Rules for Working with Codex & AntiGravity
1. **Work in tiny vertical slices:** Ask for one small file or function at a time (e.g., *"Add a `/health` GET endpoint to our Ktor server that returns battery percentage"*), test it on your phone, then move on.
2. **Force an explanation after every change:** Use this prompt template:
   > *"Explain what you just changed in plain English, list which Android lifecycle rules apply here, and tell me what could break or leak memory."*
3. **Read the existing fork first:** Before adding features, ask AntiGravity/Codex to map the existing repo:
   > *"Trace the path of a user prompt from the UI button click in this repo all the way to the `llama.cpp` native call and back to the UI."*
4. **Use Git aggressively:** Commit every working step (`git commit -m "feat: add /health endpoint"`). When an AI agent breaks the build, revert cleanly instead of spiraling.

### 4.2 What to Learn as You Build (Just-in-Time)

| Build Phase | Android Concept to Learn | Model / AI Concept to Learn |
| :--- | :--- | :--- |
| **Phase 1 (P0)** | Activity vs. Service vs. **Foreground Service**, Kotlin Coroutines, `adb reverse`, Gradle basics | Tokens, Context Window, Inference Queueing, Streaming (SSE) |
| **Phase 2 (P1)** | SQLite / Room, Scoped Storage (`ACTION_OPEN_DOCUMENT_TREE`), File I/O | Text Chunking, **Embeddings**, **Vector Search** vs. BM25 (FTS5), RAG |
| **Phase 3 (P2)** | JSON Serialization, `EncryptedSharedPreferences` / Keystore, Process memory limits | **Model Chaining**, `mmap` memory mapping, Quantization (FP16 vs Q8 vs Q4) |
| **Phase 4 (P3)** | **`WorkManager`**, Battery/Thermal APIs (`PowerManager`) | Specialized models (VLMs for docs, distilled diffusion for images) |

### 4.3 Step-by-Step Starting Roadmap

* **Step 1 — Orient & Run (Days 1–3):**
  * Get your forked Google AI Edge Gallery building and running on your physical phone.
  * Ask Codex/AntiGravity to trace how the app currently loads a model and runs inference.
  * Manually verify `adb reverse` connects your laptop terminal (`curl`) to a dummy endpoint on the phone.
* **Step 2 — Ship the P0 Local API Proxy (Weeks 1–2):**
  * Wrap a minimal HTTP server (Ktor or NanoHTTPD) in an Android Foreground Service.
  * Implement `GET /health` first, then `POST /v1/chat/completions` connected to the existing `llama.cpp` runner with a FIFO queue.
  * Confirm a desktop script can send a prompt over USB and see the response in the phone's shared SQLite chat log.
* **Step 3 — Add P1 Offline RAG / FTS5 (Weeks 3–4):**
  * Add a folder picker using `ACTION_OPEN_DOCUMENT_TREE`.
  * Index `.txt`/`.md` files into SQLite FTS5 first (fast win, teaches you RAG mechanics).
  * Upgrade to embeddings + vector search once FTS5 works reliably.
* **Step 4 — Add P2 Model Chaining & Vault (Weeks 5–6):**
  * Build a simple 2-step pipeline (e.g., *Extract PDF text → Summarize with local LLM*).
  * Add `EncryptedSharedPreferences` for storing any external tokens.
* **Step 5 — Add P2 n8n-Lite & P3 Scheduler (Weeks 7–8+):**
  * Support a minimal 3-node n8n JSON workflow (`Manual Trigger → RAG Query → Local LLM / Notification`).
  * Wrap periodic re-indexing and daily digests in `WorkManager` with charging/battery constraints.
  * Add a lightweight dashboard in the app showing RAM, thermal state, and execution logs (great for demos/presentations).
