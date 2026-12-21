import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../../../feel/feel.dart';
import '../../../l10n/l10n.dart';
import '../../../state/phone_overlay_prefs.dart';
import '../../../state/phone_state.dart';
import '../../../state/skydive_state.dart';
import '../../common/app_sheet.dart';
import '../../common/brief_notice.dart';
import '../../common/capsule_chip.dart';
import '../../common/edge_fade.dart';
import '../../common/expand_reveal.dart';
import '../../common/fluid_bits.dart';
import '../../common/list_page_row.dart';
import '../../common/pressable.dart';
import '../../common/scroll_edge_fade.dart';
import '../../common/segmented_pill.dart';
import '../../common/smooth_size.dart';
import '../../common/status_chip.dart';
import '../../common/text_shimmer.dart';
import '../../shell/page_frame.dart';
import '../../theme/app_icons.dart';
import '../../theme/theme.dart';
import '../dnd_mode_page.dart';
import '../phone_widgets.dart';

part 'skydive_live_controls.dart';
part 'skydive_transcript.dart';

const _sectionGap = SizedBox(height: 16);
const _cardGap = SizedBox(height: 12);
const _noteGap = SizedBox(height: 8);
const _noteMargin = EdgeInsets.symmetric(horizontal: 16);

/// Skydive 实时视觉与语音控屏实验页（Android 专属，遵循 dsh-Go 雾蓝玻璃设计语言）。
class SkydiveLabPage extends ConsumerStatefulWidget {
  const SkydiveLabPage({super.key});

  @override
  ConsumerState<SkydiveLabPage> createState() => _SkydiveLabPageState();
}

class _SkydiveLabPageState extends ConsumerState<SkydiveLabPage> {
  final _taskController = TextEditingController();
  final _initialPkgController = TextEditingController();
  final _followUpController = TextEditingController();
  late final AppLifecycleListener _lifecycle;
  SkydiveController get _ctrl => ref.read(skydiveStateProvider.notifier);

  @override
  void initState() {
    super.initState();
    _lifecycle = AppLifecycleListener(onResume: _refreshAll);
    WidgetsBinding.instance.addPostFrameCallback((_) => unawaited(_refreshAll()));
  }

  @override
  void dispose() {
    _lifecycle.dispose();
    _taskController.dispose();
    _initialPkgController.dispose();
    _followUpController.dispose();
    super.dispose();
  }

  Future<void> _refreshAll() async {
    if (!mounted) return;
    await Future.wait([_ctrl.refreshStatus(), ref.read(phoneProvider.notifier).refreshStatus()]);
  }

  Future<void> _startBrowserLogin() async {
    await _ctrl.startBrowserLogin();
  }

  Future<void> _copyAuthorizeUrl() async {
    final session = _ctrl.ensurePendingSession();
    await Clipboard.setData(ClipboardData(text: session.authorizeUrl));
    if (mounted) showBriefNotice(context, context.l10n.skydiveCopySuccess);
  }

  Future<void> _showAccountSheet() async {
    final action = await showAppSheet<_AccountAction>(
      context,
      builder: (_) => Consumer(
        builder: (sheet, sheetRef, _) {
          final creds = sheetRef.watch(skydiveStateProvider.select((s) => s.credentials));
          return SafeArea(
            top: false,
            child: Column(
              mainAxisSize: MainAxisSize.min,
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: [
                SheetHeader(context.l10n.skydiveAccount),
                if (creds != null)
                  Padding(
                    padding: const EdgeInsets.fromLTRB(kSheetGutter + 4, 0, kSheetGutter + 4, 8),
                    child: Text(
                      '${creds.email ?? creds.accountId} · ${creds.planLabel}',
                      style: Theme.of(sheet).textTheme.bodySmall?.copyWith(color: DshColors.of(sheet).textTertiary),
                    ),
                  ),
                SheetGroup(
                  children: [
                    ListPageRow(
                      icon: AppIcons.browser,
                      title: context.l10n.skydiveLoginAgain,
                      subtitle: context.l10n.skydiveLoginAgainHint,
                      onTap: () => Navigator.pop(sheet, _AccountAction.browserLogin),
                    ),
                    ListPageRow(
                      icon: AppIcons.paste,
                      title: context.l10n.skydivePasteCallback,
                      subtitle: context.l10n.skydivePasteCallbackHint,
                      onTap: () => Navigator.pop(sheet, _AccountAction.pasteCallback),
                    ),
                    ListPageRow(
                      icon: AppIcons.copy,
                      title: context.l10n.skydiveCopyAuth,
                      subtitle: context.l10n.skydiveCopyAuthHint,
                      onTap: () => Navigator.pop(sheet, _AccountAction.copyAuthUrl),
                    ),
                  ],
                ),
                SheetGroup(
                  children: [
                    ListPageRow(
                      icon: AppIcons.logout,
                      title: context.l10n.commonSignOut,
                      danger: true,
                      chevron: false,
                      onTap: () => Navigator.pop(sheet, _AccountAction.logout),
                    ),
                  ],
                ),
                const SizedBox(height: 12),
              ],
            ),
          );
        },
      ),
    );
    if (!mounted || action == null) return;
    switch (action) {
      case _AccountAction.browserLogin:
        await _startBrowserLogin();
      case _AccountAction.pasteCallback:
        await _openPasteCallbackSheet();
      case _AccountAction.copyAuthUrl:
        await _copyAuthorizeUrl();
      case _AccountAction.logout:
        await _ctrl.logout();
        if (mounted) showBriefNotice(context, context.l10n.skydiveLoggedOut);
    }
  }

