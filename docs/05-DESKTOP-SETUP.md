# 05 — Desktop Setup (`com.edgelink.desktop`)

## Prerequisites
- **Node.js** 20+ and `npm`
- **Rust toolchain** (`rustc`, `cargo`, Edition 2021)
- **Tauri v2 Linux system libraries** (e.g., `webkit2gtk-4.1`, `gtk3`, `openssl`, `libayatana-appindicator`, `librsvg`, `patchelf`)
- **ADB (`android-tools`)** available on `PATH` (for example on Arch Linux: `sudo pacman -S android-tools`)

## Project Structure
```text
desktop/
├── package.json                 # edgelink-desktop, Vite 6, React 18, Vitest 5
├── index.html                   # Window title: EdgeLink
├── src/
│   ├── App.tsx                  # Shell, navigation rail, splash, event listeners
│   ├── store/chatStore.ts       # Chat state, SSE buffering, offline cache merge
│   ├── screens/                 # ConnectionScreen, HomeScreen, ModelsScreen, ChatScreen, AboutScreen
│   ├── components/              # Icons, SplashOverlay, GeneratingDots, MessageActions, MarkdownContent
│   ├── data/galleryCatalog.ts   # v1 task & model preview catalog
│   └── styles/                  # tokens.css (Teal M3 + Nunito), styles.css, markdown.css, animations.css
└── src-tauri/
    ├── Cargo.toml               # edgelink-desktop / edgelink_desktop_lib
    ├── tauri.conf.json          # productName: "EdgeLink", identifier: "com.edgelink.desktop"
    ├── icons/                   # EdgeLink SVG, PNG, ICO, ICNS assets
    └── src/
        ├── lib.rs               # Tauri commands, legacy migration, notify-send alerts
        ├── adb.rs               # ADB device watcher & tunnel setup (ANDROID_APP_ID = com.edgelink.app)
        ├── handshake.rs         # TCP listener on 127.0.0.1:9000 & pairing state
        ├── api_client.rs        # HTTP client for 127.0.0.1:8080 & 5s health probe
        ├── chat.rs & sse.rs     # Streaming SSE parsers
        ├── chat_history.rs      # Local JSON cache & sync merge
        └── trust_store.rs       # Trusted device persistence
```

## Development & Running
```bash
cd desktop
npm install
npm run tauri dev
```
This launches the Vite dev server (`http://localhost:1420`) and opens the Tauri desktop window.

## Frontend Tests & Build
```bash
cd desktop
npm test          # Vitest unit tests
npm run build     # TypeScript check (tsc --noEmit) + Vite production bundle
```

## Rust Checks & Tests
```bash
cd desktop/src-tauri
cargo check
cargo test
```
*(Note: if `npm run tauri dev` is currently running, stop it before running `cargo test` so Cargo's build directory lock is free.)*

## Production Build
```bash
cd desktop
npm run tauri build
```
Outputs the `edgelink` binary and Linux `.deb` / `.AppImage` bundles under `desktop/src-tauri/target/release/bundle/`.

## USB ADB Tunnels
The Rust `adb.rs` watcher automatically runs:
- `adb -d reverse tcp:9000 tcp:9000` (allows the phone's `UsbHandshakeManager` to reach Desktop's TCP listener)
- `adb -d forward tcp:8080 tcp:8080` (allows Desktop's `reqwest` client to reach the phone's Ktor CIO server)

You can inspect active tunnels manually with:
```bash
adb -d reverse --list
adb -d forward --list
```

## Troubleshooting Build Prerequisites
- **Missing `adb`:** Desktop displays `ADB Not Installed`; install `android-tools` and ensure `adb version` succeeds on `PATH`.
- **Cargo lock contention:** Close any active `tauri dev` session before running `cargo test` or `cargo build`.
- **Legacy config migration:** On first launch of `com.edgelink.desktop`, `lib.rs` automatically copies `trusted_devices.json` and `chat_history_cache.json` from any existing `com.google.aiedge.gallery.desktop` directory.
