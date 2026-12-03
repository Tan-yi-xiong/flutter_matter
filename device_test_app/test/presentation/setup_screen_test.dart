import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:flutter_matter_device_test_app/src/domain/domain.dart';
import 'package:flutter_matter_device_test_app/src/presentation/presentation.dart';

import 'support/fake_device_test_ui_controller.dart';
import 'support/presentation_fixtures.dart';

void main() {
  testWidgets('opens directly on a minimal plaintext setup form', (
    tester,
  ) async {
    final controller = FakeDeviceTestUiController(setupState());
    await tester.pumpWidget(DeviceTestAppShell(controller: controller));
    await tester.pumpAndSettle();

    final setupCode = tester.widget<TextField>(
      find.byKey(DeviceTestUiKeys.setupCode),
    );
    final wifiSsid = tester.widget<TextField>(
      find.byKey(DeviceTestUiKeys.wifiSsid),
    );
    final wifiPassword = tester.widget<TextField>(
      find.byKey(DeviceTestUiKeys.wifiPassword),
    );

    expect(setupCode.obscureText, isFalse);
    expect(wifiSsid.obscureText, isFalse);
    expect(wifiPassword.obscureText, isFalse);
    expect(find.byIcon(Icons.visibility_outlined), findsNothing);
    expect(find.byIcon(Icons.visibility_off_outlined), findsNothing);
    expect(find.text('Quick'), findsNothing);
    expect(find.text('Full profile'), findsOneWidget);
    expect(find.text('Secure Storage'), findsNothing);
    expect(find.text('Cleanup'), findsNothing);
  });

  testWidgets('cached Wi-Fi values prefill editable fields', (tester) async {
    final controller = FakeDeviceTestUiController(setupState());
    await tester.pumpWidget(DeviceTestAppShell(controller: controller));
    await tester.pumpAndSettle();

    final ssid = tester.widget<TextField>(
      find.byKey(DeviceTestUiKeys.wifiSsid),
    );
    final password = tester.widget<TextField>(
      find.byKey(DeviceTestUiKeys.wifiPassword),
    );
    expect(ssid.controller!.text, 'matter-test-network');
    expect(password.controller!.text, 'cached-password');
    expect(ssid.enabled, isTrue);
    expect(password.enabled, isTrue);
  });

  testWidgets('validation only blocks an incomplete setup', (tester) async {
    final controller = FakeDeviceTestUiController(setupState());
    await tester.pumpWidget(DeviceTestAppShell(controller: controller));
    await tester.pumpAndSettle();

    await tester.tap(find.byKey(DeviceTestUiKeys.startRun));
    await tester.pumpAndSettle();

    expect(controller.submittedRequest, isNull);
    expect(
      find.text('Matter setup code or QR payload is required.'),
      findsOneWidget,
    );
  });

  testWidgets('valid setup submits full profile and retains inputs', (
    tester,
  ) async {
    final controller = FakeDeviceTestUiController(setupState());
    await tester.pumpWidget(DeviceTestAppShell(controller: controller));
    await tester.pumpAndSettle();

    await tester.enterText(
      find.byKey(DeviceTestUiKeys.setupCode),
      'MT:TEST-SETUP-CODE',
    );
    tester.testTextInput.hide();
    await tester.pumpAndSettle();
    await tester.tap(find.byKey(DeviceTestUiKeys.startRun));
    await tester.pumpAndSettle();

    final request = controller.submittedRequest;
    expect(request, isNotNull);
    expect(request!.setupCode, 'MT:TEST-SETUP-CODE');
    expect(request.wifiSsid, 'matter-test-network');
    expect(request.wifiPassword, 'cached-password');
    expect(request.profile, TestProfile.full);
    expect(controller.state.screen, DeviceTestScreen.runner);

    controller.navigate(DeviceTestScreen.setup);
    await tester.pumpAndSettle();
    expect(
      tester
          .widget<TextField>(find.byKey(DeviceTestUiKeys.setupCode))
          .controller!
          .text,
      'MT:TEST-SETUP-CODE',
    );
    expect(
      tester
          .widget<TextField>(find.byKey(DeviceTestUiKeys.wifiPassword))
          .controller!
          .text,
      'cached-password',
    );
  });
}
