# 04 — Android Setup (`com.edgelink.app`)

## Required Environment
- **Android SDK:** `compileSdk = 37`, `targetSdk = 37`, `minSdk = 31` (Android 12+)
- **Gradle / AGP:** Android Gradle Plugin `9.0.1`, Kotlin `2.2.21`
- **JDK:** JDK 17 or newer
- **Device:** Physical Android device with USB debugging enabled (ARM64 recommended for LiteRT-LM)

## Project Structure
```text
Android/src/
├── build.gradle.kts
├── settings.gradle.kts          # rootProject.name = "EdgeLink"
├── gradle/libs.versions.toml    # AGP 9.0.1, Kotlin 2.2.21, Ktor 3.4.3, LiteRT-LM 0.18.1
└── app/
    ├── build.gradle.kts         # applicationId = "com.edgelink.app"
    └── src/
        ├── main/
        │   ├── AndroidManifest.xml
        │   ├── assets/          # model_allowlist_bundled.json, NOTICE, licenses/oss_licenses.txt
        │   ├── java/com/google/ai/edge/gallery/
        │   │   ├── server/      # ServerService, EmbeddedHttpServer, UsbHandshakeManager, etc.
        │   │   └── ui/          # Compose UI, SettingsDialog, ServerChatsScreen
        │   └── res/             # Teal M3 themes, Nunito fonts, EdgeLink adaptive/splash icons
        └── test/                # JUnit unit tests
```

## SDK Configuration (`local.properties`)
`Android/src/local.properties` is excluded from Git. Create it or export `ANDROID_HOME` before running Gradle:
```properties
sdk.dir=/path/to/your/Android/Sdk
```

## Build & Unit Test Commands
Run from `Android/src/`:
```bash
cd Android/src

# Run unit tests
./gradlew testDebugUnitTest

# Build debug APK (add --offline once dependencies are cached)
./gradlew assembleDebug
```
**APK Output Location:**  
`Android/src/app/build/outputs/apk/debug/app-debug.apk`

## Installation via ADB
```bash
adb -d install -r Android/src/app/build/outputs/apk/debug/app-debug.apk
```
*(Because `applicationId` is `com.edgelink.app`, it installs alongside any legacy `com.google.aiedge.gallery` package without overwriting existing data.)*

## Permissions & Device Setup
Declared in `Android/src/app/src/main/AndroidManifest.xml`:
- `INTERNET`, `ACCESS_NETWORK_STATE` (phone-side Hugging Face downloads)
- `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_DATA_SYNC`, `WAKE_LOCK` (`ServerService`)
- `POST_NOTIFICATIONS` (pairing code & server status notification on Android 13+)
- `RECEIVE_BOOT_COMPLETED` (`BootReceiver` auto-start)
- `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` (Doze exemption prompt)
- Optional task permissions: `CAMERA`, `RECORD_AUDIO`, `READ_CALENDAR`, media storage permissions

## Starting & Stopping `ServerService`
Open EdgeLink and tap **Start Desktop Connection**. On Android 15 and later, use this after reboot or after the server reaches Android's background time limit. The `dataSync` limit is shared with the app's other foreground services of that type. [Android foreground-service types](https://developer.android.com/develop/background-work/services/fgs/service-types#data-sync) · [Android foreground-service timeouts](https://developer.android.com/develop/background-work/services/fgs/timeout)

The following ADB command requires `DUMP` permission and is subject to Android's foreground-service start rules.
```bash
adb -d shell am start-foreground-service \
  -n com.edgelink.app/com.google.ai.edge.gallery.server.ServerService \
  -a com.google.ai.edge.gallery.action.START_DESKTOP_SERVER
```
Stop via the on-screen button in EdgeLink or:
```bash
adb -d shell am stopservice \
  -n com.edgelink.app/com.google.ai.edge.gallery.server.ServerService
```
For unattended/screen-off operation, exempt the app from Android Doze:
```bash
adb -d shell dumpsys deviceidle whitelist +com.edgelink.app
```

## Known Device Limitations
- **Doze / OEM battery killers:** Aggressive OEM power managers may throttle background inference unless battery optimization is disabled.
- **Memory ceiling:** Devices with 4 GB RAM (e.g., Galaxy A22 / SM-A226B) are capped at `maxTokensMax = 2048` and work best with 1B–1.5B quantized models (`Gemma3-1B-IT`, `Qwen2.5-1.5B-Instruct`).
