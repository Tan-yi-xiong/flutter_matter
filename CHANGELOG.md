## 0.0.15

### Interaction Model
- Added optional `suppressResponse` to `ChipDeviceController.invoke` on Android and iOS. It defaults to `false` and cannot be combined with a positive `timedRequestTimeoutMs`. A suppressed successful send reports `InvokeCallback.onDone` only; completion means the local request path completed, not that the peer received or executed the command.
- Added idempotent terminal callback handling for suppressed invokes so Android and iOS deliver one `onDone` per request; local failures report `onError` followed by `onDone`.
- Added Android `flutter_matter_android_prefixed:1.0.7` and iOS ZGMatter patch `009-suppress-response.patch` support, with regression coverage for callback lifecycle and platform dispatch.

### Device Validation
- Extended the `onoff_invoke` device test to exercise a suppressed Toggle and verify the resulting device state through a read. The formal report contract remains schema v5 with seven fixed test IDs.

## 0.0.14

### iOS Packaging
- Rebuilt the vendored `ZGMatter.framework` to remove the `ZGMatter.tbd` TAPI stub that caused App Store validation failure `ITMS-90565`.
- Renamed the Darwin BLE helper `MTRBleConnection` to `ZGMTRBleConnection`.
- Added the standalone iOS bundle audit tool, updated the reproducible framework build pipeline, and added an artifact regression test.

### Compatibility
- No public Dart API, MethodChannel, JSON envelope, or callback contract changes.

## 0.0.13

### Android
- Reworked invoke, read, write, and subscribe interaction callbacks to use lease-managed JNI callback handles. Synchronous pre-dispatch failures clean up exactly once, asynchronous callbacks avoid premature deletion, and unprovable cleanup quarantines the wrapper to prevent finalizer-driven double deletion.
- Added regression coverage for callback lease lifecycle, reflection caching and fallback, and pre-dispatch cleanup. The managed callback path remains compatible with Android release/R8 builds while falling back to the original SDK methods when the private SDK surface cannot be resolved.

### Device Test App and Agent Automation
- Simplified the on-device flow to Setup -> full Run -> compact result summary; `quick` remains available only through the Agent bridge for iteration.
- Added the result-screen **Remove fabric** action and Agent `remove_fabric` command. The command invokes Matter `OperationalCredentials.RemoveFabric` and purges that Run's secrets only after the device command succeeds.
- Blocked screenshots while setup values are visible and aligned device-validation, release, and Agent documentation with schema v5 evidence and fabric-removal cleanup.

### Compatibility
- No public Dart API, MethodChannel, JSON envelope, or callback contract changes.

## 0.0.12

### Packaging and Licensing
- Relicensed original `flutter_matter` code under the MIT License while preserving Apache-2.0 notices for Project CHIP/Matter SDK-derived source and bundled binaries.
- Added package repository, issue tracker, topics, and a release-ready description in `pubspec.yaml`.
- Renamed the top-level documentation directory from `docs/` to `doc/` and added `.pubignore` rules for repository-only files.
- Removed unused `built_value`, `built_value_generator`, and `build_runner` development dependencies.

### Release and Security
- Added a tag-driven source release workflow that validates package metadata, creates a deterministic source archive with SHA256, and publishes a GitHub Release.
- Added an internal release metadata CLI and release runbook. pub.dev publication remains a manual maintainer step.
- Added `SECURITY.md`, third-party license notices, and GitHub Private Vulnerability Reporting.

### Device Test App and Agent Automation
- Added a dedicated Android/iOS device-test app with quick and full validation profiles, one-shot Run lifecycle with stale-state cleanup, secure credential storage, and schema-validated JSON/Markdown reports.
- Added a Mac-hosted WebSocket Agent bridge, JSON CLI, and repository Skill for guided device validation. Multiple connected phones require an explicit user choice.
- The device-test app remains outside the required CI workflow; its local checks and Agent workflows are documented for contributors.

### Compatibility
- **iOS 16.1 minimum support** — The podspec, Podfile, app framework metadata, and Xcode targets now use iOS 16.1 for both the plugin and the example. A Flutter 3.41 device build without code signing completed with Xcode 26.3 and CocoaPods 1.17.0.
- **iOS Matter SDK 1.6.1** — Rebuilt `ZGMatter.framework` from official connectedhomeip `v1.6.1-branch` (`da8f6a0bff`) with a reproducible rename + feature-patch pipeline. The framework keeps the ZGMTR-prefixed public APIs and no longer carries the legacy iOS BLE proxy overrides.
- **Android Matter SDK 1.6.1** — Rebuilt the prefixed Android artifact from the same official connectedhomeip commit (`da8f6a0bff`) for `arm64-v8a` and `armeabi-v7a`. The dependency is now `com.github.Tan-yi-xiong:flutter_matter_android_prefixed:1.0.6`.
- **Breaking: `ControllerParams.setupURL` removed** — Matter 1.6.1 removed `ControllerParams.Builder.setSetupURL`; the field and its JSON wire key were removed. Migrate by omitting `setupURL`; there is no upstream replacement.

