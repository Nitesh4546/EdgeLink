# 04 — Android Setup (`com.edgelink.app`)

The stable release uses version name **1.0.0** and version code **55**, advancing the previous code 54. Upgrades also require the same signing identity.

## Required Environment
- **Android SDK:** Install platform `android-37.0`, Build Tools 36.0.0, and Platform Tools for ADB. The app supports Android 12 and later. AGP 9.0.1 warns that its tested SDK range ends at 36.1.
- **Gradle / AGP:** Use the Gradle 9.2.1 wrapper. The project uses AGP 9.0.1 and Kotlin 2.2.21. The first build of each variant needs access to Google Maven and Maven Central.
- **JDK:** Use JDK 21 for `JAVA_HOME` and Android Studio's Gradle JDK. LiteRT-LM 0.18.1 contains Java 21 bytecode needed by the JVM replay tests.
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
The APK is `app/build/outputs/apk/debug/app-debug.apk` relative to `Android/src/`.

## Installation via ADB
From `Android/src/`:

```bash
adb -d install -r app/build/outputs/apk/debug/app-debug.apk
```
*(Because `applicationId` is `com.edgelink.app`, it installs alongside any legacy `com.google.aiedge.gallery` package without overwriting existing data.)*

## Release APK & Signing

Inject these four environment variables using your local secret manager or CI secret store.

- `EDGELINK_ANDROID_KEYSTORE` — absolute path to the private keystore
- `EDGELINK_ANDROID_STORE_PASSWORD` — keystore password
- `EDGELINK_ANDROID_KEY_ALIAS` — release key alias
- `EDGELINK_ANDROID_KEY_PASSWORD` — key password

From `Android/src/`, build and verify the signed APK using the Android SDK `apksigner` tool on `PATH`.

```bash
./gradlew :app:assembleRelease
apksigner verify --print-certs app/build/outputs/apk/release/app-release.apk
```

Compare the printed SHA-256 certificate fingerprint with the approved release signer. With all four variables absent, Gradle produces `app-release-unsigned.apk` for build validation. Partial configuration fails the build. Keep the keystore and passwords outside version control. Android updates require the same signing identity. For a first release install, use a test device without the debug build. [Android app signing](https://developer.android.com/studio/publish/app-signing)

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
