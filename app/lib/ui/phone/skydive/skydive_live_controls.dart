part of 'skydive_lab_page.dart';

String _sessionError(L10n l10n, String error) => switch (error) {
  'skydive_send_failed' => l10n.skydiveSendFailed,
  'skydive_stop_failed' => l10n.skydiveStopFailed,
  'skydive_handoff_failed' => l10n.skydiveHandoffFailed,
  _ => error,
};

class _StopButton extends ConsumerStatefulWidget {
  const _StopButton();

  @override
  ConsumerState<_StopButton> createState() => _StopButtonState();
}

class _StopButtonState extends ConsumerState<_StopButton> {
  bool _stopping = false;

  Future<void> _stop() async {
    setState(() => _stopping = true);
    try {
      final stopped = await ref.read(skydiveStateProvider.notifier).stopSession();
      if (mounted && !stopped) {
        final error = ref.read(skydiveStateProvider).lastError ?? 'skydive_stop_failed';
        showBriefNotice(context, _sessionError(context.l10n, error));
      }
    } finally {
      if (mounted) setState(() => _stopping = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    final colors = DshColors.of(context);
    return Pressable(
      enabled: !_stopping,
      child: FilledButton.tonalIcon(
        key: const ValueKey('skydive-stop-button'),
        onPressed: _stopping ? null : _stop,
        style: _capsuleButtonStyle(
          compact: true,
          backgroundColor: colors.dangerContainer,
          foregroundColor: colors.onDangerContainer,
        ),
        icon: const Icon(AppIcons.stopGenerating, size: 16),
        label: Text(_stopping ? context.l10n.commonStopping : context.l10n.commonStop),
      ),
    );
  }
}

class _LiveControlSection extends ConsumerWidget {
  const _LiveControlSection({
    required this.taskController,
    required this.followUpController,
    required this.onStart,
    required this.onPickMode,
  });

  final TextEditingController taskController;
  final TextEditingController followUpController;
  final VoidCallback? onStart;
  final VoidCallback onPickMode;

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final state = ref.watch(
      skydiveStateProvider.select(
        (s) => (
          active: s.sessionActive,
          phase: s.phase,
          voice: s.voiceEnabled,
          liveVoice: s.activeVoiceEnabled,
          micMuted: s.micMuted,
          mode: s.captureMode,
          native: s.nativeStatus,
          reconnect: s.reconnectNotice,
          confirm: s.pendingConfirm,
          safety: s.safetyAlert,
          error: s.lastError,
          stop: s.lastStopReason,
        ),
      ),
    );
    final background = ref.watch(phoneProvider.select((s) => s.status.background));
    final native = state.native;
    final l10n = context.l10n;
    final (privileged, mode) = _privilegedControl(native, background, l10n);
    final colors = DshColors.of(context);
    final theme = Theme.of(context);
    final (tone, label) = switch (state.phase) {
      'starting' || 'connecting' => (StatusTone.busy, l10n.skydiveConnecting),
      'reconnecting' => (StatusTone.warn, l10n.skydiveReconnecting),
      'streaming' when state.confirm != null => (StatusTone.warn, l10n.skydiveApproval),
      'streaming' => (StatusTone.ok, state.liveVoice ? l10n.skydiveVoiceActive : l10n.commonRunning),
      'paused_safety' => (StatusTone.warn, l10n.skydivePaused),
      'stopping' => (StatusTone.busy, l10n.commonStopping),
      _ => (StatusTone.idle, l10n.commonRunning),
    };
    final paused = state.phase == 'paused_safety';
    return ListPageCard(
      children: [
        ListPageRow(
          key: const ValueKey('skydive-capture-mode-row'),
          titleStyle: theme.textTheme.titleSmall,
          title: _captureModeShortLabel(context, state.mode),
          titleMaxLines: 2,
          subtitle: state.active
              ? state.liveVoice && !state.micMuted
                    ? l10n.skydiveVoiceSharing
                    : l10n.skydiveSharing
              : switch (state.mode) {
                  SkydiveCaptureMode.backgroundVirtual =>
                    privileged ? l10n.skydivePrivateScreen(mode) : l10n.skydiveSetUpScreen,
                  SkydiveCaptureMode.mainPrivileged => l10n.skydiveMainChoiceHint,
                  SkydiveCaptureMode.mainA11y =>
                    native.a11yConnected ? l10n.skydiveAccessReady : l10n.skydiveAccessUnavailable,
                },
          subtitleMaxLines: 3,
          onTap: state.active ? null : onPickMode,
          trailing: state.active ? StatusChip(tone: tone, label: label) : null,
        ),
        Padding(
          padding: const EdgeInsets.fromLTRB(16, 0, 16, 12),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              if (state.active) const _SessionMessages(key: ValueKey('skydive-transcript')),
              // Keep the frequently changing transcript outside the size animation.
              SmoothSize(
                duration: AppMotion.of(
                  context,
                  state.confirm != null || state.safety != null ? AppMotion.standard : AppMotion.quick,
                ),
                alignment: AlignmentDirectional.topStart,
                curve: AppMotion.collapseCurve,
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.stretch,
                  children: [
                    if (state.safety case final alert?) ...[
                      PhoneNote(
                        tone: NoteTone.danger,
                        title: paused ? l10n.skydiveSafety(alert.code) : l10n.skydiveBlocked(alert.code),
                        text: [
                          alert.reason,
                          if (alert.packageName case final pkg? when pkg.isNotEmpty) pkg,
                        ].join(' · '),
                        margin: EdgeInsets.zero,
                        action: state.active && alert.canHandoff
                            ? FixButton(
                                label: l10n.skydiveHandoff,
                                onPressed: ref.read(skydiveStateProvider.notifier).handoffToMain,
                              )
                            : null,
                      ),
                      _noteGap,
                    ],
                    if (state.confirm case final confirm?) ...[FluidFadeIn(child: _ConfirmCard(confirm)), _noteGap],
                    if (state.reconnect case final notice? when notice.isNotEmpty) ...[
                      Text(notice, style: theme.textTheme.bodySmall?.copyWith(color: colors.warning)),
                      _noteGap,
                    ],
                  ],
                ),
              ),
              if (!state.active) _TaskComposer(controller: taskController, voice: state.voice, onStart: onStart),
              if (!state.active) const _SessionMessages(key: ValueKey('skydive-transcript')),
              if (state.active) ...[
                const _LiveActions(),
                _FollowUp(controller: followUpController, ready: state.phase == 'streaming' || paused, paused: paused),
              ],
              if (state.error case final error? when error.isNotEmpty) ...[
                _noteGap,
                Text(_sessionError(l10n, error), style: theme.textTheme.bodySmall?.copyWith(color: colors.danger)),
              ],
              if (state.stop case final reason? when !state.active && reason.isNotEmpty) ...[
                _noteGap,
                Text(
                  l10n.skydiveLastStop(reason),
                  style: theme.textTheme.bodySmall?.copyWith(color: colors.textTertiary),
                ),
              ],
              if (state.active || state.stop != null) const _Metrics(),
            ],
          ),
        ),
      ],
    );
  }
}