### Controller Lifecycle
- Added `ChipDeviceControllerManager` as the single-active controller owner for the normal Dart API, with serialized acquire/switch/shutdown transitions and same-fabric acquisition reference counting. Android enforces the same invariant at the native process boundary; iOS keeps independent native handles.
- Added `ChipDeviceController.close()`, `closed`, and the public `ControllerLifecycleException` / `ControllerLifecycleFailure.closed`, `nativeStateConflict`, and `shutdownFailed` contract. Superseded handles now reject further requests instead of racing the replacement controller.
- Android `/deleteDeviceController` now calls the supported `shutdownCommissioning()` path, which stops the CHIP IO thread before controller/factory shutdown. The lifecycle gate prevents a second `ChipDeviceController` construction and enters a fail-closed poisoned state if shutdown fails.
- iOS plugin registration now starts the controller factory without creating a hidden default controller. `DeviceControlHandle` keeps a handle map, allows multiple native controllers, performs explicit `shutdown` on delete, and does not add a native single-controller gate or process-wide poison state.
- `destroy()` remains Dart-only cleanup. The next acquisition shuts down an abandoned native handle before creating a replacement. Android schedules best-effort active-controller cleanup when its Flutter engine detaches; iOS relies on balanced `close()` or explicit controller deletion.
- Device-test `app_restart` now verifies a real close-and-recreate cycle from persisted credentials while retaining connection/subscription release cleanup.

### Error Handling and TLV
- Native TLV byte arrays now accept any integer JSON element and normalize it to the low eight bits, matching the legacy `Uint8List.fromList` behavior. This handles Android signed bytes, unsigned bytes, and wider integer representations without rejecting an otherwise readable NodeState; non-integer array elements still fail with field-specific errors.
- Fixed the iOS invoke bridge to forward `timedRequestTimeoutMs` as the native timed-invoke timeout. Timed commands such as AdministratorCommissioning `RevokeCommissioning` now work, allowing an existing commissioning window to be revoked before opening a new one.
- Retired the test-only invalid setup-passcode flow from the device-test app and raised the formal device-test report contract to schema v5 with 7 fixed tests (6 P0 plus `app_restart` P1).
- Fixed DeviceTestApp treating iOS pairing status `1` (`Success`) as a failure. The incorrect handling cancelled `FindOperationalForStayActive` and surfaced an otherwise successful commissioning attempt as `commissioning_failed`/`code 1`; only status `2` (`Failed`) is now terminal.
- Added typed validation and sanitized error boundaries across the Dart MethodChannel, controller, BLE, DNS-SD, onboarding, model decoders, and cluster helpers. Malformed native payloads now fail with contextual `FormatException`, `ArgumentError`, `CallPlatformException`, or `PlatformProtocolException` instead of unchecked cast errors.
- Controller `invoke`, `subscribe`, `read`, `write`, and `connectedDevice` requests now rethrow native request rejections and remove only the callback registered for that failed request. Cluster helpers await request acceptance and bound one-shot reads with a 15-second typed timeout instead of hanging.
- Hardened Android controller, BLE, DNS-SD, onboarding, Bluetooth lifecycle, and shared callback utilities. Unexpected errors retain the external `-99` contract while raw stack traces and sensitive request data stay out of Dart-facing messages.
- Hardened iOS MethodChannel dispatch and all Matter async callbacks. Normal subscription reports remain non-terminal; terminal errors produce one `onDone`. Path-level StatusIB values map to `attributeStatuses` and `eventStatuses`; write callbacks use `attributeId`, and path-specific write statuses are delivered through `onResponse`. Added stable bridge error codes, type-checked JSON extraction, single-shot result delivery, and safe logging across DeviceControl, BLE, onboarding, attestation, Swift pairing, defaults, and key helpers.
- Android inbound byte arrays now require integer values in the range `0..255`; native-response byte arrays accept Android's signed representation (`-128..127`) as well as unsigned values and normalize both to octets. Onboarding discovery capabilities use stable wire values `1`/`2`/`3`. BLE delegate registration rolls back a new Dart handler when native registration fails, and the example NSD resolver skips a missing host.
- Rewrote `lib/src/tlv/` against the connectedhomeip Kotlin TLV implementation. This fixes tag matching, all tag widths, byte-view offsets, signed/unsigned ranges, UTF-8 lengths, float32 encoding, truncated input handling, defensive reads, and the writer's previous four-container limit.
- Added the full-width unsigned APIs `getULongBigInt`, `putUnsignedBigInt`, and `UnsignedIntValue.fromBigInt`. Existing `getULong()` keeps its signature but rejects values above `2^63 - 1` with migration guidance.
- Preserved `putByteStringArray(Tag, List<int>)` for compatibility, marked it deprecated, and added `putByteStringArrayValues(Tag, List<Uint8List>)` for correct octet-string arrays.
- Added all 74 connectedhomeip Kotlin TLV tests as Dart tests plus 18 regression tests and focused error-boundary tests. The root suite now covers 202 tests, and the device-test app suite covers 278 passing tests.
- Added [Error handling](doc/error-handling.md) with the Dart, Android, and iOS failure contract and validation matrix.

