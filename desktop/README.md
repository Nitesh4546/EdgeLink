# EdgeLink Desktop

Version **1.0.0**. See [release notes](../docs/13-RELEASE-1.0.0.md).

Desktop client for **EdgeLink**, built with Tauri (Rust) and React + TypeScript. Connects over USB ADB to the EdgeLink Android app (`com.edgelink.app`) running on your phone.

## Prerequisites

- Node.js 22.22.2+ within 22.x, 24.15.0+ within 24.x, or 26+, with npm
- Rust 1.92+ (`cargo`, `rustc`) on Linux
- [Tauri v2 Linux build prerequisites](https://v2.tauri.app/start/prerequisites/)
- `adb` (`android-tools`) installed and available on `PATH`

## Development & Tests

```bash
cd desktop
npm ci
npm test
npm run build
```

Run Rust unit tests:

```bash
cd desktop/src-tauri
cargo test --locked
```

Run the Tauri desktop app in development mode:

```bash
cd desktop
npm run tauri dev
```

See the [desktop setup guide](../docs/05-DESKTOP-SETUP.md) for Linux release packaging.

## ADB Tunnels & Phone Commands

The desktop client automatically manages:

- `adb -d reverse tcp:9000 tcp:9000` (pairing handshake)
- `adb -d forward tcp:8080 tcp:8080` (HTTP + SSE API)

To exempt the Android server from Android Doze throttling:

```bash
adb -d shell dumpsys deviceidle whitelist +com.edgelink.app
```

## Credits and License

Licensed under the Apache License, Version 2.0 (see `../LICENSE` and `../NOTICE`).

Based on Google AI Edge Gallery (Copyright 2025 Google LLC, Apache License 2.0). EdgeLink is an independent project and is not affiliated with or endorsed by Google.
