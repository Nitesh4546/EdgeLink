# 09 — Security & Privacy

## Network & Transport Boundary
- **Loopback-only binding:** `EmbeddedHttpServer` binds strictly to `127.0.0.1:8080`. It does not bind to `0.0.0.0` or Wi-Fi/cellular interfaces, making it unreachable over LAN or the internet.
- **USB ADB transport:** Traffic between laptop and phone traverses `adb -d reverse tcp:9000 tcp:9000` and `adb -d forward tcp:8080 tcp:8080`.

## Pairing & Session Token Lifecycle
- **Interactive 6-digit pairing:** `UsbHandshakeManager` sends a `ConnectionRequest` with a randomly generated 6-digit code displayed in the phone notification and Desktop approval dialog.
- **In-memory bearer token:** Upon approval, Desktop supplies a random session token stored **only in memory** on the phone (never written to disk).
- **Immediate invalidation:** The session token is discarded on USB disconnect (`USB_STATE`), `Deny`, `Forget`, or `ServerService` stop.
- **Trusted devices:** Checking **Always allow** saves the desktop identifier in `trusted_devices.json` inside the desktop app's config directory.

## Endpoint Authentication & Exceptions
- All `/api/*` and `/v1/*` routes require `Authorization: Bearer <session_token>` and return `401 Unauthorized` if missing or invalid.
- **Exception:** `POST /api/pair/reconnect` accepts unauthenticated calls **only when no session is active** (unpaired/waiting) so Desktop's **Refresh ADB** can trigger a handshake. When a session is active, `/api/pair/reconnect` requires the valid bearer token (`401` otherwise) and is rate-limited (`1` request per `2` seconds).

## Android Service Hardening
- `ServerService` in `AndroidManifest.xml` uses `android:exported="true"` **guarded by** `android:permission="android.permission.DUMP"`. Normal third-party Android apps cannot hold `DUMP`, blocking them from starting/binding the service, while `adb shell` (which holds `DUMP`) and EdgeLink itself can start it.
- `ServerService` ignores unknown `Intent` actions (`isAllowedServerServiceAction`).

## Request Limits, URL Restrictions & Token Storage
- **Streaming byte caps:** `EmbeddedHttpServer` reads request bodies with a hard byte cap (`256 KB` for chat/chats, `4 KB` for `/api/hf-token`) even on chunked transfers lacking `Content-Length`, returning `413` before buffering large payloads.
- **Field caps:** `title <= 200` chars, `systemPrompt <= 16 KB`, `content <= 64 KB`, `messages <= 200` per request.
- **External URLs:** Desktop's `open_external_url` rejects non-`http://`/`https://` schemes and URLs containing whitespace or control characters.
- **Telemetry removed:** Firebase Analytics, FCM, and Play Services OSS Licenses are removed; `Analytics.kt` is a no-op stub.

## Known Security Limitations
- **Plaintext loopback HTTP:** Traffic inside the local ADB tunnel (`127.0.0.1:8080` and `:9000`) uses unencrypted HTTP/TCP rather than TLS, relying on USB physical access and loopback isolation.
- **Local process access:** Any untrusted process running on the **same** rooted/compromised phone or logged-in desktop user session that can inspect local loopback sockets or `trusted_devices.json` is outside the v1 threat model.
- **Hugging Face token persistence:** Saved `hf_...` tokens are stored in app-private DataStore on the phone so gated downloads persist across restarts.