  Future<void> _openPasteCallbackSheet() async {
    final session = _ctrl.ensurePendingSession();
    final submittedUrl = await showAppSheet<String>(
      context,
      isScrollControlled: true,
      builder: (_) => _PasteCallbackSheet(authorizeUrl: session.authorizeUrl),
    );
    if (submittedUrl != null && mounted) {
      final ok = await _ctrl.completeManualCallback(submittedUrl);
      if (mounted) {
        showBriefNotice(
          context,
          ok
              ? context.l10n.skydiveLoginOk
              : (ref.read(skydiveStateProvider).authNotice ?? context.l10n.skydiveLoginFailed),
        );
      }
    }
  }

  Future<void> _pickCaptureMode() async {
    final state = ref.read(skydiveStateProvider);
    final phoneBg = ref.read(phoneProvider).status.background;
    final native = state.nativeStatus;
    final (privReady, privMode) = _privilegedControl(native, phoneBg, context.l10n);

    final result = await showAppSheet<_ModeSheetResult>(
      context,
      builder: (sheet) {
        final scheme = Theme.of(sheet).colorScheme;
        Widget modeRow({required SkydiveCaptureMode mode, required String title, required String subtitle}) {
          final selected = state.captureMode == mode;
          return ListPageRow(
            title: title,
            subtitle: subtitle,
            subtitleMaxLines: 2,
            trailing: selected ? Icon(AppIcons.selected, size: 20, color: scheme.primary) : null,
            chevron: false,
            onTap: () => Navigator.pop(sheet, _ModeSheetPick(mode)),
          );
        }

        return SafeArea(
          top: false,
          child: Column(
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              SheetHeader(context.l10n.skydivePickScreen),
              SheetGroup(
                children: [
                  modeRow(
                    mode: SkydiveCaptureMode.backgroundVirtual,
                    title: context.l10n.skydiveBackgroundChoice,
                    subtitle: privReady
                        ? context.l10n.skydiveBackgroundReady(privMode)
                        : context.l10n.skydiveBackgroundUnavailable,
                  ),
                  modeRow(
                    mode: SkydiveCaptureMode.mainPrivileged,
                    title: context.l10n.skydiveMainChoice,
                    subtitle: context.l10n.skydiveMainChoiceHint,
                  ),
                  modeRow(
                    mode: SkydiveCaptureMode.mainA11y,
                    title: context.l10n.skydiveAccessChoice,
                    subtitle: native.a11yConnected
                        ? context.l10n.skydiveAccessReady
                        : context.l10n.skydiveAccessUnavailable,
                  ),
                ],
              ),
              if (!privReady)
                SheetGroup(
                  children: [
                    ListPageRow(
                      icon: AppIcons.dndMode,
                      title: context.l10n.skydiveOpenDnd,
                      subtitle: context.l10n.skydiveOpenDndHint,
                      onTap: () => Navigator.pop(sheet, const _ModeSheetOpenDnd()),
                    ),
                  ],
                ),
              const SizedBox(height: 12),
            ],
          ),
        );
      },
    );

