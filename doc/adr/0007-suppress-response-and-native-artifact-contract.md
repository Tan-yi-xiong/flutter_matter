# ADR 0007: Suppressed Invoke and Native Artifact Contract

- Status: Accepted
- Date: 2026-12-12

## Context

The public `ChipDeviceController.invoke` API historically always requested an
InvokeResponse. Some commands, such as cluster toggles used as fire-and-forget
signals, do not need a response, and the underlying Matter interaction model
already defines a suppress-response variant of the InvokeRequest. The
connectedhomeip controller stack supports this variant on both platforms, but
the surfaces this plugin consumes did not expose it: the prefixed Android
artifact had no JNI entry point carrying `suppressResponse`, and the vendored
iOS framework did not expose a suppress-capable command sender.

Consumers also need a stable callback contract, because a suppressed invoke
never produces an InvokeResponse and must still terminate predictably. ADR
0003 requires platform and Matter binary support changes to update
`doc/platform-support.md` and to be recorded in an ADR.

## Decision

### Public API

`invoke` gains an optional named parameter `suppressResponse` that defaults to
`false`. The Dart layer rejects `suppressResponse: true` combined with a
non-zero `timedRequestTimeoutMs` before any platform dispatch. A successful
suppressed invoke reports terminal completion only through
`InvokeCallback.onDone`; no response payload is delivered. A local failure
before or during dispatch reports `onError` followed by `onDone`.

### Callback contract

Exactly one terminal `onDone` is delivered per invoke callback, regardless of
platform. Android enforces this with an idempotent done-delivered state in the
managed callback bridge, so both the native done path and the local terminal
fallback cannot produce a duplicate `onDone`. iOS emits `onError` (when an
error exists) and then always `onDone` from the completion handler. Duplicate
`onDone` and missing terminal callbacks are release-blocking defects.

### Android artifact

The Android plugin resolves
`com.github.Tan-yi-xiong:flutter_matter_android_prefixed:1.0.7` from JitPack.
That artifact adds the `invokeWithSuppressResponse` JNI entry point and the
managed callback hardening required by this contract. The plugin no longer
uses a local file dependency, and local artifact states must not be described
as the supported baseline.

### iOS framework

The vendored `ZGMatter.framework` is rebuilt through the reproducible
`ios/zgmatter/` pipeline with `009-suppress-response.patch`, which adds
`-[ZGMTRBaseDevice invokeCommandWithEndpointID:clusterID:commandID:commandFields:timedInvokeTimeout:suppressResponse:queue:completion:]`.
`DeviceControlHandle` checks selector availability at runtime and fails the
channel call with a clear error when an older framework is present; it never
silently falls back to a responding invoke.

### ABI boundary

The suppressed-invoke JNI symbol is verified only in the Android artifact's
`arm64-v8a` library. This contract does not claim the capability for
`armeabi-v7a` until a verification artifact exists. Documentation and release
evidence must state this boundary explicitly.

## Consequences

- `doc/platform-support.md` lists suppressed invoke as supported on both
  controller platforms, with the Android `arm64-v8a` boundary noted.
- Release evidence must include artifact-resolution proof for Android and the
  symbol assertion for iOS, plus a suppressed-invoke device check on both
  platforms per `doc/releasing.md`.
- A future Android artifact that extends verified ABI coverage must update
  this ADR's ABI boundary or add a replacement ADR, and
  `doc/platform-support.md` must stay aligned.
- Local or pre-publication artifact states are verification inputs only and
  must never be presented as the supported dependency.
