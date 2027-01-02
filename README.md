# EdgeLink

Version **1.0.0**. See [release notes](docs/13-RELEASE-1.0.0.md).

Run AI models on a spare phone, controlled from your laptop.

EdgeLink pairs an on-device Android inference server (`com.edgelink.app`) with a lightweight Tauri desktop client (`com.edgelink.desktop`) over USB ADB. Models run locally on your Android device via LiteRT-LM and MediaPipe, with zero cloud telemetry or external analytics.

## Architecture

- **Android Server App (`Android/src`)**: Hosts the local HTTP/SSE API (`127.0.0.1:8080`) and USB pairing handshake (`127.0.0.1:9000`) inside a foreground service (`com.google.ai.edge.gallery.server.ServerService`).
- **Desktop Client (`desktop/`)**: Tauri + React + TypeScript application that manages ADB USB tunnels, device pairing, model downloads/loading, and multi-turn streaming chat with local history sync.

## Building & Running

### Android (`com.edgelink.app`)

Use JDK 21. See [Android setup](docs/04-ANDROID-SETUP.md) for SDK requirements and release signing.

```bash
cd Android/src
./gradlew testDebugUnitTest assembleDebug
adb -d install app/build/outputs/apk/debug/app-debug.apk
```

To start the headless inference server, open EdgeLink and tap **Start Desktop Connection**. The ADB command below also works when Android allows the foreground-service start.

```bash
adb -d shell am start-foreground-service -n com.edgelink.app/com.google.ai.edge.gallery.server.ServerService -a com.google.ai.edge.gallery.action.START_DESKTOP_SERVER
```

Optional Doze exemption for unattended USB/battery operation:

```bash
adb -d shell dumpsys deviceidle whitelist +com.edgelink.app
```

### Desktop (`com.edgelink.desktop`)

See [desktop/README.md](desktop/README.md) for full desktop setup, testing, and build instructions.

## Credits and License

EdgeLink is licensed under the [Apache License, Version 2.0](LICENSE) (see also [NOTICE](NOTICE) and [licenses/THIRD_PARTY_LICENSES.md](licenses/THIRD_PARTY_LICENSES.md)).

Based on **Google AI Edge Gallery** (Copyright 2025 Google LLC, Apache License 2.0). EdgeLink is an independent project and is not affiliated with or endorsed by Google.

Model files downloaded or imported by users are licensed separately by their respective publishers (for example, Gemma models are subject to the Gemma Terms of Use).
