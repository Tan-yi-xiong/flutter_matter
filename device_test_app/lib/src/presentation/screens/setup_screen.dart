import 'dart:async';

import 'package:flutter/material.dart';

import '../../domain/domain.dart';
import '../setup_validator.dart';
import '../ui_controller.dart';
import '../ui_keys.dart';
import '../ui_models.dart';
import '../widgets.dart';

class SetupScreen extends StatefulWidget {
  const SetupScreen({
    super.key,
    required this.controller,
    required this.state,
    required this.resetGeneration,
  });

  final DeviceTestUiController controller;
  final DeviceTestUiState state;
  final int resetGeneration;

  @override
  State<SetupScreen> createState() => SetupScreenState();
}

class SetupScreenState extends State<SetupScreen> {
  final TextEditingController _setupCodeController = TextEditingController();
  final TextEditingController _wifiSsidController = TextEditingController();
  final TextEditingController _wifiPasswordController = TextEditingController();

  bool _prefillLoaded = false;
  bool _submitting = false;
  bool _submitted = false;
  String? _actionError;
  Map<SetupField, String> _errors = const <SetupField, String>{};

  @override
  void initState() {
    super.initState();
    unawaited(_loadWifiPrefill());
  }

  @override
  void didUpdateWidget(covariant SetupScreen oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.resetGeneration != widget.resetGeneration) {
      setState(() {
        _submitted = false;
        _submitting = false;
        _actionError = null;
        _errors = const <SetupField, String>{};
      });
    }
  }

  @override
  void dispose() {
    _setupCodeController.dispose();
    _wifiSsidController.dispose();
    _wifiPasswordController.dispose();
    super.dispose();
  }

  Future<void> _loadWifiPrefill() async {
    try {
      final prefill = await widget.controller.loadWifiSetupPrefill();
      if (!mounted) {
        return;
      }
      setState(() {
        _prefillLoaded = true;
        if (_wifiSsidController.text.trim().isEmpty &&
            prefill.currentSsid != null) {
          _wifiSsidController.text = prefill.currentSsid!;
        }
        if (_wifiPasswordController.text.isEmpty) {
          _wifiPasswordController.text = prefill.password;
        }
      });
    } on Object {
      if (mounted) {
        setState(() => _prefillLoaded = true);
      }
    }
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final busy = widget.state.busy || _submitting;
    final controllerReady = widget.state.controllerInfo?.isReady == true;
    final blockingChecks = widget.state.preflightChecks
        .where((check) => check.isBlocking)
        .toList(growable: false);
    final visibleError = _actionError ?? widget.state.errorMessage;

    return DeviceTestPage(
      screenKey: DeviceTestUiKeys.setupScreen,
      title: 'Flutter Matter Device Test',
      child: Column(
        children: <Widget>[
          if (!_prefillLoaded || !controllerReady)
            const LinearProgressIndicator(minHeight: 2),
          Expanded(
            child: SingleChildScrollView(
              padding: const EdgeInsets.all(16),
              child: Center(
                child: ConstrainedBox(
                  constraints: const BoxConstraints(maxWidth: 720),
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.stretch,
                    children: <Widget>[
                      TextField(
                        key: DeviceTestUiKeys.setupCode,
                        controller: _setupCodeController,
                        enabled: !busy,
                        obscureText: false,
                        autocorrect: false,
                        enableSuggestions: false,
                        textInputAction: TextInputAction.next,
                        decoration: _fieldDecoration(
                          label: 'Matter setup code',
                          hint: 'QR payload or manual pairing code',
                          field: SetupField.setupCode,
                        ),
                        onChanged: (_) => _clearError(SetupField.setupCode),
                      ),
                      const SizedBox(height: 12),
                      TextField(
                        key: DeviceTestUiKeys.wifiSsid,
                        controller: _wifiSsidController,
                        enabled: !busy,
                        obscureText: false,
                        textInputAction: TextInputAction.next,
                        decoration: _fieldDecoration(
                          label: 'Wi-Fi SSID',
                          field: SetupField.networkCredentials,
                        ),
                        onChanged: (_) =>
                            _clearError(SetupField.networkCredentials),
                      ),
                      const SizedBox(height: 12),
                      TextField(
                        key: DeviceTestUiKeys.wifiPassword,
                        controller: _wifiPasswordController,
                        enabled: !busy,
                        obscureText: false,
                        autocorrect: false,
                        enableSuggestions: false,
                        textInputAction: TextInputAction.done,
                        decoration: _fieldDecoration(
                          label: 'Wi-Fi password',
                          hint: 'Leave empty for an open network',
                        ),
                        onChanged: (_) =>
                            _clearError(SetupField.networkCredentials),
                        onSubmitted: (_) => _submit(),
                      ),
                      if (blockingChecks.isNotEmpty) ...<Widget>[
                        const SizedBox(height: 12),
                        ErrorBanner(
                          message:
                              'Resolve environment checks before starting: '
                              '${blockingChecks.map((check) => check.id).join(', ')}.',
                        ),
                      ],
                      if (_submitted && _errors.isNotEmpty) ...<Widget>[
                        const SizedBox(height: 12),
                        const ErrorBanner(
                          message: 'Check the required fields.',
                        ),
                      ],
                      if (visibleError != null) ...<Widget>[
                        const SizedBox(height: 12),
                        ErrorBanner(message: visibleError),
                      ],
                      const SizedBox(height: 24),
                      Text(
                        'Full profile',
                        textAlign: TextAlign.center,
                        style: theme.textTheme.bodySmall,
                      ),
                    ],
                  ),
                ),
              ),
            ),
          ),
          Padding(
            padding: const EdgeInsets.fromLTRB(16, 8, 16, 16),
            child: ConstrainedBox(
              constraints: const BoxConstraints(maxWidth: 720),
              child: SizedBox(
                width: double.infinity,
                child: FilledButton.icon(
                  key: DeviceTestUiKeys.startRun,
                  onPressed: busy || !controllerReady || !_prefillLoaded
                      ? null
                      : _submit,
                  icon: const Icon(Icons.play_circle_outline),
                  label: Text(_submitting ? 'Starting…' : 'Start'),
                ),
              ),
            ),
          ),
        ],
      ),
    );
  }

  InputDecoration _fieldDecoration({
    required String label,
    SetupField? field,
    String? hint,
  }) {
    return InputDecoration(
      labelText: label,
      hintText: hint,
      errorText: field == null ? null : _errors[field],
      border: const OutlineInputBorder(),
    );
  }

  void _clearError(SetupField field) {
    if (!_errors.containsKey(field)) {
      return;
    }
    setState(() {
      _errors = Map<SetupField, String>.of(_errors)..remove(field);
    });
  }

  Future<void> _submit() async {
    if (_submitting || widget.state.busy) {
      return;
    }
    FocusManager.instance.primaryFocus?.unfocus();
    final controllerInfo = widget.state.controllerInfo;
    final draft = DeviceTestSetupDraft(
      setupCode: _setupCodeController.text,
      wifiSsid: _wifiSsidController.text,
      wifiPassword: _wifiPasswordController.text,
      profile: TestProfile.full,
    );

    final validation = DeviceTestSetupValidator.validate(
      draft: draft,
      controller: controllerInfo,
      preflightChecks: widget.state.preflightChecks,
    );
    setState(() {
      _submitted = true;
      _errors = validation.errors;
      _actionError = null;
    });
    if (!validation.isValid || controllerInfo == null) {
      return;
    }

    setState(() => _submitting = true);
    try {
      await widget.controller.startRun(
        DeviceTestSetupRequest(
          controller: controllerInfo,
          setupCode: draft.setupCode.trim(),
          wifiSsid: draft.wifiSsid.trim(),
          wifiPassword: draft.wifiPassword,
          profile: TestProfile.full,
        ),
      );
    } on Object {
      if (mounted) {
        setState(() => _actionError = 'The Run could not be started.');
      }
    } finally {
      if (mounted) {
        setState(() => _submitting = false);
      }
    }
  }
}
