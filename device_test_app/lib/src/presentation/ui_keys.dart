import 'package:flutter/widgets.dart';

import '../domain/domain.dart';

/// Stable widget keys for Agent automation and focused widget tests.
abstract final class DeviceTestUiKeys {
  static const setupScreen = ValueKey<String>('device-test-setup-screen');
  static const runnerScreen = ValueKey<String>('device-test-runner-screen');
  static const resultsScreen = ValueKey<String>('device-test-results-screen');

  static const startRun = ValueKey<String>('device-test-start-run');
  static const controllerInfo = ValueKey<String>('device-test-controller-info');
  static const preflightList = ValueKey<String>('device-test-preflight-list');
  static const setupValidationSummary = ValueKey<String>(
    'device-test-setup-validation-summary',
  );

  static const setupCode = ValueKey<String>('device-test-setup-code');
  static const wifiSsid = ValueKey<String>('device-test-wifi-ssid');
  static const wifiPassword = ValueKey<String>('device-test-wifi-password');

  static const runProgress = ValueKey<String>('device-test-run-progress');
  static const currentTestTimeout = ValueKey<String>(
    'device-test-current-test-timeout',
  );
  static const currentInstruction = ValueKey<String>(
    'device-test-current-instruction',
  );
  static const requiredActor = ValueKey<String>('device-test-required-actor');
  static const promptCard = ValueKey<String>('device-test-prompt-card');
  static const promptConfirm = ValueKey<String>('device-test-prompt-confirm');
  static const promptSkip = ValueKey<String>('device-test-prompt-skip');
  static const promptFail = ValueKey<String>('device-test-prompt-fail');
  static const skipReasonField = ValueKey<String>(
    'device-test-skip-reason-field',
  );
  static const failReasonField = ValueKey<String>(
    'device-test-fail-reason-field',
  );
  static const reasonDialogSubmit = ValueKey<String>(
    'device-test-reason-dialog-submit',
  );
  static const reasonDialogCancel = ValueKey<String>(
    'device-test-reason-dialog-cancel',
  );
  static const resultsSummary = ValueKey<String>('device-test-results-summary');
  static const resultsValidation = ValueKey<String>(
    'device-test-results-validation',
  );
  static const resultsTable = ValueKey<String>('device-test-results-table');
  static const shareJson = ValueKey<String>('device-test-share-json');
  static const shareMarkdown = ValueKey<String>('device-test-share-markdown');
  static const resultsNewRun = ValueKey<String>('device-test-results-new-run');
  static const removeFabric = ValueKey<String>('device-test-remove-fabric');

  static ValueKey<String> testRow(DeviceTestId testId) =>
      ValueKey<String>('device-test-row-${testId.wireName}');

  static ValueKey<String> resultsRow(DeviceTestId testId) =>
      ValueKey<String>('device-test-results-row-${testId.wireName}');
}
