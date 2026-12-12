# Device operations

Use this guide after a device has been commissioned. A controller can create or reuse a CASE connection, run Interaction Model operations, and release the connection context when the session ends.

## Connection lifecycle

Call `controller.connectedDevice(nodeId, callback)`. On success, `ConnectedDeviceCallback.onConnected` returns an opaque `context`. Pass that context to subsequent `read`, `write`, `invoke`, and `subscribe` calls, then call `controller.releaseConnectContext(context)` when the session is no longer needed.

The example's callback-to-`Future` adapter is [`MatterApiService.connect`](../example/lib/src/matter_api_service.dart#L9-L23). Context cleanup is [`releaseContext`](../example/lib/src/matter_api_service.dart#L25-L32).

## Read

Use `controller.read` with a `ReportCallback` or `ReportCallbackWarp`. Provide one or more `ChipAttributePath` values, or event paths when reading events.

```dart
await controller.read(
  nodeId,
  callback,
  attributePaths,
  eventPaths,
  dataVersionFilters,
  isFabricFiltered,
  imTimeoutMs,
  eventMin,
  connectContext: context,
);
```

The complete implementation is [`MatterApiService.read`](../example/lib/src/matter_api_service.dart#L92-L139). It resolves the first report into a `NodeState` and handles empty reports and errors.

Use [Public API](public-api.md#matter-paths-and-state) to find the path and state types. `dataVersionFilters` are supported in Android subscriptions only; see [Platform support](platform-support.md#feature-availability).

## Write

Use `controller.write` with a `WriteAttributesCallback` and a list of `AttributeWriteRequest` values. The callback receives an optional status for each path and an error when the request fails.

See [`MatterApiService.write`](../example/lib/src/matter_api_service.dart).

## Invoke

Use `controller.invoke` with an `InvokeElement` and an `InvokeCallback`. A successful response can contain TLV data or only a success status; handle both cases. The callback must also handle `onError` and `onDone`. An ordinary invoke completes after the response; `onDone` follows the terminal callback and removes the callback registration.

See [`MatterApiService.invoke`](../example/lib/src/matter_api_service.dart) and the On/Off command flow in [`DevicePage._invokeOnOff` / `_invokeOnOffSuppressed`](../example/lib/src/pages/device_page.dart).

### Suppressed invoke responses

Pass `suppressResponse: true` to an ordinary `controller.invoke` call when the command is fire-and-forget. With current native callback semantics, successful completion is reported only by `InvokeCallback.onDone`; a local request failure is reported by `onError` followed by `onDone`. `onResponse` is not expected. `suppressResponse` cannot be combined with `timedRequestTimeoutMs > 0`; the Dart API, the Android bridge, and the iOS bridge all reject the combination, and the Dart API rejects it before platform dispatch.

Completion of a suppressed invoke means the native request completed, **not** that the peer device received or executed the command. A missing or rejected device-side command is not observable through this callback path. Both platforms ship native support: Android uses the `invokeWithSuppressResponse` JNI entry point in the `1.0.7` prefixed artifact, and iOS uses the vendored ZGMatter framework built with `ios/zgmatter/patches/009-suppress-response.patch`. An older Android artifact reports `onError` followed by `onDone` instead of dispatching a suppressed invoke; an unpatched iOS framework fails the channel call with a clear error.

The example exposes this only through the explicit **Toggle (no response)** button in the On/Off section; ordinary Off, On, and Toggle buttons keep their normal response handling. [`MatterApiService.invoke`](../example/lib/src/matter_api_service.dart) translates suppressed `onDone` to a successful `null` reply, while [`DevicePage._invokeOnOffSuppressed`](../example/lib/src/pages/device_page.dart) renders the no-delivery caveat.

```dart
final callback = _InvokeCallback(
  onReplyValue: (reply) {
    // Normal invoke only: a response arrived.
  },
  onErrorValue: (error) {
    // Local request error; onDone follows.
  },
  onDoneValue: () {
    // Success signal for suppressResponse; the command may still be lost or rejected.
  },
);

await controller.invoke(
  callback,
  nodeId,
  element,
  connectContext: context,
  suppressResponse: true,
);
```

## Subscribe

Use `controller.subscribe` with a `SubscriptionCallback` or `SubscriptionCallbackWarp`. Wait for `onSubscriptionEstablished` before reporting the subscription as active. Reports arrive through `onReport`; failures arrive through `onError`.

To cancel, obtain the current fabric index with `controller.getFabricIndex()` and call `controller.unSubscription(fabricIndex, nodeId, subscriptionId)`.

See [`MatterApiService.subscribe`](../example/lib/src/matter_api_service.dart) and [`DevicePage._cancelSubscription`](../example/lib/src/pages/device_page.dart).

## Fabric management

Fabric removal is not exposed as `unPairDevice`. Read the OperationalCredentials Fabric Table, obtain the active fabric index with `getFabricIndex()`, then send `RemoveFabric` through `invoke`.

The example implements both steps in [`readFabrics`](../example/lib/src/matter_api_service.dart) and [`removeFabric`](../example/lib/src/matter_api_service.dart). The guarded user flow is in [`DevicePage._removeFabric`](../example/lib/src/pages/device_page.dart).

## Callback lifetime

Keep callback objects alive for as long as the native operation can emit events. The `*Warp` classes adapt the callback interfaces to Dart functions:

- `ReportCallbackWarp` for `read`
- `WriteAttributesCallbackWarp` for `write`
- `SubscriptionCallbackWarp` for `subscribe`
- `_InvokeCallback` in the example for `invoke`
- `_ConnectedCallback` in the example for `connectedDevice`

Do not complete a `Future` more than once when a native callback can fire `onError`, `onDone`, or multiple reports. The example's service classes show the expected guards.

## Example map

| Operation | Complete implementation |
| --- | --- |
| Connect and release | [`MatterApiService.connect` / `releaseContext`](../example/lib/src/matter_api_service.dart) |
| Read | [`MatterApiService.read`](../example/lib/src/matter_api_service.dart) |
| Write | [`MatterApiService.write`](../example/lib/src/matter_api_service.dart) |
| Invoke | [`MatterApiService.invoke`](../example/lib/src/matter_api_service.dart) |
| Subscribe and cancel | [`MatterApiService.subscribe`](../example/lib/src/matter_api_service.dart) |
| Fabric table and removal | [`readFabrics` / `removeFabric`](../example/lib/src/matter_api_service.dart) |
| Device UI flows | [`DevicePage`](../example/lib/src/pages/device_page.dart) |

For the full controller surface, see [Public API](public-api.md). For platform differences, see [Platform support](platform-support.md).
