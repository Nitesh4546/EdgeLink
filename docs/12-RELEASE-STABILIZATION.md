# First stable release stabilization checklist

Work on one issue at a time. Run the relevant regression tests and get approval before moving on. Keep the feature set, UI design, and API contracts fixed. Measure before and after any performance optimization.

1. [x] Failed model switches. Validate the replacement before unloading the active model. Approved in `1b4e4fe`.
2. [x] Android history search. Make conversations older than the recent list visible and searchable in the existing screen. Four targeted Android JVM tests passed.
3. [x] Desktop chat pagination. Reconcile deletions only after a complete history sync. Approved in `3824bdd`.
4. [x] Offline chat edits. Preserve rename and pin changes through reconnect. Eighteen Rust library tests passed.
5. [ ] Android server lifecycle. Verify supported startup and shutdown behavior on newer Android versions.
6. [ ] USB recovery. Verify disconnect, reconnect, and stream recovery.
7. [ ] Performance profiling and optimization. Measure startup, rendering, request volume, inference, and memory before fixing confirmed bottlenecks.
8. [ ] Build and packaging validation. Verify release artifacts, signing, and installation.

## Known failures and risk from issue 1

- `startStatelessOpenAiChatReplaysSuppliedPairsWithoutPersisting` fails because the stream does not emit a completion event.
- `startChatTurnRecoversNativeConversationAfterFirstOrSubsequentError` fails because replay supplies zero messages where two are expected.
- Both failures reproduced on the pre-change sources. The updated Android coordinator suite passed 13 of 15 tests, including the new model-switch regressions.
- A native initialization failure after the active model has been unloaded can still leave the server without a loaded model. The change protects against replacements that fail download or file checks before unload. Physical hardware was not tested for issue 1.

## Remaining synchronization race from issue 4

- The desktop compares each pending field with the phone's fetched value before replaying the edit. The existing PATCH endpoint does not support a conditional update, so a same-field phone edit made between the comparison and PATCH can still be overwritten. Changes already visible during the comparison are left intact and the desktop edit stays pending.
