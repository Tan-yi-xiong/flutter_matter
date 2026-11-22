import 'package:flutter_test/flutter_test.dart';
import 'package:flutter_matter_device_test_app/src/domain/domain.dart';
import 'package:flutter_matter_device_test_app/src/presentation/presentation.dart';

import 'support/fake_device_test_ui_controller.dart';
import 'support/presentation_fixtures.dart';

void main() {
  testWidgets('runner shows only progress and the current test', (
    tester,
  ) async {
    final run = activeRun(
      statuses: const <DeviceTestId, DeviceTestStatus>{
        DeviceTestId.buildInstall: DeviceTestStatus.passed,
        DeviceTestId.commissioning: DeviceTestStatus.running,
      },
    );
    final controller = FakeDeviceTestUiController(runnerState(run: run));
    await tester.pumpWidget(
      DeviceTestAppShell(
        controller: controller,
        initialScreen: DeviceTestScreen.runner,
      ),
    );
    await tester.pump(const Duration(milliseconds: 500));

    expect(find.byKey(DeviceTestUiKeys.runProgress), findsOneWidget);
    expect(find.byKey(DeviceTestUiKeys.currentInstruction), findsOneWidget);
    expect(find.text('Matter commissioning'), findsOneWidget);
    expect(
      find.byKey(DeviceTestUiKeys.testRow(DeviceTestId.buildInstall)),
      findsNothing,
    );
    expect(find.text('I reset the device'), findsNothing);
  });

  testWidgets('terminal runner has no cleanup prompts', (tester) async {
    final run = activeRun(
      phase: RunPhase.completed,
      statuses: {
        for (final testId in DeviceTestCatalog.all)
          testId: DeviceTestStatus.passed,
      },
      currentTestId: null,
      currentInstruction: null,
    );
    final controller = FakeDeviceTestUiController(runnerState(run: run));
    await tester.pumpWidget(
      DeviceTestAppShell(
        controller: controller,
        initialScreen: DeviceTestScreen.runner,
      ),
    );
    await tester.pump(const Duration(milliseconds: 500));

    expect(find.text('Finishing'), findsOneWidget);
    expect(find.textContaining('Factory reset'), findsNothing);
    expect(find.text('I reset the device'), findsNothing);
  });
}
