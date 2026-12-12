import 'package:flutter_matter/flutter_matter.dart';

import '../application/application.dart';
import '../domain/domain.dart';
import '../presentation/ui_models.dart';
import '../report/report.dart';

/// Immutable platform and build information captured during app startup.
class DeviceTestAppBootstrap {
  DeviceTestAppBootstrap({
    required this.controller,
    required Iterable<PreflightCheckViewModel> preflightChecks,
    required this.testApp,
    required this.pluginCommit,
  }) : preflightChecks = List<PreflightCheckViewModel>.unmodifiable(
         preflightChecks,
       );

  final ControllerInfoViewModel controller;
  final List<PreflightCheckViewModel> preflightChecks;
  final TestAppMetadata testApp;
  final String pluginCommit;

  bool get hasBlockingChecks =>
      preflightChecks.any((check) => check.isBlocking);

  List<String> get blockingCheckIds => List<String>.unmodifiable(
    preflightChecks.where((check) => check.isBlocking).map((check) => check.id),
  );
}

/// Loads controller identity and environment checks before a Run may start.
abstract interface class DeviceTestBootstrapPort {
  Future<DeviceTestAppBootstrap> load();
}

/// Persists and retrieves transient provisioning material.
abstract interface class ProvisioningSecretsPort {
  Future<void> save(String runId, ProvisioningSecrets secrets);

  Future<ProvisioningSecrets?> load(String runId);

  Future<void> purge(String runId);

  Future<void> purgeAll();

  /// Deletes every stored per-Run provisioning key, including orphans whose
  /// run directory no longer exists. Run-scoped only: the global Wi-Fi
  /// prefill cache is intentionally untouched.
  Future<void> purgeAllStored();
}

/// Coordinates the automatic clean cycle before a new Run.
abstract interface class DeviceRunMaintenancePort {
  Future<void> prepareForNewRun();
}

/// Loads and clears the secure setup-form Wi-Fi prefill.
abstract interface class WifiSetupPort {
  Future<WifiSetupPrefill> loadPrefill();

  Future<void> remember({required String ssid, required String password});

  Future<void> clear();
}

/// Parses QR or manual Matter setup payloads.
abstract interface class OnboardingPayloadReader {
  Future<OnboardingPayload> parse(String setupCode);
}

/// Native setup-code parsing failed without exposing the payload in logs.
class OnboardingPayloadParseException implements Exception {
  const OnboardingPayloadParseException(this.failureType);

  /// The native/Dart exception type, never the setup code or native payload.
  final String failureType;
}

/// Paths to the two report artifacts generated from one report object.
class DeviceTestReportFiles {
  const DeviceTestReportFiles({
    required this.jsonPath,
    required this.markdownPath,
  });

  final String jsonPath;
  final String markdownPath;
}

/// Writes formal report artifacts and exposes the canonical report schema.
abstract interface class DeviceTestReportArtifactPort {
  Future<String> loadCanonicalSchema();

  Future<DeviceTestReportFiles> write({
    required String runId,
    required String jsonContents,
    required String markdownContents,
  });
}

enum DeviceTestReportShareFormat { json, markdown }

/// Opens a platform share sheet for a validated report artifact.
abstract interface class DeviceTestReportSharePort {
  Future<void> share(
    DeviceTestReportFiles files, {
    required DeviceTestReportShareFormat format,
  });
}

/// The subset of RunCoordinator needed by the UI/application binding.
abstract interface class DeviceTestRunPort {
  RunnerStateSnapshot get snapshot;

  Stream<RunnerStateSnapshot> get stateStream;

  Stream<RunnerEvent> get eventStream;

  Future<RunnerStateSnapshot> start(RunStartRequest request);

  Future<void> cleanupUnfinished();

  Future<void> stop({String reason = 'Stopped by operator.'});

  bool get canRemoveFabric;

  bool get fabricRemoved;

  Future<void> removeCurrentFabric();

  Future<DeviceTestReportV5?> buildFormalReport({
    required DateTime generatedAt,
    required bool sanitizationReviewed,
  });

  Future<void> dispose();
}