    if (!mounted || result == null) return;
    switch (result) {
      case _ModeSheetPick(:final mode):
        await _ctrl.setCaptureMode(mode);
      case _ModeSheetOpenDnd():
        await Navigator.of(context).push(MaterialPageRoute<void>(builder: (_) => const PhoneDndPage()));
    }
  }

  Future<void> _toggleVoice(bool enabled) async {
    final perm = await _ctrl.setVoiceEnabled(enabled);
    if (!mounted) return;
    if (enabled && perm != VoicePermission.granted) {
      showBriefNotice(
        context,
        perm == VoicePermission.blocked ? context.l10n.skydiveMicBlocked : context.l10n.skydiveMicDenied,
      );
    }
  }

  Future<void> _startLiveSession() async {
    FocusScope.of(context).unfocus();
    _followUpController.clear();
    final ok = await _ctrl.startSession(
      prompt: _taskController.text,
      initialPackage: ref.read(skydiveStateProvider).captureMode == SkydiveCaptureMode.backgroundVirtual
          ? _initialPkgController.text
          : null,
    );
    if (!ok && mounted) {
      final err = ref.read(skydiveStateProvider).lastError;
      if (err != null && err.isNotEmpty) showBriefNotice(context, _sessionError(context.l10n, err));
    }
  }

  @override
  Widget build(BuildContext context) {
    final state = ref.watch(
      skydiveStateProvider.select(
        (s) => (
          credentials: s.credentials,
          authBusy: s.authBusy,
          sessionActive: s.sessionActive,
          allowSettings: s.allowSettings,
          uiContext: s.uiContext,
        ),
      ),
    );
    final l10n = context.l10n;
    final active = state.sessionActive;
    final signedIn = state.credentials != null;
    final account = _AccountSection(
      onBrowserLogin: state.authBusy ? null : _startBrowserLogin,
      onPasteCallback: state.authBusy ? null : _openPasteCallbackSheet,
      onManageAccount: state.authBusy ? null : _showAccountSheet,
    );

    final sections = <Widget>[
      const SizedBox(height: 8),
      if (!signedIn && !active) ...[account, _sectionGap],
      _LiveControlSection(
        taskController: _taskController,
        followUpController: _followUpController,
        onStart: signedIn ? _startLiveSession : null,
        onPickMode: _pickCaptureMode,
      ),
      _sectionGap,
      _ChannelVoiceSection(
        onToggleExperimental: (v) => unawaited(_ctrl.setUseAsExperimentalChannel(v)),
        onToggleVoice: (v) => unawaited(_toggleVoice(v)),
        onToggleVoicePlayback: (v) => unawaited(_ctrl.setVoicePlayback(v)),
        onToggleDrawing: (v) => unawaited(_ctrl.setDrawingEnabled(v)),
        onToggleOverlay: (v) => unawaited(_ctrl.setOverlayEnabled(v)),
        onOpenVoiceSettings: () => unawaited(_ctrl.openVoiceSettings()),
        onOpenOverlaySettings: _ctrl.openOverlaySettings,
      ),
      _sectionGap,
      _SpeedReasoningCard(onPickSpeed: _ctrl.setSpeed, onPickReasoning: _ctrl.setReasoning),
      _sectionGap,
      if (signedIn || active) ...[account, _sectionGap],
      const _ProbeCard(),
      _cardGap,
      PhoneOptionsFold(
        title: context.l10n.skydiveOptions,
        children: [
          _cardGap,
          ListPageCard(
            children: [
              MergeSemantics(
                child: ListPageRow(
                  title: context.l10n.skydiveSettings,
                  subtitle: context.l10n.skydiveSettingsHint,
                  subtitleMaxLines: 2,
                  onTap: () => unawaited(_ctrl.setAllowSettings(!state.allowSettings)),
                  trailing: Switch(
                    key: const ValueKey('skydive-allow-settings-switch'),
                    value: state.allowSettings,
                    onChanged: feelToggle((v) => unawaited(_ctrl.setAllowSettings(v))),
                  ),
                ),
              ),
              MergeSemantics(
                child: ListPageRow(
                  title: l10n.skydiveContext,
                  titleMaxLines: 2,
                  subtitle: active ? l10n.skydiveLocked : l10n.skydiveContextHint,
                  subtitleMaxLines: 6,
                  onTap: active ? null : () => unawaited(_ctrl.setUiContext(!state.uiContext)),
                  trailing: Switch(
                    key: const ValueKey('skydive-ui-context-switch'),
                    value: state.uiContext,
                    onChanged: active ? null : feelToggle((v) => unawaited(_ctrl.setUiContext(v))),
                  ),
                ),
              ),
              Padding(
                padding: const EdgeInsets.fromLTRB(16, 6, 16, 14),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.stretch,
                  children: [
                    Text(
                      context.l10n.skydiveInitialApp,
                      style: Theme.of(context).textTheme.labelMedium
                          ?.copyWith(color: DshColors.of(context).textTertiary),
                    ),
                    const SizedBox(height: 6),
                    _SoftField(
                      controller: _initialPkgController,
                      hintText: context.l10n.skydiveInitialAppHint,
                      maxLines: 1,
                    ),
                  ],
                ),
              ),
            ],
          ),
        ],
      ),
      const _ActionLogCard(),
    ];
    return AppPage(
      title: l10n.skydiveTitle,
      showLargeTitle: false,
      actions: [
        if (active || signedIn)
          AnimatedSwitcher(
            duration: AppMotion.of(context, AppMotion.quick),
            reverseDuration: AppMotion.of(context, AppMotion.press),
            switchInCurve: AppMotion.enter,
            switchOutCurve: AppMotion.exit,
            // The outgoing action must never intercept a tap on Stop.
            layoutBuilder: (current, previous) => Stack(
              alignment: AlignmentDirectional.centerEnd,
              children: [
                for (final old in previous) ExcludeSemantics(child: IgnorePointer(child: old)),
                ?current,
              ],
            ),
            child: active
                ? const _StopButton()
                : GlassIconButton(
                    key: const ValueKey('skydive-account-button'),
                    icon: AppIcons.account,
                    tooltip: l10n.skydiveAccount,
                    onPressed: state.authBusy ? null : _showAccountSheet,
                  ),
          ),
      ],
      slivers: [SliverList.list(children: sections)],
    );
  }
}

enum _AccountAction { browserLogin, pasteCallback, copyAuthUrl, logout }

sealed class _ModeSheetResult {
  const _ModeSheetResult();
}

final class _ModeSheetPick extends _ModeSheetResult {
  const _ModeSheetPick(this.mode);
  final SkydiveCaptureMode mode;
}

final class _ModeSheetOpenDnd extends _ModeSheetResult {
  const _ModeSheetOpenDnd();
}

ButtonStyle _capsuleButtonStyle({bool compact = false, Color? backgroundColor, Color? foregroundColor}) =>
    FilledButton.styleFrom(
      shape: const StadiumBorder(),
      backgroundColor: backgroundColor,
      foregroundColor: foregroundColor,
      visualDensity: compact ? VisualDensity.compact : VisualDensity.standard,
      minimumSize: Size(compact ? 64 : 0, compact ? 36 : 44),
      padding: EdgeInsets.symmetric(horizontal: compact ? 14 : 18),
    );

