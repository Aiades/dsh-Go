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
    final connecting = state.active && (state.phase == 'starting' || state.phase == 'connecting');
    final reconnecting = state.active && state.phase == 'reconnecting';
    final statusNotice = switch (state.reconnect) {
      final notice? when notice.isNotEmpty => (notice, colors.warning, reconnecting),
      _ when connecting => (l10n.skydiveConnectingHint, colors.textTertiary, true),
      _ => null,
    };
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
                    if (statusNotice case (final notice, final color, final shimmer)) ...[
                      FluidTextSwap(
                        value: notice,
                        child: TextShimmer(
                          notice,
                          active: shimmer,
                          exclusive: true,
                          style: theme.textTheme.bodySmall?.copyWith(color: color),
                        ),
                      ),
                      _noteGap,
                    ],
                  ],
                ),
              ),
              SmoothSize(
                duration: AppMotion.of(context, AppMotion.standard),
                alignment: AlignmentDirectional.topStart,
                curve: AppMotion.collapseCurve,
                child: AnimatedSwitcher(
                  duration: AppMotion.of(context, AppMotion.standard),
                  reverseDuration: AppMotion.of(context, AppMotion.quick),
                  switchInCurve: AppMotion.enter,
                  switchOutCurve: AppMotion.exit,
                  layoutBuilder: (current, previous) => Stack(
                    alignment: AlignmentDirectional.topCenter,
                    children: [
                      for (final old in previous) ExcludeSemantics(child: IgnorePointer(child: old)),
                      ?current,
                    ],
                  ),
                  child: state.active
                      ? Column(
                          key: const ValueKey('skydive-active-controls'),
                          crossAxisAlignment: CrossAxisAlignment.stretch,
                          children: [
                            const _LiveActions(),
                            _FollowUp(
                              controller: followUpController,
                              ready: state.phase == 'streaming' || paused,
                              paused: paused,
                            ),
                          ],
                        )
                      : _TaskComposer(
                          key: const ValueKey('skydive-idle-composer'),
                          controller: taskController,
                          voice: state.voice,
                          onStart: onStart,
                        ),
                ),
              ),
              if (!state.active) const _SessionMessages(key: ValueKey('skydive-transcript')),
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
  const _TaskComposer({super.key, required this.controller, required this.voice, required this.onStart});
  final TextEditingController controller;
  final bool voice;
  final VoidCallback? onStart;

  @override
  Widget build(BuildContext context) {
    final l10n = context.l10n;
    final hint = voice ? l10n.skydiveVoiceSubtitle : l10n.skydiveSubtitle;
    final prompts = [
      (l10n.skydivePromptBattery, l10n.skydivePromptBattery),
      (l10n.skydiveBrowser, l10n.skydivePromptBrowser),
      (l10n.skydiveVersion, l10n.skydivePromptVersion),
    ];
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
              HorizontalEdgeFade(
                child: SingleChildScrollView(
                  key: const ValueKey('skydive-prompt-strip'),
                  scrollDirection: Axis.horizontal,
                  child: Row(
                    children: [
                      for (var i = 0; i < prompts.length; i++) ...[
                        if (i > 0) const SizedBox(width: 6),
                        Tooltip(
                          message: prompts[i].$2,
                          child: CapsuleChoiceChip(
                            label: prompts[i].$1,
                            selected: value.text == prompts[i].$2,
                            onSelected: () => controller.value = TextEditingValue(
                              text: prompts[i].$2,
                              selection: TextSelection.collapsed(offset: prompts[i].$2.length),
                            ),
                          ),
                        ),
                      ],
                    ],
                  ),
                ),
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
                Pressable(
                  child: FilledButton.tonal(
                    key: const ValueKey('skydive-confirm-deny'),
                    style: _capsuleButtonStyle(compact: true),
                    onPressed: () => ctrl.resolveConfirm(false, commandId: confirm.commandId),
                    child: Text(l10n.skydiveDeny),
                  ),
                ),
                Pressable(
                  child: FilledButton(
                    key: const ValueKey('skydive-confirm-allow'),
                    style: _capsuleButtonStyle(compact: true),
                    onPressed: () => ctrl.resolveConfirm(true, commandId: confirm.commandId),
                    child: Text(l10n.skydiveApprove),
                  ),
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
    final iconDuration = AppMotion.of(context, AppMotion.quick);
    return Padding(
      padding: const EdgeInsets.only(bottom: 8),
      child: Wrap(
        spacing: 6,
        runSpacing: 4,
        children: [
          if (state.voice) ...[
            Pressable(
              child: FilledButton.tonalIcon(
                key: const ValueKey('skydive-mic-mute-button'),
                onPressed: () => ctrl.setMicMuted(!state.mic),
                style: audioStyle(state.mic),
                icon: AnimatedSwitcher(
                  duration: iconDuration,
                  switchInCurve: AppMotion.enter,
                  switchOutCurve: AppMotion.exit,
                  child: Icon(state.mic ? AppIcons.micMuted : AppIcons.voice, key: ValueKey(state.mic), size: 16),
                ),
                label: Text(state.mic ? l10n.skydiveMuted : l10n.skydiveMic),
              ),
            ),
            Pressable(
              child: FilledButton.tonalIcon(
                key: const ValueKey('skydive-speaker-mute-button'),
                onPressed: () => ctrl.setSpeakerMuted(!state.speaker),
                style: audioStyle(state.speaker),
                icon: AnimatedSwitcher(
                  duration: iconDuration,
                  switchInCurve: AppMotion.enter,
                  switchOutCurve: AppMotion.exit,
                  child: Opacity(
                    key: ValueKey(state.speaker),
                    opacity: state.speaker ? 0.55 : 1,
                    child: const Icon(AppIcons.readAloud, size: 16),
                  ),
                ),
                label: Text(state.speaker ? l10n.skydiveSpeakerOff : l10n.skydiveSpeakerOn),
              ),
            ),
            Pressable(
              child: FilledButton.tonalIcon(
                key: const ValueKey('skydive-audio-clear-button'),
                onPressed: ctrl.sendAudioClear,
                style: _capsuleButtonStyle(compact: true),
                icon: const Icon(AppIcons.stop, size: 15),
                label: Text(l10n.skydiveInterrupt),
              ),
            ),
          ],
          if (state.count > 0)
            FluidFadeIn(
              child: Pressable(
                child: FilledButton.tonalIcon(
                  key: const ValueKey('skydive-clear-annotations-button'),
                  onPressed: ctrl.clearAnnotations,
                  style: _capsuleButtonStyle(compact: true),
                  icon: const Icon(AppIcons.clearAll, size: 16),
                  label: Text(l10n.skydiveClearDrawings(state.count)),
                ),
              ),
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
          builder: (context, value, _) {
            final canSend = widget.ready && !_sending && value.text.trim().isNotEmpty;
            return Pressable(
              enabled: canSend,
              child: IconButton.filled(
                key: const ValueKey('skydive-send'),
                tooltip: l10n.commonSend,
                onPressed: canSend ? _send : null,
                icon: const Icon(AppIcons.send),
              ),
            );
          },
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