class _TaskComposer extends StatelessWidget {
  const _TaskComposer({required this.controller, required this.voice, required this.onStart});
  final TextEditingController controller;
  final bool voice;
  final VoidCallback? onStart;

  @override
  Widget build(BuildContext context) {
    final l10n = context.l10n;
    final hint = voice ? l10n.skydiveVoiceSubtitle : l10n.skydiveSubtitle;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        _SoftField(
          controller: controller,
          hintText: voice ? l10n.skydiveVoiceHintText : l10n.skydiveTaskHint,
          minLines: 2,
          maxLines: 4,
        ),
        const SizedBox(height: 8),
        ValueListenableBuilder(
          valueListenable: controller,
          builder: (context, value, _) => Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              Wrap(
                spacing: 6,
                runSpacing: 6,
                children: [
                  for (final (label, prompt) in [
                    (l10n.skydivePromptBattery, l10n.skydivePromptBattery),
                    (l10n.skydiveBrowser, l10n.skydivePromptBrowser),
                    (l10n.skydiveVersion, l10n.skydivePromptVersion),
                  ])
                    Tooltip(
                      message: prompt,
                      child: CapsuleChoiceChip(
                        label: label,
                        selected: value.text == prompt,
                        onSelected: () => controller.value = TextEditingValue(
                          text: prompt,
                          selection: TextSelection.collapsed(offset: prompt.length),
                        ),
                      ),
                    ),
                ],
              ),
              const SizedBox(height: 10),
              Pressable(
                enabled: onStart != null && (voice || value.text.trim().isNotEmpty),
                child: FilledButton.icon(
                  key: const ValueKey('skydive-start-button'),
                  onPressed: voice || value.text.trim().isNotEmpty ? onStart : null,
                  style: _capsuleButtonStyle(),
                  icon: AnimatedSwitcher(
                    duration: AppMotion.of(context, AppMotion.quick),
                    switchInCurve: AppMotion.enter,
                    switchOutCurve: AppMotion.exit,
                    child: Icon(voice ? AppIcons.voice : AppIcons.play, key: ValueKey(voice), size: 18),
                  ),
                  label: Text(voice ? l10n.skydiveStartVoice : l10n.skydiveStart),
                ),
              ),
            ],
          ),
        ),
        const SizedBox(height: 6),
        Center(
          child: FluidTextSwap(
            value: hint,
            child: Text(
              hint,
              textAlign: TextAlign.center,
              style: Theme.of(context).textTheme.bodySmall?.copyWith(color: DshColors.of(context).textTertiary),
            ),
          ),
        ),
      ],
    );
  }
}

