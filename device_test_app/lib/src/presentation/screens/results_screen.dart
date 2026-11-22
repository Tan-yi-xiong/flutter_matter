import 'package:flutter/material.dart';

import '../../domain/domain.dart';
import '../ui_controller.dart';
import '../ui_keys.dart';
import '../ui_models.dart';
import '../widgets.dart';

class ResultsScreen extends StatelessWidget {
  const ResultsScreen({
    super.key,
    required this.controller,
    required this.state,
  });

  final DeviceTestUiController controller;
  final DeviceTestUiState state;

  @override
  Widget build(BuildContext context) {
    final results = state.results;
    if (results == null) {
      return DeviceTestPage(
        screenKey: DeviceTestUiKeys.resultsScreen,
        title: 'Result',
        child: Center(
          child: FilledButton.icon(
            key: DeviceTestUiKeys.resultsNewRun,
            onPressed: () => controller.navigate(DeviceTestScreen.setup),
            icon: const Icon(Icons.refresh),
            label: const Text('Run again'),
          ),
        ),
      );
    }

    final summary = results.summary;
    final attentionRows = results.tests
        .where(
          (test) =>
              test.status == DeviceTestStatus.failed ||
              test.status == DeviceTestStatus.notRun,
        )
        .toList(growable: false);
    final reportReady = results.validation.isValid;

    return DeviceTestPage(
      screenKey: DeviceTestUiKeys.resultsScreen,
      title: 'Result',
      child: ListView(
        padding: const EdgeInsets.all(20),
        children: <Widget>[
          Center(
            child: ConstrainedBox(
              constraints: const BoxConstraints(maxWidth: 720),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: <Widget>[
                  if (state.errorMessage != null) ...<Widget>[
                    ErrorBanner(message: state.errorMessage!),
                    const SizedBox(height: 16),
                  ],
                  if (summary != null)
                    Semantics(
                      key: DeviceTestUiKeys.resultsSummary,
                      container: true,
                      label:
                          '${summary.result.label}: '
                          '${summary.passed} passed, ${summary.failed} failed, '
                          '${summary.notRun} not run',
                      excludeSemantics: true,
                      child: Row(
                        children: <Widget>[
                          ReportResultBadge(result: summary.result),
                          const SizedBox(width: 12),
                          Expanded(
                            child: Text(
                              '${summary.passed} passed · '
                              '${summary.failed} failed · '
                              '${summary.notRun} not run',
                            ),
                          ),
                        ],
                      ),
                    ),
                  if (attentionRows.isEmpty) ...<Widget>[
                    const SizedBox(height: 20),
                    Text(
                      'All ${results.tests.length} tests passed.',
                      style: Theme.of(context).textTheme.headlineSmall,
                    ),
                  ] else ...<Widget>[
                    const SizedBox(height: 20),
                    for (final result in attentionRows) ...<Widget>[
                      _AttentionRow(result: result),
                      const SizedBox(height: 8),
                    ],
                  ],
                  if (results.validation.status ==
                      ReportUiValidationStatus.invalid) ...<Widget>[
                    const SizedBox(height: 16),
                    ErrorBanner(message: results.validation.message),
                  ],
                  if (state.fabricRemoved) ...<Widget>[
                    const SizedBox(height: 16),
                    const InfoBanner(
                      icon: Icons.link_off,
                      message:
                          'Fabric removed from the device for this controller.',
                    ),
                  ],
                  const SizedBox(height: 24),
                  Wrap(
                    spacing: 8,
                    runSpacing: 8,
                    children: <Widget>[
                      if (state.canRemoveFabric)
                        OutlinedButton.icon(
                          key: DeviceTestUiKeys.removeFabric,
                          onPressed: state.busy
                              ? null
                              : controller.removeDeviceFabric,
                          icon: const Icon(Icons.link_off),
                          label: const Text('Remove fabric'),
                        ),
                      OutlinedButton.icon(
                        key: DeviceTestUiKeys.shareJson,
                        onPressed:
                            reportReady && results.jsonAvailable && !state.busy
                            ? controller.shareJsonReport
                            : null,
                        icon: const Icon(Icons.data_object),
                        label: const Text('JSON'),
                      ),
                      OutlinedButton.icon(
                        key: DeviceTestUiKeys.shareMarkdown,
                        onPressed:
                            reportReady &&
                                results.markdownAvailable &&
                                !state.busy
                            ? controller.shareMarkdownReport
                            : null,
                        icon: const Icon(Icons.description_outlined),
                        label: const Text('Markdown'),
                      ),
                      FilledButton.icon(
                        key: DeviceTestUiKeys.resultsNewRun,
                        onPressed: state.busy
                            ? null
                            : () => controller.navigate(DeviceTestScreen.setup),
                        icon: const Icon(Icons.refresh),
                        label: const Text('Run again'),
                      ),
                    ],
                  ),
                ],
              ),
            ),
          ),
        ],
      ),
    );
  }
}

class _AttentionRow extends StatelessWidget {
  const _AttentionRow({required this.result});

  final TestProgressViewModel result;

  @override
  Widget build(BuildContext context) {
    return Row(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: <Widget>[
        TestStatusBadge(status: result.status),
        const SizedBox(width: 10),
        Expanded(
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: <Widget>[
              Text(
                result.title,
                style: Theme.of(context).textTheme.titleMedium,
              ),
              if (result.notes case final notes?)
                Text(notes, style: Theme.of(context).textTheme.bodySmall),
            ],
          ),
        ),
      ],
    );
  }
}
