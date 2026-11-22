import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:flutter_matter_device_test_app/src/domain/domain.dart';
import 'package:flutter_matter_device_test_app/src/presentation/presentation.dart';
import 'package:flutter_matter_device_test_app/src/report/report.dart';

import 'support/fake_device_test_ui_controller.dart';
import 'support/presentation_fixtures.dart';

void main() {
  testWidgets('passed result stays minimal and exposes report actions', (
    tester,
  ) async {
    final controller = FakeDeviceTestUiController(
      _resultsState(
        results: _resultsViewModel(
          statuses: {
            for (final testId in DeviceTestCatalog.all)
              testId: DeviceTestStatus.passed,
          },
        ),
        canRemoveFabric: true,
      ),
    );

    await tester.pumpWidget(
      DeviceTestAppShell(
        controller: controller,
        initialScreen: DeviceTestScreen.results,
      ),
    );
    await tester.pumpAndSettle();

    expect(find.byKey(DeviceTestUiKeys.resultsSummary), findsOneWidget);
    expect(find.text('All 7 tests passed.'), findsOneWidget);
    expect(find.byKey(DeviceTestUiKeys.resultsTable), findsNothing);
    expect(find.byType(TextField), findsNothing);
    expect(find.byKey(DeviceTestUiKeys.removeFabric), findsOneWidget);
    expect(find.byKey(DeviceTestUiKeys.shareJson), findsOneWidget);
    expect(find.byKey(DeviceTestUiKeys.shareMarkdown), findsOneWidget);
    expect(find.byKey(DeviceTestUiKeys.resultsNewRun), findsOneWidget);

    await tester.tap(find.byKey(DeviceTestUiKeys.shareJson));
    await tester.tap(find.byKey(DeviceTestUiKeys.shareMarkdown));
    expect(controller.shareJsonCalls, 1);
    expect(controller.shareMarkdownCalls, 1);
  });

  testWidgets('attention rows show only failed and not-run cases', (
    tester,
  ) async {
    final controller = FakeDeviceTestUiController(
      _resultsState(
        results: _resultsViewModel(
          statuses: {
            for (final testId in DeviceTestCatalog.all)
              testId: DeviceTestStatus.passed,
            DeviceTestId.onoffInvoke: DeviceTestStatus.failed,
            DeviceTestId.appRestart: DeviceTestStatus.notRun,
          },
          notes: const <DeviceTestId, String>{
            DeviceTestId.onoffInvoke: 'Invoke was rejected.',
            DeviceTestId.appRestart: 'Skipped after failure.',
          },
        ),
      ),
    );

    await tester.pumpWidget(
      DeviceTestAppShell(
        controller: controller,
        initialScreen: DeviceTestScreen.results,
      ),
    );
    await tester.pumpAndSettle();

    expect(find.text('OnOff invoke'), findsOneWidget);
    expect(find.text('Invoke was rejected.'), findsOneWidget);
    expect(find.text('Controller runtime restart'), findsOneWidget);
    expect(find.text('Skipped after failure.'), findsOneWidget);
    expect(find.text(DeviceTestId.buildInstall.title), findsNothing);
  });

  testWidgets('remove fabric action has no confirmation dialog', (
    tester,
  ) async {
    final controller = FakeDeviceTestUiController(
      _resultsState(
        results: _resultsViewModel(
          statuses: {
            for (final testId in DeviceTestCatalog.all)
              testId: DeviceTestStatus.passed,
          },
        ),
        canRemoveFabric: true,
      ),
    );

    await tester.pumpWidget(
      DeviceTestAppShell(
        controller: controller,
        initialScreen: DeviceTestScreen.results,
      ),
    );
    await tester.pumpAndSettle();

    await tester.tap(find.byKey(DeviceTestUiKeys.removeFabric));
    await tester.pumpAndSettle();

    expect(controller.removeFabricCalls, 1);
    expect(find.byType(AlertDialog), findsNothing);
    expect(
      find.text('Fabric removed from the device for this controller.'),
      findsOneWidget,
    );
    expect(find.byKey(DeviceTestUiKeys.removeFabric), findsNothing);
  });
}

DeviceTestUiState _resultsState({
  required ResultsViewModel results,
  bool canRemoveFabric = false,
}) {
  return DeviceTestUiState(
    screen: DeviceTestScreen.results,
    controllerInfo: controllerInfo,
    preflightChecks: readyPreflight,
    results: results,
    canRemoveFabric: canRemoveFabric,
    hasStoredSecrets: true,
  );
}

ResultsViewModel _resultsViewModel({
  required Map<DeviceTestId, DeviceTestStatus> statuses,
  Map<DeviceTestId, String> notes = const <DeviceTestId, String>{},
}) {
  final results = <TestProgressViewModel>[
    for (final testId in DeviceTestCatalog.all)
      TestProgressViewModel(
        testId: testId,
        status: statuses[testId] ?? DeviceTestStatus.notRun,
        duration: const Duration(seconds: 2),
        notes: notes[testId],
      ),
  ];
  return ResultsViewModel(
    profile: TestProfile.full,
    tests: results,
    summary: ReportSummary.calculate(<DeviceTestResult>[
      for (final result in results)
        DeviceTestResult(
          testId: result.testId,
          status: result.status,
          notes: result.notes,
        ),
    ]),
    validation: const ReportValidationViewModel(
      status: ReportUiValidationStatus.valid,
      message: 'Schema and semantic validation passed.',
    ),
    jsonAvailable: true,
    markdownAvailable: true,
  );
}
