import 'package:flutter/material.dart';
import 'package:collection/collection.dart';

import '../dialogs.dart';
import '../ui_controller.dart';
import '../ui_keys.dart';
import '../ui_models.dart';
import '../widgets.dart';

class RunnerScreen extends StatelessWidget {
  const RunnerScreen({
    super.key,
    required this.controller,
    required this.state,
  });

  final DeviceTestUiController controller;
  final DeviceTestUiState state;

  @override
  Widget build(BuildContext context) {
    final activeRun = state.activeRun;
    if (activeRun == null) {
      return DeviceTestPage(
        screenKey: DeviceTestUiKeys.runnerScreen,
        title: 'Testing',
        child: Center(
          child: FilledButton(
            onPressed: () => controller.navigate(DeviceTestScreen.setup),
            child: const Text('Back to setup'),
          ),
        ),
      );
    }

    final currentTest = activeRun.currentTestId;
    final currentResult = currentTest == null
        ? null
        : activeRun.tests
              .where((result) => result.testId == currentTest)
              .firstOrNull;
    final elapsed = activeRun.currentElapsed;
    final timeout = activeRun.currentTimeout;

    return DeviceTestPage(
      screenKey: DeviceTestUiKeys.runnerScreen,
      title: 'Testing',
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
                  if (state.prompt case final prompt?) ...<Widget>[
                    _PromptCard(
                      controller: controller,
                      prompt: prompt,
                      busy: state.busy,
                    ),
                    const SizedBox(height: 16),
                  ],
                  Semantics(
                    label:
                        'Run progress: '
                        '${(activeRun.progress * 100).round()} percent',
                    value: '${(activeRun.progress * 100).round()} percent',
                    child: LinearProgressIndicator(
                      key: DeviceTestUiKeys.runProgress,
                      value: activeRun.progress,
                    ),
                  ),
                  const SizedBox(height: 10),
                  Row(
                    children: <Widget>[
                      Expanded(
                        child: Text(
                          activeRun.phase.label,
                          style: Theme.of(context).textTheme.titleMedium,
                        ),
                      ),
                      Text(
                        '${activeRun.completedCount} / ${activeRun.totalCount}',
                      ),
                    ],
                  ),
                  const SizedBox(height: 24),
                  Text(
                    currentTest?.title ?? 'Finishing',
                    key: DeviceTestUiKeys.currentInstruction,
                    style: Theme.of(context).textTheme.headlineSmall,
                  ),
                  if (currentTest != null) ...<Widget>[
                    const SizedBox(height: 8),
                    Wrap(
                      spacing: 8,
                      runSpacing: 8,
                      children: <Widget>[
                        PriorityBadge(priority: currentTest.priority),
                        if (currentResult != null)
                          TestStatusBadge(status: currentResult.status),
                      ],
                    ),
                  ],
                  if (elapsed != null || timeout != null) ...<Widget>[
                    const SizedBox(height: 16),
                    Text(
                      <String>[
                        if (elapsed != null)
                          'Elapsed ${formatDuration(elapsed)}',
                        if (timeout != null)
                          'Timeout ${formatDuration(timeout)}',
                      ].join(' · '),
                      style: Theme.of(context).textTheme.bodySmall,
                    ),
                  ],
                  if (activeRun.isTerminal &&
                      state.results != null) ...<Widget>[
                    const SizedBox(height: 24),
                    FilledButton(
                      onPressed: () =>
                          controller.navigate(DeviceTestScreen.results),
                      child: const Text('View result'),
                    ),
                  ],
                ],
              ),
            ),
          ),
        ],
      ),
    );
  }
}

class _PromptCard extends StatelessWidget {
  const _PromptCard({
    required this.controller,
    required this.prompt,
    required this.busy,
  });

  final DeviceTestUiController controller;
  final RunnerPromptViewModel prompt;
  final bool busy;

  @override
  Widget build(BuildContext context) {
    return Semantics(
      key: DeviceTestUiKeys.promptCard,
      container: true,
      liveRegion: true,
      label: '${prompt.title}. ${prompt.instructions}',
      child: PresentationCard(
        title: prompt.title,
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: <Widget>[
            Text(prompt.instructions),
            const SizedBox(height: 12),
            RequiredActorBadge(actor: prompt.requiredActor),
            const SizedBox(height: 12),
            Wrap(
              spacing: 8,
              runSpacing: 8,
              children: <Widget>[
                FilledButton(
                  key: DeviceTestUiKeys.promptConfirm,
                  onPressed: busy ? null : controller.confirmPrompt,
                  child: Text(prompt.confirmLabel),
                ),
                if (prompt.canSkip)
                  TextButton(
                    key: DeviceTestUiKeys.promptSkip,
                    onPressed: busy
                        ? null
                        : () => _resolveWithReason(
                            context,
                            title: 'Skip this test?',
                            actionLabel: 'Skip',
                            fieldKey: DeviceTestUiKeys.skipReasonField,
                            resolve: controller.skipPrompt,
                          ),
                    child: const Text('Skip'),
                  ),
                TextButton(
                  key: DeviceTestUiKeys.promptFail,
                  onPressed: busy
                      ? null
                      : () => _resolveWithReason(
                          context,
                          title: 'Fail this test?',
                          actionLabel: 'Fail',
                          fieldKey: DeviceTestUiKeys.failReasonField,
                          resolve: controller.failPrompt,
                        ),
                  child: const Text('Fail'),
                ),
              ],
            ),
          ],
        ),
      ),
    );
  }

  Future<void> _resolveWithReason(
    BuildContext context, {
    required String title,
    required String actionLabel,
    required Key fieldKey,
    required Future<void> Function(String reason) resolve,
  }) async {
    final reason = await showReasonDialog(
      context: context,
      title: title,
      actionLabel: actionLabel,
      fieldKey: fieldKey,
    );
    if (reason == null || !context.mounted) {
      return;
    }
    await resolve(reason);
  }
}