(bool, String) _privilegedControl(SkydiveNativeStatus native, PhoneBackgroundStatus background, L10n l10n) {
  final ready = native.ready ? native.privilegedReady : background.effectiveReady;
  final mode = native.ready && native.privilegedMode != 'off'
      ? PhonePrivilegedMode.tryParse(native.privilegedMode) ?? background.effectiveMode
      : background.effectiveMode;
  return (ready, mode.label(l10n));
}

String _captureModeShortLabel(BuildContext context, SkydiveCaptureMode mode) => switch (mode) {
  SkydiveCaptureMode.backgroundVirtual => context.l10n.skydiveBackground,
  SkydiveCaptureMode.mainPrivileged => context.l10n.skydivePrivileged,
  SkydiveCaptureMode.mainA11y => context.l10n.skydiveAccessibility,
};

class _SoftField extends StatefulWidget {
  const _SoftField({
    required this.controller,
    required this.hintText,
    this.minLines = 1,
    this.maxLines = 2,
    this.textInputAction,
    this.onSubmitted,
    this.onChanged,
  });

  final TextEditingController controller;
  final String hintText;
  final int minLines;
  final int maxLines;
  final TextInputAction? textInputAction;
  final ValueChanged<String>? onSubmitted;
  final ValueChanged<String>? onChanged;

  @override
  State<_SoftField> createState() => _SoftFieldState();
}

class _SoftFieldState extends State<_SoftField> {
  bool _focused = false;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final scheme = theme.colorScheme;
    final dark = theme.brightness == Brightness.dark;
    final fill = dark
        ? scheme.onSurface.withValues(alpha: _focused ? 0.08 : 0.06)
        : scheme.surfaceContainerHighest.withValues(alpha: _focused ? 0.72 : 0.55);
    final hairline = scheme.outlineVariant.withValues(alpha: dark ? 0.35 : 0.45);
    return Focus(
      canRequestFocus: false,
      skipTraversal: true,
      onFocusChange: (focused) {
        if (focused != _focused) setState(() => _focused = focused);
      },
      child: AnimatedContainer(
        duration: AppMotion.of(context, AppMotion.quick),
        curve: AppMotion.std,
        decoration: ShapeDecoration(
          color: fill,
          shape: RoundedSuperellipseBorder(
            borderRadius: AppShape.radiusMd,
            side: BorderSide(color: _focused ? scheme.primary : hairline, width: _focused ? 1.25 : 0.5),
          ),
        ),
        child: TextField(
          controller: widget.controller,
          minLines: widget.minLines,
          maxLines: widget.maxLines,
          textInputAction: widget.textInputAction,
          onSubmitted: widget.onSubmitted,
          onChanged: widget.onChanged,
          style: theme.textTheme.bodyMedium,
          decoration: InputDecoration(
            filled: false,
            hintText: widget.hintText,
            hintStyle: theme.textTheme.bodyMedium?.copyWith(color: DshColors.of(context).textTertiary),
            border: InputBorder.none,
            enabledBorder: InputBorder.none,
            focusedBorder: InputBorder.none,
            isDense: true,
            contentPadding: const EdgeInsets.symmetric(horizontal: 14, vertical: 11),
          ),
        ),
      ),
    );
  }
}

class _AccountSection extends ConsumerWidget {
  const _AccountSection({required this.onBrowserLogin, required this.onPasteCallback, required this.onManageAccount});

  final VoidCallback? onBrowserLogin;
  final VoidCallback? onPasteCallback;
  final VoidCallback? onManageAccount;

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final state = ref.watch(
      skydiveStateProvider.select(
        (s) => (
          credentials: s.credentials,
          callbackListening: s.callbackListening,
          authBusy: s.authBusy,
          authNotice: s.authNotice,
        ),
      ),
    );
    final creds = state.credentials;
    final colors = DshColors.of(context);
    final isFree = creds != null && !creds.isPaidPlan;

    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        ListPageCard(
          title: context.l10n.skydiveAccount,
          children: [
            if (creds == null) ...[
              ListPageRow(
                icon: AppIcons.account,
                iconColor: colors.textTertiary,
                title: context.l10n.skydiveNoAccount,
                subtitle: state.callbackListening ? context.l10n.skydiveLoginWaiting : context.l10n.skydiveLoginHint,
                subtitleMaxLines: 2,
                trailing: state.authBusy
                    ? const SizedBox.square(
                        dimension: 18,
                        child: CircularProgressIndicator(strokeWidth: 2, strokeCap: StrokeCap.round),
                      )
                    : FixButton(label: context.l10n.commonSignIn, onPressed: onBrowserLogin),
              ),
              ListPageRow(
                icon: AppIcons.paste,
                title: context.l10n.skydivePasteCallback,
                subtitle: context.l10n.skydiveManualHint,
                onTap: onPasteCallback,
              ),
            ] else
              ListPageRow(
                key: const ValueKey('skydive-account-row'),
                icon: AppIcons.account,
                iconColor: isFree ? colors.warning : colors.success,
                title: creds.email ?? context.l10n.skydiveAccountId(creds.accountId),
                subtitle: context.l10n.skydiveExpires(_formatExpiry(context, creds)),
                subtitleMaxLines: 2,
                trailing: state.authBusy
                    ? const SizedBox.square(
                        dimension: 18,
                        child: CircularProgressIndicator(strokeWidth: 2, strokeCap: StrokeCap.round),
                      )
                    : StatusChip(tone: isFree ? StatusTone.warn : StatusTone.ok, label: creds.planLabel),
                chevron: !state.authBusy,
                onTap: onManageAccount,
              ),
          ],
        ),
        if (isFree) ...[
          _noteGap,
          PhoneNote(
            tone: NoteTone.warn,
            title: context.l10n.skydivePlan,
            text: context.l10n.skydiveFree,
            margin: _noteMargin,
          ),
        ],
        if (state.authNotice case final notice? when notice.isNotEmpty) ...[
          _noteGap,
          PhoneNote(tone: notice.contains('失败') ? NoteTone.warn : NoteTone.info, text: notice, margin: _noteMargin),
        ],
      ],
    );
  }

  static String _formatExpiry(BuildContext context, SkydiveCredentials creds) {
    final dt = creds.expiresAtDateTime;
    if (dt == null) return context.l10n.skydiveUnknown;
    if (creds.isExpired()) return context.l10n.skydiveExpiring;
    String pad(int n) => n.toString().padLeft(2, '0');
    return '${pad(dt.month)}-${pad(dt.day)} ${pad(dt.hour)}:${pad(dt.minute)}';
  }
}

