# First stable release stabilization checklist

Work on one issue at a time. Run the relevant regression tests and get approval before moving on. Keep the feature set, UI design, and API contracts fixed. Measure before and after any performance optimization.

1. [x] Failed model switches. Validate the replacement before unloading the active model. Approved in `1b4e4fe`.
2. [x] Android history search. Make conversations older than the recent list visible and searchable in the existing screen. Four targeted Android JVM tests passed.
3. [x] Desktop chat pagination. Reconcile deletions only after a complete history sync. Approved in `3824bdd`.
4. [x] Offline chat edits. Preserve rename and pin changes through reconnect. Eighteen Rust library tests passed.
5. [x] Android server lifecycle. Use manual startup after reboot on Android 15 and later and stop cleanly on timeout. Twelve targeted Android JVM tests passed.
6. [x] USB recovery. Added automated disconnect and stream recovery coverage in `55616fc`. The maintainer reported that physical stabilization checks passed.
7. [x] Desktop performance. Deferred chat assets and removed redundant updates in `5fdfc83`. Hardware-dependent profiling is deferred.
8. [x] v1.0.0 release validation. Built and verified the production-signed APK, Linux AppImage, and Debian package. Publication requires maintainer approval.

## Chat replay validation

- `startStatelessOpenAiChatReplaysSuppliedPairsWithoutPersisting` and `startChatTurnRecoversNativeConversationAfterFirstOrSubsequentError` both passed with JDK 21. JDK 17 could not load the LiteRT-LM message class, which is compiled for Java 21.

## Automated release checks

- Android JVM 38/38, Rust 20/20, and frontend 30/30 passed. The Android debug and unsigned release APKs and both Linux x86-64 packages built. The Linux executable from this host requires glibc 2.39 or newer.
- A release APK signed with a disposable key passed `apksigner` verification against the expected certificate. Gradle rejected partial signing settings. Those earlier artifacts used development versions. The maintainer subsequently reported that the physical stabilization checks passed. See the v1.0.0 release notes for the production release candidate.

- v1.0.0 passed 38 Android JVM, 20 Rust, and 30 frontend tests. Its production APK signer and alignment, Linux package metadata and extraction, and release SHA256 checksums were verified. The signing identity is stored outside Git.

## Model initialization risk from issue 1

- A native initialization failure after the active model has been unloaded can still leave the server without a loaded model. The change protects against replacements that fail download or file checks before unload. The later physical stabilization results were reported by the maintainer.

## Remaining synchronization race from issue 4

- The desktop compares each pending field with the phone's fetched value before replaying the edit. The existing PATCH endpoint does not support a conditional update, so a same-field phone edit made between the comparison and PATCH can still be overwritten. Changes already visible during the comparison are left intact and the desktop edit stays pending.

## Android lifecycle limits and physical verification

- On Android 15 and later, `dataSync` foreground services share a six-hour background allowance in a rolling 24-hour window. After timeout, open EdgeLink and use **Start Desktop Connection**. [Android foreground-service timeouts](https://developer.android.com/develop/background-work/services/fgs/timeout)

## Hardware release checks

The maintainer reported passing the stabilization checks below. The new production-signed v1.0.0 artifacts still need final release approval.

- [ ] Verify the production APK's signer and test a fresh install and a same-signer upgrade on an ARM64 phone. Install and launch both Linux packages on their target systems.
- [ ] Verify USB debugging authorization and first-time pairing. Unplug during generation, reconnect the same phone, and confirm a new turn streams and the interrupted turn is retained once.
- [ ] Replay saved chat history and supplied stateless history with a real model. Try a failed model switch and confirm the app can load a working model afterward.
- [ ] Search for older phone conversations, sync 250+ conversations, and check that phone deletions propagate after a complete sync. Rename and pin offline, restart desktop, and verify replay on reconnect.
- [ ] Verify reboot auto-start on Android 12–14 and manual start on Android 15 or later. Exercise an OS-triggered foreground-service timeout on a test phone and confirm the notification, wake lock, and server resources are released. Restart the service and run inference again.