### Tooling and tests
- Moved the reproducible ZGMatter framework build pipeline into `ios/zgmatter/`, with explicit `ZGMATTER_CONNECTEDHOMEIP_DIR` or `--connectedhomeip-dir` source configuration and English maintainer documentation.
- Added a root plugin Dart test suite covering public exports, MethodChannel contracts, models, TLV parsing, onboarding parsing, and callback routing.
- Pinned Flutter `3.41.0` through `.fvmrc`; the Dart and Flutter pubspec lower bounds remain unchanged, while only Flutter `3.41.0` is currently validated.
- Documented the plugin Android baseline as `minSdk 21`, `compileSdk 34`, JDK 17, and Kotlin 1.7.10, with the example Gradle/AGP/Kotlin baseline tracked separately.
- Removed the example's obsolete `win32` override after refreshing its mobile plugin dependencies.
- Kept the required CI gate Dart-only and limited automated tests to the plugin root `test/` suite. The example remains a build and manual demonstration target.
- Reworked the example into an English API and feature showcase with a generic Interaction Model console, direct-address and NSD advanced tools, explicit operation results, and demo-only restart persistence.
- Integrated Google Home dual-fabric commissioning into the example through the pinned `flutter_matter_google_home` git dependency: GMS hosts the first fabric (`startHandoffSession`), the handoff endpoint drives a local-stack `pairDeviceWithAddress` second fabric, and the session reports the truthful second-fabric outcome.
- Commissioning now works straight from the raw onboarding code; payload parsing is optional and only displays payload details.
- Commissioning-window re-open clears the previous window state first so the action can be repeated.
- Back-press during commissioning cancels the active pairing and resets stale state; Wi-Fi SSID / password persist and auto-fill.
- Updated the example Android baseline to Kotlin 2.4.0, minSdk 29, and compileSdk 36 for the Google Home SDK, and documented the `GOOGLE_MATTER_SDK_REPO` build prerequisite. The plugin's own Android baseline is unchanged.

### Bug Fixes
- Fixed Android Matter 1.6.1 commissioning failing at `GenerateNOCChain` with `CHIP_ERROR_BAD_REQUEST` (`0x92`, callback code `146`). The Android bridge now supplies an empty ICAC instead of `null`.
- Fixed signed little-endian TLV decoding for negative integer widths.
- Fixed context-tagged TLV boolean and non-integer type parsing.
- Fixed nested event and event-status decoding in `ClusterState`.

### Documentation
- Reorganized consumer documentation into a Getting started tutorial, commissioning and device-operation guides, and a compact public API boundary, with symbol-level links to the runnable `example/` implementation.
- Added core dartdoc comments for controller, commissioning, onboarding, connection, and Interaction Model operations.
- Added architecture, public API, platform support, and architecture decision records.
- Added contribution and review guidance for public API, MethodChannel, JSON, platform, and testing compatibility.
- Added a device-validation process and schema-versioned JSON/Markdown report contract for Android and physical iOS controllers using Matter commissionees with SDK-managed discovery and commissioning.
- Added the Flutter 3.41 UIScene migration for the iOS example and aligned its deployment targets to iOS 16.1.
- Clarified that `example/**` is never an automated test target and that iOS simulator builds are unsupported by the current vendored Matter framework.
- Corrected the public documentation to describe fabric removal through OperationalCredentials `read` + `invoke`; `unPairDevice` is not part of the current exported controller API.
- Refreshed the README and core project documentation around plugin-user onboarding, platform baselines, and the device-test lifecycle; consolidated the device-test app guide into its README; reduced duplication across the PR template, review checklist, and contributor guide.

## 0.0.11