class _ChannelVoiceSection extends ConsumerWidget {
  const _ChannelVoiceSection({
    required this.onToggleExperimental,
    required this.onToggleVoice,
    required this.onToggleVoicePlayback,
    required this.onToggleDrawing,
    required this.onToggleOverlay,
    required this.onOpenVoiceSettings,
    required this.onOpenOverlaySettings,
  });

  final ValueChanged<bool> onToggleExperimental;
  final ValueChanged<bool> onToggleVoice;
  final ValueChanged<bool> onToggleVoicePlayback;
  final ValueChanged<bool> onToggleDrawing;
  final ValueChanged<bool> onToggleOverlay;
  final VoidCallback onOpenVoiceSettings;
  final VoidCallback onOpenOverlaySettings;

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final state = ref.watch(
      skydiveStateProvider.select(
        (s) => (
          useAsExperimentalChannel: s.useAsExperimentalChannel,
          drawingEnabled: s.drawingEnabled,
          pointerEnabled: s.pointerEnabled,
          captureMode: s.captureMode,
          overlayEnabled: s.overlayEnabled,
          nativeStatus: s.nativeStatus,
          sessionActive: s.sessionActive,
          voiceEnabled: s.voiceEnabled,
          activeVoiceEnabled: s.activeVoiceEnabled,
          voicePlayback: s.voicePlayback,
          voiceNotice: s.voiceNotice,
          micPermissionBlocked: s.micPermissionBlocked,
        ),
      ),
    );
    final native = state.nativeStatus;
    final edgeGlow = ref.watch(phoneOverlayPrefsProvider.select((p) => p.edgeGlow));
    void toggleGlow(bool on) => unawaited(ref.read(phoneOverlayPrefsProvider.notifier).setEdgeGlow(on));
    void togglePointer(bool on) => unawaited(ref.read(skydiveStateProvider.notifier).setPointerEnabled(on));
    final overlayNeedsPermission =
        (state.drawingEnabled ||
            state.overlayEnabled ||
            (state.captureMode != SkydiveCaptureMode.backgroundVirtual && (state.pointerEnabled || edgeGlow))) &&
        native.ready &&
        !native.overlayAvailable;

    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        ListPageCard(
          key: const ValueKey('skydive-core-channel-card'),
          title: context.l10n.skydiveCoreChannel,
          children: [
            MergeSemantics(
              child: ListPageRow(
                title: context.l10n.skydiveExperiment,
                subtitle: context.l10n.skydiveExperimentHint,
                subtitleMaxLines: 2,
                onTap: () => onToggleExperimental(!state.useAsExperimentalChannel),
                trailing: Switch(
                  key: const ValueKey('skydive-experimental-switch'),
                  value: state.useAsExperimentalChannel,
                  onChanged: feelToggle(onToggleExperimental),
                ),
              ),
            ),
            MergeSemantics(
              child: ListPageRow(
                title: context.l10n.skydiveVoice,
                subtitle: state.sessionActive ? context.l10n.skydiveLocked : context.l10n.skydiveVoiceHint,
                subtitleMaxLines: 2,
                onTap: state.sessionActive ? null : () => onToggleVoice(!state.voiceEnabled),
                trailing: Switch(
                  key: const ValueKey('skydive-voice-switch'),
                  value: state.voiceEnabled,
                  onChanged: state.sessionActive ? null : feelToggle(onToggleVoice),
                ),
              ),
            ),
            ExpandReveal(
              open: state.voiceEnabled || state.activeVoiceEnabled,
              child: MergeSemantics(
                child: ListPageRow(
                  title: context.l10n.skydivePlayback,
                  subtitle: state.sessionActive ? context.l10n.skydivePlaybackLive : context.l10n.skydivePlaybackHint,
                  subtitleMaxLines: 2,
                  onTap: state.sessionActive ? null : () => onToggleVoicePlayback(!state.voicePlayback),
                  trailing: Switch(
                    key: const ValueKey('skydive-voice-playback-switch'),
                    value: state.voicePlayback,
                    onChanged: state.sessionActive ? null : feelToggle(onToggleVoicePlayback),
                  ),
                ),
              ),
            ),
          ],
        ),
        if (state.voiceNotice case final notice? when notice.isNotEmpty) ...[
          _noteGap,
          PhoneNote(
            tone: NoteTone.warn,
            icon: AppIcons.voice,
            text: notice,
            margin: _noteMargin,
            action: state.micPermissionBlocked
                ? FixButton(label: context.l10n.skydiveOpenSettings, onPressed: onOpenVoiceSettings)
                : null,
          ),
        ],
        _sectionGap,
        ListPageCard(
          key: const ValueKey('skydive-visual-feedback-card'),
          title: context.l10n.skydiveVisualFeedback,
          children: [
            MergeSemantics(
              child: ListPageRow(
                title: context.l10n.skydiveDraw,
                subtitle: state.sessionActive ? null : context.l10n.skydiveDrawHint,
                subtitleMaxLines: 2,
                onTap: state.sessionActive ? null : () => onToggleDrawing(!state.drawingEnabled),
                trailing: Switch(
                  key: const ValueKey('skydive-drawing-switch'),
                  value: state.drawingEnabled,
                  onChanged: state.sessionActive ? null : feelToggle(onToggleDrawing),
                ),
              ),
            ),
            MergeSemantics(
              child: ListPageRow(
                title: context.l10n.skydiveOverlay,
                subtitle: state.sessionActive
                    ? null
                    : native.overlayMode == 'accessibility'
                    ? context.l10n.skydiveOverlayAccessibility
                    : native.overlayMode == 'application'
                    ? context.l10n.skydiveOverlayApplication
                    : context.l10n.skydiveOverlayHint,
                subtitleMaxLines: 2,
                onTap: state.sessionActive ? null : () => onToggleOverlay(!state.overlayEnabled),
                trailing: Switch(
                  key: const ValueKey('skydive-overlay-switch'),
                  value: state.overlayEnabled,
                  onChanged: state.sessionActive ? null : feelToggle(onToggleOverlay),
                ),
              ),
            ),
            MergeSemantics(
              child: ListPageRow(
                title: context.l10n.skydivePointer,
                subtitle: context.l10n.skydivePointerHint,
                subtitleMaxLines: 2,
                onTap: () => togglePointer(!state.pointerEnabled),
                trailing: Switch(
                  key: const ValueKey('skydive-pointer-switch'),
                  value: state.pointerEnabled,
                  onChanged: feelToggle(togglePointer),
                ),
              ),
            ),
            MergeSemantics(
              child: ListPageRow(
                title: context.l10n.phoneEdgeGlow,
                subtitle: context.l10n.skydiveEdgeGlowHint,
                subtitleMaxLines: 2,
                onTap: () => toggleGlow(!edgeGlow),
                trailing: Switch(
                  key: const ValueKey('skydive-edge-glow-switch'),
                  value: edgeGlow,
                  onChanged: feelToggle(toggleGlow),
                ),
              ),
            ),
          ],
        ),
        if (overlayNeedsPermission) ...[
          _noteGap,
          PhoneNote(
            key: const ValueKey('skydive-overlay-permission-note'),
            tone: NoteTone.info,
            icon: AppIcons.dndMode,
            text: context.l10n.skydiveOverlayMissing,
            margin: _noteMargin,
            action: FixButton(label: context.l10n.skydiveEnable, onPressed: onOpenOverlaySettings),
          ),
        ],
      ],
    );
  }
}

