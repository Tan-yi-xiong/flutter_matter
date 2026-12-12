import 'package:permission_handler/permission_handler.dart';

import '../domain/test_metadata.dart';

typedef PermissionRequest =
    Future<Map<Permission, PermissionStatus>> Function(
      List<Permission> permissions,
    );

const List<Permission> _androidRuntimePermissions = <Permission>[
  Permission.bluetoothScan,
  Permission.bluetoothConnect,
  Permission.locationWhenInUse,
  Permission.nearbyWifiDevices,
];

/// Requests the Android runtime permissions required by Matter discovery and
/// Wi-Fi setup. The manifest declarations alone are insufficient on Android 12+.
Future<void> ensureAndroidRuntimePermissions(
  ControllerPlatform platform, {
  PermissionRequest? requestPermissions,
}) async {
  if (platform != ControllerPlatform.android) {
    return;
  }

  final statuses =
      await (requestPermissions ?? (permissions) => permissions.request())(
        _androidRuntimePermissions,
      );
  final denied = statuses.entries
      .where((entry) => !entry.value.isGranted)
      .map((entry) => entry.key.toString())
      .toList(growable: false);
  if (denied.isNotEmpty) {
    throw StateError(
      'Required Android permissions were not granted: ${denied.join(', ')}',
    );
  }
}
