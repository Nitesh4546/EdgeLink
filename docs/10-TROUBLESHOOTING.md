# 10 — Troubleshooting

## 1. Android Device Not Detected by ADB / `ADB Not Installed`
- **Symptoms:** Desktop shows `ADB Not Installed` or `Waiting for USB`.
- **Likely Cause:** `adb` is missing from `PATH`, USB cable is power-only, or USB debugging is off.
- **Diagnose:** Run `adb version` and `adb -d devices -l`.
- **Resolution:** Install `android-tools`, use a USB data cable, enable **USB debugging** in Android Developer Options, and accept the RSA debugging prompt on the phone.

## 2. USB Connected, Pairing Does Not Complete / Code Changes
- **Symptoms:** Phone shows `Pairing Request • Code <6-digit>`, Desktop stays on `Waiting for Handshake`.
- **Likely Cause:** `adb -d reverse tcp:9000 tcp:9000` is missing, or `com.google.aiedge.gallery` is installed instead of `com.edgelink.app`.
- **Diagnose:** Run `adb -d reverse --list` and `adb -d forward --list`. Check Desktop Connection screen for `"Install the new EdgeLink app on the phone"`.
- **Resolution:** Click **Refresh ADB** on Desktop Connection or tap **Re-pair** on the phone. Note that the 6-digit pairing code rotates on each new USB connection/re-pair cycle.

## 3. Desktop Cannot Connect / `401 Unauthorized` / Server Stopped
- **Symptoms:** Desktop switches to `"Waiting for Handshake"` or returns `401`.
- **Likely Cause:** `ServerService` stopped on the phone, or the in-memory session token was cleared on disconnect/restart.
- **Diagnose:** Check `adb -d shell dumpsys activity services com.edgelink.app`.
- **Resolution:** Start `ServerService` (see [04 — Android Setup](04-ANDROID-SETUP.md)) and wait up to 5–10 seconds for the Desktop health probe to re-pair automatically.

## 4. Model Download Fails (`No internet connection on your mobile` / `401` / `403`)
- **Symptoms:** Download fails immediately or stalls.
- **Likely Cause:**
  - Phone has no Wi-Fi/mobile data (downloads run on the phone, not the laptop).
  - Gated model (e.g., Gemma) lacks a valid `hf_...` token (`NEEDS_SIGN_IN`) or license acceptance (`NEEDS_LICENSE_ACCEPTANCE`).
- **Diagnose:** Check phone connectivity and Desktop Models error banner.
- **Resolution:** Connect the phone to Wi-Fi/mobile data, save a valid read-access Hugging Face token, and accept the model's license terms on Hugging Face.

## 5. Model Load Fails (`507 insufficient_ram` / `503 thermal_throttling` / Init Failure)
- **Symptoms:** Loading fails with `507`, `503`, or native runtime error.
- **Likely Cause:** Phone free RAM (`MemAvailable - 400 MB`) is below the model estimate, or `thermalStatus >= CRITICAL`.
- **Diagnose:** Check Desktop Connection telemetry (`RAM`, `Thermal`).
- **Resolution:** Close background apps on the phone, choose a smaller model (`Gemma3-1B-IT`), reduce `maxTokens`, let the phone cool down, or click **Load anyway** (`force: true`) if only RAM preflight blocked it.

## 6. Inference Errors, SSE Interruption, or Stop Not Responding
- **Symptoms:** Reply stops mid-stream, `prompt_too_long`, or next turn fails.
- **Likely Cause:** USB cable disconnected mid-reply, prompt exceeded `maxTokens`, or native engine is still unwinding after cancel.
- **Diagnose:** Check `adb -d logcat -d | tail -n 100` for `AGServerRuntime` / `AGEmbeddedHttpServer`.
- **Resolution:** Wait up to 3 seconds for the inference lock to release after Stop; for `prompt_too_long`, shorten the prompt or increase `maxTokens`. Native `Conversation` automatically re-seeds from persisted history on the next turn.

## 7. Notification Permission, Doze Throttling, or Boot Auto-Start Issues
- **Symptoms:** No pairing code notification on Android 13+, inference stalls when screen turns off, or `ServerService` doesn't start after reboot.
- **Likely Cause:** `POST_NOTIFICATIONS` denied, Android Doze throttling background CPU, or **Auto start on boot** disabled / restricted by OEM battery settings.
- **Diagnose:** Check Android Settings > **Battery optimization** and **Auto start on boot**.
- Grant notification permission to see the pairing code. On Android 12–14, enable **Auto start on boot** if you want the server to start after reboot. On Android 15 and later, open EdgeLink and tap **Start Desktop Connection** after reboot or a background service timeout. [Android foreground-service timeouts](https://developer.android.com/develop/background-work/services/fgs/timeout)
- For Doze throttling, check the device's battery optimization settings or use the command below.
  ```bash
  adb -d shell dumpsys deviceidle whitelist +com.edgelink.app
  ```

## 8. Desktop Build Failures (`cargo test` lock / missing deps)
- **Symptoms:** `Blocking waiting for file lock on build directory` or linker errors.
- **Likely Cause:** Another `cargo` / `npm run tauri dev` process is running, or Linux Tauri system libraries are missing.
- **Resolution:** Close running `tauri dev` instances before `cargo test`, and install Tauri v2 system packages listed in [05 — Desktop Setup](05-DESKTOP-SETUP.md).
