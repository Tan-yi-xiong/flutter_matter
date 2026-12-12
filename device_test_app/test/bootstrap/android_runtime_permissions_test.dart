import 'package:flutter_matter_device_test_app/src/bootstrap/android_runtime_permissions.dart';
import 'package:flutter_matter_device_test_app/src/domain/test_metadata.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:permission_handler/permission_handler.dart';

void main() {
  test(
    'Android requests Bluetooth, location, and nearby Wi-Fi permissions',
    () async {
      final requested = <Permission>[];

      await ensureAndroidRuntimePermissions(
        ControllerPlatform.android,
        requestPermissions: (permissions) async {
          requested.addAll(permissions);
          return <Permission, PermissionStatus>{
            for (final permission in permissions)
              permission: PermissionStatus.granted,
          };
        },
      );

      expect(requested, contains(Permission.bluetoothScan));
      expect(requested, contains(Permission.bluetoothConnect));
      expect(requested, contains(Permission.locationWhenInUse));
      expect(requested, contains(Permission.nearbyWifiDevices));
    },
  );

  test('Android denies startup when a required permission is not granted', () {
    expect(
      () => ensureAndroidRuntimePermissions(
        ControllerPlatform.android,
        requestPermissions: (permissions) async =>
            <Permission, PermissionStatus>{
              for (final permission in permissions)
                permission: permission == Permission.bluetoothScan
                    ? PermissionStatus.denied
                    : PermissionStatus.granted,
            },
      ),
      throwsA(
        isA<StateError>().having(
          (error) => error.message,
          'message',
          contains('bluetoothScan'),
        ),
      ),
    );
  });

  test('iOS does not request Android runtime permissions', () async {
    var requestCount = 0;

    await ensureAndroidRuntimePermissions(
      ControllerPlatform.ios,
      requestPermissions: (permissions) async {
        requestCount += 1;
        return const <Permission, PermissionStatus>{};
      },
    );

    expect(requestCount, 0);
  });
}