class _SpeedReasoningCard extends ConsumerWidget {
  const _SpeedReasoningCard({required this.onPickSpeed, required this.onPickReasoning});

  final ValueChanged<SkydiveSpeed> onPickSpeed;
  final ValueChanged<SkydiveReasoning> onPickReasoning;

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final state = ref.watch(
      skydiveStateProvider.select((s) => (speed: s.speed, reasoning: s.reasoning, sessionActive: s.sessionActive)),
    );
    final l10n = context.l10n;
    final theme = Theme.of(context);
    return ListPageCard(
      title: l10n.skydiveSpeedReasoning,
      children: [
        Padding(
          padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 12),
          child: LayoutBuilder(
            builder: (context, constraints) {
              final fullWidth = constraints.maxWidth < MediaQuery.textScalerOf(context).scale(300);
              Widget setting(String title, Widget control) {
                final label = Text(title, style: theme.textTheme.bodyMedium);
                if (fullWidth) {
                  return Column(
                    crossAxisAlignment: CrossAxisAlignment.stretch,
                    children: [label, const SizedBox(height: 6), control],
                  );
                }
                return Row(
                  children: [
                    SizedBox(width: MediaQuery.textScalerOf(context).scale(96), child: label),
                    Expanded(child: control),
                  ],
                );
              }

              return Column(
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: [
                  setting(
                    l10n.skydiveSpeed,
                    SegmentedPill<SkydiveSpeed>(
                      key: const ValueKey('skydive-speed-pill'),
                      segments: [
                        PillSegment(SkydiveSpeed.standard, l10n.skydiveStandard),
                        PillSegment(SkydiveSpeed.ultrafast, l10n.skydiveFast),
                      ],
                      selected: state.speed,
                      onChanged: state.sessionActive ? null : onPickSpeed,
                    ),
                  ),
                  const SizedBox(height: 10),
                  setting(
                    l10n.skydiveReasoning,
                    SegmentedPill<SkydiveReasoning>(
                      key: const ValueKey('skydive-reasoning-pill'),
                      segments: [
                        PillSegment(SkydiveReasoning.low, l10n.skydiveLow),
                        PillSegment(SkydiveReasoning.medium, l10n.skydiveMedium),
                        PillSegment(SkydiveReasoning.high, l10n.skydiveHigh),
                      ],
                      selected: state.reasoning,
                      onChanged: state.sessionActive ? null : onPickReasoning,
                    ),
                  ),
                  const SizedBox(height: 8),
                  AnimatedDefaultTextStyle(
                    duration: AppMotion.of(context, AppMotion.quick),
                    style: theme.textTheme.bodySmall!.copyWith(
                      color: state.speed == SkydiveSpeed.ultrafast
                          ? DshColors.of(context).warning
                          : DshColors.of(context).textTertiary,
                    ),
                    child: Text(l10n.skydiveCost),
                  ),
                ],
              );
            },
          ),
        ),
      ],
    );
  }
}

