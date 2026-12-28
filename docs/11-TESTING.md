# 11 — Testing & Verification Evidence

## Automated Test Suites

### 1. Android Unit Tests & APK Build
```bash
cd Android/src
./gradlew testDebugUnitTest assembleDebug --offline
```
- **Verified result:** `BUILD SUCCESSFUL in 4m 44s` (including `ServerServiceSecurityTest`, `ModelAllowlistFallbackTest`, `ServerChatHistoryStore` tests, and `LlmChatViewModel` unified chat persistence).
- **Artifact check (`aapt dump badging`):** Confirmed `package: name='com.edgelink.app'`, `versionCode='54'`, `versionName='1.0.25'`, and `application-label:'EdgeLink'`.

### 2. Desktop Frontend Unit Tests & Build
```bash
cd desktop
npm test
npm run build
```
- **Verified result:** `7` test files, `27` tests passed (`markdown.test.ts`, `MessageActions.test.tsx`, `GeneratingDots.test.tsx`, `SplashOverlay.test.tsx`, `chatStore.test.ts`, `chatScrollMemory.test.ts`, `chatHistoryGrouping.test.ts`); `tsc --noEmit && vite build` succeeded.

### 3. Desktop Rust Unit Tests
```bash
cd desktop/src-tauri
cargo test
```
- **Verified result (`edgelink_desktop_lib`):** `14 passed; 0 failed` (`adb`, `api_client`, `chat`, `handshake`, `sse`, `trust_store`, `chat_history`).

## Physical Hardware Verification
- **Device tested:** Samsung Galaxy A22 5G (`SM-A226B`, Android 13, 4 GB RAM).
- **Verified on hardware:**
  - Side-by-side APK installation (`adb -d install -r`) alongside legacy `com.google.aiedge.gallery` (`Success`).
  - USB ADB tunnel setup (`reverse tcp:9000`, `forward tcp:8080`), 6-digit pairing handshake, and bearer-token authentication (`401` without/wrong token, `200` with token).
  - `/api/status`, `/api/tasks`, `/api/models`, `/api/hf-token`, `/api/models/{name}/load` & `/unload` (including `507` RAM pre-check and `force: true`), `/api/chat` SSE streaming, `/api/chat/stop`, `/v1/chat/completions`, and `/api/chats` CRUD.
  - On-device inference with `Gemma3-1B-IT` and `Qwen2.5-1.5B-Instruct`.
  - EdgeLink Android onboarding screen and Teal Material 3 theme launch on `com.edgelink.app`.

## Known Untested / Manual Scenarios
- **Physical reboot auto-start (`BOOT_COMPLETED`):** `BootReceiver` logic and preference wiring are implemented and checked, but an actual full device reboot test requires user confirmation.
- **Physical USB cable unplug/replug mid-stream:** Covered by simulated ADB reconnects and unit tests; physical cable pull during active generation should be verified manually if needed.
- **Non-Linux Desktop OS targets:** `notify-send` background notifications and `.deb`/AppImage packaging were tested on Linux only; macOS/Windows targets are unverified.
- **Full interactive E2E continuation after the unified mobile/desktop chat update:** Unit tests and compilation passed; interactive mobile ↔ desktop round-trip after the final commit should be exercised manually on the device.