class _ConfirmCard extends ConsumerWidget {
  const _ConfirmCard(this.confirm);
  final SkydivePendingConfirm confirm;

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final theme = Theme.of(context);
    final scheme = theme.colorScheme;
    final l10n = context.l10n;
    final ctrl = ref.read(skydiveStateProvider.notifier);
    return Semantics(
      liveRegion: true,
      child: Container(
        key: const ValueKey('skydive-confirm-card'),
        padding: const EdgeInsets.all(12),
        decoration: ShapeDecoration(
          color: scheme.primaryContainer.withValues(alpha: 0.35),
          shape: RoundedSuperellipseBorder(borderRadius: AppShape.radiusMd),
        ),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            Text(l10n.skydiveWaiting, style: theme.textTheme.labelMedium?.copyWith(color: scheme.primary)),
            const SizedBox(height: 4),
            Text(confirm.prompt, style: theme.textTheme.bodyMedium),
            const SizedBox(height: 8),
            Wrap(
              alignment: WrapAlignment.end,
              spacing: 8,
              children: [
                FilledButton.tonal(
                  key: const ValueKey('skydive-confirm-deny'),
                  style: _capsuleButtonStyle(compact: true),
                  onPressed: () => ctrl.resolveConfirm(false, commandId: confirm.commandId),
                  child: Text(l10n.skydiveDeny),
                ),
                FilledButton(
                  key: const ValueKey('skydive-confirm-allow'),
                  style: _capsuleButtonStyle(compact: true),
                  onPressed: () => ctrl.resolveConfirm(true, commandId: confirm.commandId),
                  child: Text(l10n.skydiveApprove),
                ),
              ],
            ),
          ],
        ),
      ),
    );
  }
}

class _LiveActions extends ConsumerWidget {
  const _LiveActions();

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final state = ref.watch(
      skydiveStateProvider.select(
        (s) => (voice: s.activeVoiceEnabled, mic: s.micMuted, speaker: s.speakerMuted, count: s.drawingCount),
      ),
    );
    if (!state.voice && state.count == 0) return const SizedBox.shrink();
    final ctrl = ref.read(skydiveStateProvider.notifier);
    final l10n = context.l10n;
    final colors = DshColors.of(context);
    ButtonStyle audioStyle(bool muted) => _capsuleButtonStyle(
      compact: true,
      backgroundColor: muted ? colors.warningContainer : null,
      foregroundColor: muted ? colors.onWarningContainer : null,
    );
    return Padding(
      padding: const EdgeInsets.only(bottom: 8),
      child: Wrap(
        spacing: 6,
        runSpacing: 4,
        children: [
          if (state.voice) ...[
            FilledButton.tonalIcon(
              key: const ValueKey('skydive-mic-mute-button'),
              onPressed: () => ctrl.setMicMuted(!state.mic),
              style: audioStyle(state.mic),
              icon: Icon(state.mic ? AppIcons.micMuted : AppIcons.voice, size: 16),
              label: Text(state.mic ? l10n.skydiveMuted : l10n.skydiveMic),
            ),
            FilledButton.tonalIcon(
              key: const ValueKey('skydive-speaker-mute-button'),
              onPressed: () => ctrl.setSpeakerMuted(!state.speaker),
              style: audioStyle(state.speaker),
              icon: const Icon(AppIcons.readAloud, size: 16),
              label: Text(state.speaker ? l10n.skydiveSpeakerOff : l10n.skydiveSpeakerOn),
            ),
            FilledButton.tonalIcon(
              key: const ValueKey('skydive-audio-clear-button'),
              onPressed: ctrl.sendAudioClear,
              style: _capsuleButtonStyle(compact: true),
              icon: const Icon(AppIcons.stop, size: 15),
              label: Text(l10n.skydiveInterrupt),
            ),
          ],
          if (state.count > 0)
            FilledButton.tonalIcon(
              key: const ValueKey('skydive-clear-annotations-button'),
              onPressed: ctrl.clearAnnotations,
              style: _capsuleButtonStyle(compact: true),
              icon: const Icon(AppIcons.clearAll, size: 16),
              label: Text(l10n.skydiveClearDrawings(state.count)),
            ),
        ],
      ),
    );
  }
}