class _PasteCallbackSheet extends StatefulWidget {
  const _PasteCallbackSheet({required this.authorizeUrl});

  final String authorizeUrl;

  @override
  State<_PasteCallbackSheet> createState() => _PasteCallbackSheetState();
}

class _PasteCallbackSheetState extends State<_PasteCallbackSheet> {
  final _controller = TextEditingController();
  String? _errorText;

  @override
  void dispose() {
    _controller.dispose();
    super.dispose();
  }

  Future<void> _pasteFromClipboard() async {
    final data = await Clipboard.getData(Clipboard.kTextPlain);
    if (!mounted) return;
    if (data?.text case final clip? when clip.isNotEmpty) {
      _controller.text = clip.trim();
      if (_errorText != null) setState(() => _errorText = null);
    }
  }

  Future<void> _copyAuthorizeUrl() async {
    await Clipboard.setData(ClipboardData(text: widget.authorizeUrl));
    if (!mounted) return;
    showBriefNotice(context, context.l10n.skydiveCopySuccess);
  }

  void _submit() {
    final raw = _controller.text.trim();
    if (raw.isEmpty) {
      setState(() => _errorText = context.l10n.skydivePasteEmpty);
      return;
    }
    Navigator.pop(context, raw);
  }

  @override
  Widget build(BuildContext context) {
    final viewInsets = MediaQuery.viewInsetsOf(context);
    final colors = DshColors.of(context);
    return SafeArea(
      top: false,
      child: Padding(
        padding: EdgeInsets.only(bottom: viewInsets.bottom),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            SheetHeader(context.l10n.skydivePasteCallback),
            Padding(
              padding: const EdgeInsets.symmetric(horizontal: kSheetGutter),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: [
                  Text(
                    context.l10n.skydivePasteHelp,
                    style: Theme.of(context).textTheme.bodySmall?.copyWith(color: colors.textTertiary, height: 1.5),
                  ),
                  const SizedBox(height: 12),
                  _SoftField(
                    controller: _controller,
                    hintText: 'http://localhost:1455/auth/callback?code=...&state=...',
                    minLines: 2,
                    maxLines: 4,
                    onChanged: (_) {
                      if (_errorText != null) setState(() => _errorText = null);
                    },
                  ),
                  if (_errorText case final err?) ...[
                    const SizedBox(height: 6),
                    Text(err, style: Theme.of(context).textTheme.bodySmall?.copyWith(color: colors.danger)),
                  ],
                  const SizedBox(height: 12),
                  Wrap(
                    spacing: 8,
                    runSpacing: 8,
                    children: [
                      FilledButton.tonalIcon(
                        onPressed: () => unawaited(_pasteFromClipboard()),
                        style: _capsuleButtonStyle(compact: true),
                        icon: const Icon(AppIcons.paste, size: 16),
                        label: Text(context.l10n.skydivePaste),
                      ),
                      FilledButton.tonalIcon(
                        onPressed: () => unawaited(_copyAuthorizeUrl()),
                        style: _capsuleButtonStyle(compact: true),
                        icon: const Icon(AppIcons.copy, size: 16),
                        label: Text(context.l10n.skydiveCopyAuth),
                      ),
                    ],
                  ),
                  const SizedBox(height: 16),
                  FilledButton(
                    onPressed: _submit,
                    style: _capsuleButtonStyle(),
                    child: Text(context.l10n.skydiveLoginFinish),
                  ),
                  const SizedBox(height: 16),
                ],
              ),
            ),
          ],
        ),
      ),
    );
  }
}

