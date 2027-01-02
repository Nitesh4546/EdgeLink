# 05 — Desktop Setup (`com.edgelink.desktop`)

The stable desktop release is **1.0.0** for Linux x86-64.

## Prerequisites
- **Node.js** 22.22.2+ within 22.x, 24.15.0+ within 24.x, or 26+, with `npm`
- **Rust** 1.92+ (`rustc`, `cargo`) on Linux for the locked dependency set
- **Linux build packages** A C/C++ toolchain, `pkg-config`, WebKitGTK 4.1, GTK3, OpenSSL and `libayatana-appindicator` development libraries, `librsvg`, and `patchelf`. Use the distro-specific package list. [Tauri v2 prerequisites](https://v2.tauri.app/start/prerequisites/)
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
npm ci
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
cargo check --locked
cargo test --locked
```
*(Note: if `npm run tauri dev` is currently running, stop it before running `cargo test` so Cargo's build directory lock is free.)*

## Production Build
```bash
cd desktop
npm ci
npm run tauri build -- --bundles deb appimage -- --locked
```
The `edgelink` binary lands in `desktop/src-tauri/target/release/`. The Linux packages land in `bundle/deb/` and `bundle/appimage/` under that directory. Build on the oldest Linux distribution you intend to support so the binary's glibc requirement matches that base. [Tauri AppImage guidance](https://v2.tauri.app/distribute/appimage/)

AppImage packaging downloads its tools and runtime if they are missing. On a builder without FUSE, set `APPIMAGE_EXTRACT_AND_RUN=1`. For an offline bundle with the tools already cached, set `LDAI_RUNTIME_FILE` to an approved local Type 2 runtime for the target architecture.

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