class _FollowUp extends ConsumerStatefulWidget {
  const _FollowUp({required this.controller, required this.ready, required this.paused});

  final TextEditingController controller;
  final bool ready;
  final bool paused;

  @override
  ConsumerState<_FollowUp> createState() => _FollowUpState();
}

class _FollowUpState extends ConsumerState<_FollowUp> {
  bool _sending = false;

  Future<void> _send() async {
    final draft = widget.controller.text;
    if (!widget.ready || _sending || draft.trim().isEmpty) return;
    setState(() => _sending = true);
    try {
      final sent = await ref.read(skydiveStateProvider.notifier).sendInstruction(draft.trim());
      if (!mounted) return;
      if (!sent) {
        showBriefNotice(
          context,
          _sessionError(context.l10n, ref.read(skydiveStateProvider).lastError ?? 'skydive_send_failed'),
        );
      } else if (widget.controller.text == draft) {
        widget.controller.clear();
      }
    } finally {
      if (mounted) setState(() => _sending = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    final l10n = context.l10n;
    return Row(
      children: [
        Expanded(
          child: _SoftField(
            controller: widget.controller,
            hintText: widget.paused
                ? l10n.skydiveResume
                : widget.ready
                ? l10n.skydiveFollowUp
                : l10n.skydiveDraft,
            textInputAction: TextInputAction.send,
            onSubmitted: (_) => _send(),
          ),
        ),
        const SizedBox(width: 8),
        ValueListenableBuilder(
          valueListenable: widget.controller,
          builder: (context, value, _) => IconButton.filled(
            key: const ValueKey('skydive-send'),
            tooltip: l10n.commonSend,
            onPressed: widget.ready && !_sending && value.text.trim().isNotEmpty ? _send : null,
            icon: const Icon(AppIcons.send),
          ),
        ),
      ],
    );
  }
}

class _Metrics extends ConsumerWidget {
  const _Metrics();

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final state = ref.watch(
      skydiveStateProvider.select((s) => (active: s.sessionActive, t: s.telemetry, native: s.nativeStatus)),
    );
    final t = state.t;
    final native = state.native;
    final l10n = context.l10n;
    final metrics = [
      if (state.active && t.fps > 0) '${t.fps.toStringAsFixed(1)} fps',
      if (t.width > 0 && t.height > 0)
        '${t.width}×${t.height}'
      else if (native.recommendedStreamWidth > 0 && native.recommendedStreamHeight > 0)
        '${native.recommendedStreamWidth}×${native.recommendedStreamHeight}',
      if (t.framesSent > 0) l10n.skydiveFrames(t.framesSent),
      if (t.rttMs != null) 'RTT ${t.rttMs!.toStringAsFixed(0)} ms',
    ].join(' · ');
    final lines = [
      if (metrics.isNotEmpty) metrics,
      if (t.topPackage case final name? when name.isNotEmpty) l10n.skydiveForeground(name),
    ];
    if (lines.isEmpty) return const SizedBox.shrink();
    return Padding(
      padding: const EdgeInsets.only(top: 8),
      child: Text(
        lines.join('\n'),
        textAlign: TextAlign.center,
        style: AppType.tabular(
          Theme.of(context).textTheme.labelSmall!.copyWith(color: DshColors.of(context).textTertiary),
        ),
      ),
    );
  }
}