### Bug Fixes
- Fixed iOS attribute path parsing for read and subscribe operations.
- Added support for converting Flutter wildcard path IDs to Matter SDK wildcard values.
- Added validation for malformed iOS attribute path input.

## 0.0.10

### Improvements
- **Open Wi-Fi commissioning support** — `WiFiCredentials.password` now supports empty-string values for open networks. The Dart API keeps serializing the password field, and both Android and iOS native commissioning paths now accept an empty password when an SSID is provided.
- **iOS example SSID autofill** — The example app now attempts to read the currently connected iPhone Wi-Fi SSID during onboarding and, when available, skips the manual `WifiInputPage` and starts provisioning with that SSID and an empty password. If the SSID cannot be read, the example falls back to the manual Wi-Fi input flow.

## 0.0.9

### Changes
- Simplified the example app by removing the Linux, macOS, Windows, and Web targets, keeping the maintained mobile example flow focused.
- Renamed the example Android application package from `com.zengge.example` to `com.fluttermatter.example`.

## 0.0.8

### New Features
- **ICD (Intermittently Connected Device) support** — Matter 1.2+
  - Added `ICDDeviceInfo` model class with all fields: `symmetricKey`, `userActiveModeTriggerHint`, `userActiveModeTriggerInstruction`, `icdNodeId`, `icdCounter`, `monitoredSubject`, `fabricId`, `fabricIndex`.
  - Added `onICDRegistrationComplete(int errorCode, ICDDeviceInfo? icdDeviceInfo)` to the `CompletionListener` interface — previously a TODO comment.
  - `ChipDeviceController.call()` now dispatches this callback with proper JSON decoding from the native side.
- **Thread network commissioning** — `NetworkCredentials` now supports Thread in addition to Wi-Fi:
  - New `ThreadCredentials` class wrapping a Thread Active Operational Dataset (`Uint8List operationalDataset`).
  - New named constructors `NetworkCredentials.wifi(WiFiCredentials)` and `NetworkCredentials.thread(ThreadCredentials)`.
  - Legacy `NetworkCredentials({required WiFiCredentials wifiCredentials})` constructor kept for backward compatibility.
  - `toJson()` correctly serialises whichever credential type is set. The Android native layer already parsed Thread credentials.
- **`setCompletionListener` is now public** — `Future<void> setCompletionListener(CompletionListener listener)` can now be called independently from `pairDevice`, allowing the listener to be assigned or swapped at any time.
- **`unPairDevice` is now fully active** — `Future<bool> unPairDevice(int nodeId)` removes a device from the fabric and was previously commented out. The Android native `/unPairDevice` route was already wired.

### Improvements
- **`DataVersionFilter` support in `subscribe()`** — The `dataVersionFilters` parameter is no longer ignored. Both the Dart method signature and the Android native layer now parse, pass, and forward the filter list to `subscribeToPath`, enabling efficient change-only subscriptions.
- **Additional public exports** — `ChipEventPath`, `DataVersionFilter`, and `ICDDeviceInfo` are now exported from `package:flutter_matter/flutter_matter.dart` so consumers can construct them directly without importing internal paths.
- **Android package rename** — Updated the Android plugin package/group/namespace from `com.zengge.flutter_matter` to `com.tyx.flutter_matter`.
- **Example lockfile handling** — Stopped tracking `example/pubspec.lock` and added it to `.gitignore` to avoid noisy example dependency lockfile diffs in plugin commits.

### Bug Fixes & Analysis Cleanup
- Fixed `eventPaths` parsing in iOS `subscribe()` and `readRequest()` so event path payloads are read from the correct request field.
- Expanded the Dart `subscribe()` / `read()` API docs and clarified that `dataVersionFilters` is currently supported on Android only.
- Removed unused imports: `dart:ffi` (controller.dart), `dart:collection` (node_state.dart), `dart:typed_data` (tlv_types.dart), `flutter/widgets.dart` (ble.dart), and several unused imports across the example app.
- Removed 7 unused `result` local variable assignments in `ble.dart` GATT handler methods.
- Fixed stale `@override` annotation on `onCloseBleComplete()` in the example app (method was removed from the `CompletionListener` interface).
- Fixed unnecessary non-null assertion (`!`) on `chipDeviceController` in `control_page.dart`.
- Replaced auto-generated stub test files (`plugin_integration_test.dart`, `widget_test.dart`) that referenced non-existent classes with minimal passing placeholder tests.
- Added `flutter_lints` as a dev dependency to the example app.
- Suppressed `unused_element` lint on the intentionally private `ChipPathId._` constructor.

## 0.0.6

* version 0.0.6

## 0.0.1

* Initial release.
