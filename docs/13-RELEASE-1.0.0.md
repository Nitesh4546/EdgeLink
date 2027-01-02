# EdgeLink v1.0.0

EdgeLink’s first stable release runs local AI models on an Android phone and connects a Linux desktop client over USB ADB.

## Existing capabilities

- Pair over USB with a six-digit confirmation code, optional trusted-device approval, and in-memory bearer sessions.
- Download and manage catalog models on the phone, including Hugging Face token support for gated repositories.
- Use AI Chat and Prompt Lab with streamed responses, cancellation, saved conversation history, search, rename, and pin controls.
- Browse cached desktop history offline and replay queued rename and pin edits on reconnect.
- Call the native HTTP/SSE API or the text chat subset of the OpenAI-compatible API through the local ADB tunnel.

Model files are downloaded separately and remain subject to their publishers’ licenses. The headless runtime uses CPU and accepts text.

## Stabilization fixes

- Validate a replacement model’s task, download state, and file before unloading the active model. Protect both models while a switch is in progress.
- Search the complete Android chat history instead of only the recent 20 conversations.
- Fetch every desktop history page before reconciling deletions. Preserve the cache if synchronization is interrupted.
- Persist offline rename and pin edits across desktop restarts and retain pending changes when synchronization fails.
- Use manual foreground-service startup after reboot on Android 15 and later, handle service timeout, and clean up resources on shutdown.
- Isolate stale USB sessions and late stream events, preserve interrupted turns, and recover after reconnect.
- Run Android JVM tests on JDK 21 to support LiteRT-LM’s Java 21 classes.

## Recorded performance improvements

The stabilization build reduced the eager desktop JavaScript entry chunk from 834.99 kB to 237.43 kB, or 269.48 kB to 73.84 kB gzip, by deferring chat assets. The separate Chat chunk was 597.02 kB, or 197.71 kB gzip. These are recorded issue 7 build outputs.

A focused React regression test observed one render commit for a buffered batch of 40 stream tokens. Redundant status polling and unchanged state updates were removed. Startup latency, memory use, and inference throughput have no recorded before-and-after comparison.

## Validation

The release candidate passed 38 Android JVM tests, 20 Rust tests, and 30 frontend tests. TypeScript validation and the frontend production build passed. The production APK’s signer and alignment, Linux package metadata and extraction, and SHA256 checksums were verified.

## Platforms and installation

- Android 12 or later, with ARM64 recommended for on-device inference. Version name is 1.0.0 and version code is 55, advancing the previous code 54. Installation over an existing app also requires the same signing identity.
- Linux x86-64, supplied as an AppImage and Debian package. USB operation requires ADB on PATH. The current build host produces an executable requiring glibc 2.39 or newer.
- Windows, macOS, and other desktop architectures have no verified release packages.

The first production APK uses a dedicated production signing identity. A debug-signed development install requires a fresh installation path before using that identity.

Download the APK for the phone and the appropriate Linux package for the laptop. Verify downloaded assets with the supplied checksum file.

```bash
sha256sum -c SHA256SUMS
```

Run the command in a directory containing all three release assets and the checksum file.

## Known limitations

- The API and pairing listener bind to loopback and use USB ADB. LAN hosting is outside the current release.
- Android 15+ dataSync services share six hours of background runtime in a 24-hour period. Open EdgeLink and tap Start Desktop Connection after reboot or timeout. [Android foreground-service timeouts](https://developer.android.com/develop/background-work/services/fgs/timeout)
- Only one headless model is loaded at a time. A memory preflight or native initialization failure after unload can leave no model loaded.
- A same-field phone edit between the desktop’s comparison and PATCH request can still be overwritten. Conditional PATCH is unavailable.
- RAM preflight estimates do not guarantee that a model will fit. Forced loads can still encounter Android memory termination.
- The OpenAI-compatible surface supports text chat, with estimated token counts. It requires an active pairing bearer token and an already loaded model.
- The maintainer reported passing physical stabilization tests. That report does not establish compatibility across all phones, Android versions, or Linux distributions.

For setup, signing, and the hardware checklist, see the repository documentation and wiki.