class _ProbeCard extends ConsumerWidget {
  const _ProbeCard();

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final state = ref.watch(skydiveStateProvider.select((s) => (probing: s.probing, probeResult: s.probeResult)));
    final onProbe = ref.read(skydiveStateProvider.notifier).runProbe;
    final result = state.probeResult;
    final colors = DshColors.of(context);
    return ListPageCard(
      title: context.l10n.skydiveDiagnostics,
      children: [
        ListPageRow(
          icon: AppIcons.testConnection,
          title: context.l10n.skydiveTest,
          subtitle: context.l10n.skydiveTestHint,
          subtitleMaxLines: 2,
          trailing: state.probing
              ? StatusChip(tone: StatusTone.busy, label: context.l10n.skydiveTesting)
              : FixButton(label: context.l10n.skydiveCheck, onPressed: onProbe),
        ),
        ExpandReveal(
          open: result != null,
          child: result == null
              ? const SizedBox.shrink()
              : FluidFadeIn(
                  key: ValueKey((result.ok, result.sessionId, result.errorCode, result.handshakeMs)),
                  child: Padding(
                    padding: const EdgeInsets.fromLTRB(16, 0, 16, 12),
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        StatusChip(
                          tone: result.ok ? StatusTone.ok : StatusTone.error,
                          label: result.ok ? context.l10n.skydivePassed : context.l10n.skydiveFailed,
                        ),
                        const SizedBox(height: 6),
                        _buildResultDetail(context, result, colors),
                      ],
                    ),
                  ),
                ),
        ),
      ],
    );
  }

  Widget _buildResultDetail(BuildContext context, SkydiveProbeResult r, DshColors colors) {
    final style = Theme.of(context).textTheme.bodySmall!;
    if (r.ok) {
      final metrics = [
        if (r.handshakeMs != null) context.l10n.skydiveHandshake(r.handshakeMs!),
        if (r.iceMs != null) 'ICE ${r.iceMs}ms',
        if (r.sessionCreatedMs != null) context.l10n.skydiveReady(r.sessionCreatedMs!),
        if (r.rttMs != null) 'RTT ${r.rttMs!.toStringAsFixed(0)}ms',
      ].join(' · ');
      return Text(
        [if (metrics.isNotEmpty) metrics, if (r.sessionId != null) 'Session: ${r.sessionId}'].join('\n'),
        style: AppType.tabular(style.copyWith(color: colors.textTertiary, height: 1.5)),
      );
    }
    final hint = _troubleshootHint(context, r.errorCode, r.errorMessage);
    final detail = r.errorMessage ?? context.l10n.skydiveUnknownError;
    return Text(
      ['${r.errorCode ?? 'error'} · $detail', ?hint].join('\n'),
      style: style.copyWith(color: colors.danger, height: 1.5),
    );
  }

  static String? _troubleshootHint(BuildContext context, String? code, String? msg) {
    final merged = '${code ?? ''} ${msg ?? ''}'.toLowerCase();
    if (merged.contains('403') || merged.contains('forbidden')) {
      return context.l10n.skydiveHintPlan;
    }
    if (merged.contains('401') || merged.contains('unauthorized')) {
      return context.l10n.skydiveHintAuth;
    }
    if (merged.contains('ice') || merged.contains('timeout') || merged.contains('udp') || merged.contains('webrtc')) {
      return context.l10n.skydiveHintRtc;
    }
    return null;
  }
}

class _ActionLogCard extends ConsumerWidget {
  const _ActionLogCard();

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final actions = ref.watch(skydiveStateProvider.select((s) => s.actions));
    if (actions.isEmpty) return const SizedBox.shrink();
    final onClear = ref.read(skydiveStateProvider.notifier).clearActionLog;
    final theme = Theme.of(context);
    final colors = DshColors.of(context);
    return ListPageCard(
      margin: const EdgeInsets.fromLTRB(16, 24, 16, 0),
      title: context.l10n.skydiveActions(actions.length),
      children: [
        Padding(
          padding: const EdgeInsets.fromLTRB(16, 8, 16, 4),
          child: ConstrainedBox(
            constraints: const BoxConstraints(maxHeight: 220),
            child: ListView.separated(
              shrinkWrap: true,
              itemCount: actions.length,
              separatorBuilder: (_, _) => const SizedBox(height: 6),
              itemBuilder: (context, index) {
                final entry = actions[index];
                final failed = entry.status != 'succeeded';
                final time =
                    '${entry.at.hour.toString().padLeft(2, '0')}:'
                    '${entry.at.minute.toString().padLeft(2, '0')}:'
                    '${entry.at.second.toString().padLeft(2, '0')}';
                final summary = [
                  entry.commandType,
                  if (entry.summary.isNotEmpty) entry.summary,
                  if (failed) '[${entry.code ?? entry.status}]',
                ].join(' · ');
                return Row(
                  children: [
                    StatusDot(tone: failed ? StatusTone.error : StatusTone.ok, size: 6),
                    const SizedBox(width: 8),
                    Text(
                      time,
                      style: AppType.tabular(
                        theme.textTheme.labelSmall!.copyWith(
                          fontFamily: AppType.monoFamily,
                          fontFamilyFallback: AppType.monoFallback,
                          color: colors.textTertiary,
                        ),
                      ),
                    ),
                    const SizedBox(width: 8),
                    Expanded(
                      child: Text(
                        summary,
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                        style: theme.textTheme.bodySmall?.copyWith(
                          color: failed ? colors.danger : theme.colorScheme.onSurfaceVariant,
                        ),
                      ),
                    ),
                  ],
                );
              },
            ),
          ),
        ),
        ListPageRow(icon: AppIcons.clearAll, title: context.l10n.skydiveClearActions, chevron: false, onTap: onClear),
      ],
    );
  }
}
