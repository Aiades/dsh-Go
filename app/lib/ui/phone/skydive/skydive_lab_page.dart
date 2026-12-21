import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../../../feel/feel.dart';
import '../../../state/phone_state.dart';
import '../../../state/skydive_state.dart';
import '../../common/app_sheet.dart';
import '../../common/brief_notice.dart';
import '../../common/capsule_chip.dart';
import '../../common/expand_reveal.dart';
import '../../common/list_page_row.dart';
import '../../common/segmented_pill.dart';
import '../../common/status_chip.dart';
import '../../shell/page_frame.dart';
import '../../theme/app_icons.dart';
import '../../theme/theme.dart';
import '../dnd_mode_page.dart';
import '../phone_widgets.dart';

const _sectionGap = SizedBox(height: 24);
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
  String? _selectedQuickPrompt;

  static const _quickPrompts = <String>[
    '打开设置查看电池',
    '返回桌面并打开浏览器',
    '打开设置查看系统版本',
  ];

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
    await Future.wait([
      _ctrl.refreshStatus(),
      ref.read(phoneProvider.notifier).refreshStatus(),
    ]);
  }

  Future<void> _startBrowserLogin() async {
    await _ctrl.startBrowserLogin();
  }

  Future<void> _copyAuthorizeUrl() async {
    final session = _ctrl.ensurePendingSession();
    await Clipboard.setData(ClipboardData(text: session.authorizeUrl));
    if (mounted) showBriefNotice(context, '已复制授权链接');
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
                const SheetHeader('ChatGPT 账号'),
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
                      title: '重新浏览器登录',
                      subtitle: '通过本地回调刷新 OAuth 凭据',
                      onTap: () => Navigator.pop(sheet, _AccountAction.browserLogin),
                    ),
                    ListPageRow(
                      icon: AppIcons.paste,
                      title: '粘贴回调链接',
                      subtitle: '手动粘贴 localhost:1455 回调地址',
                      onTap: () => Navigator.pop(sheet, _AccountAction.pasteCallback),
                    ),
                    ListPageRow(
                      icon: AppIcons.copy,
                      title: '复制授权链接',
                      subtitle: '在自定义浏览器中打开登录',
                      onTap: () => Navigator.pop(sheet, _AccountAction.copyAuthUrl),
                    ),
                  ],
                ),
                SheetGroup(
                  children: [
                    ListPageRow(
                      icon: AppIcons.logout,
                      title: '退出登录',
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
        if (mounted) showBriefNotice(context, '已退出 ChatGPT 账号');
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
        showBriefNotice(context, ok ? 'ChatGPT 登录成功' : (ref.read(skydiveStateProvider).authNotice ?? '登录失败'));
      }
    }
  }

  Future<void> _pickCaptureMode() async {
    final state = ref.read(skydiveStateProvider);
    final phoneBg = ref.read(phoneProvider).status.background;
    final native = state.nativeStatus;
    final privReady = native.ready ? native.privilegedReady : phoneBg.effectiveReady;
    final privMode = native.ready && native.privilegedMode != 'off'
        ? native.privilegedMode
        : phoneBg.effectiveMode.name;

    final result = await showAppSheet<_ModeSheetResult>(
      context,
      builder: (sheet) {
        final scheme = Theme.of(sheet).colorScheme;
        Widget modeRow({
          required SkydiveCaptureMode mode,
          required String title,
          required String subtitle,
        }) {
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
              const SheetHeader('采集与注入模式'),
              SheetGroup(
                children: [
                  modeRow(
                    mode: SkydiveCaptureMode.backgroundVirtual,
                    title: '后台虚拟屏（特权·不打扰）',
                    subtitle: privReady
                        ? '特权通道已就绪（$privMode），独立虚拟屏无录屏弹窗'
                        : '需先连接 Shizuku / 无线 ADB / Root（当前：$privMode 未就绪）',
                  ),
                  modeRow(
                    mode: SkydiveCaptureMode.mainPrivileged,
                    title: '主屏特权操控（所见即所得）',
                    subtitle: 'MediaProjection 采主屏 + 特权 InputManager 高精准注入',
                  ),
                  modeRow(
                    mode: SkydiveCaptureMode.mainA11y,
                    title: '主屏无障碍兜底（免特权）',
                    subtitle: native.a11yConnected
                        ? 'MediaProjection 采主屏 + 无障碍手势（无障碍已连接）'
                        : 'MediaProjection 采主屏 + 无障碍手势（需先开启无障碍服务）',
                  ),
                ],
              ),
              if (!privReady)
                SheetGroup(
                  children: [
                    ListPageRow(
                      icon: AppIcons.dndMode,
                      title: '去配置不打扰模式',
                      subtitle: '连接 Shizuku、无线 ADB 或 Root 特权通道',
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
      showBriefNotice(context, perm == VoicePermission.blocked ? '请前往系统设置授予麦克风权限' : '未授予麦克风权限');
    }
  }

  Future<void> _startLiveSession() async {
    final ok = await _ctrl.startSession(
      prompt: _taskController.text,
      initialPackage: ref.read(skydiveStateProvider).captureMode == SkydiveCaptureMode.backgroundVirtual
          ? _initialPkgController.text
          : null,
    );
    if (!ok && mounted) {
      final err = ref.read(skydiveStateProvider).lastError;
      if (err != null && err.isNotEmpty) showBriefNotice(context, err);
    }
  }

  Future<void> _sendFollowUp() async {
    final text = _followUpController.text.trim();
    if (text.isEmpty) return;
    final ok = await _ctrl.sendInstruction(text);
    if (!mounted) return;
    if (ok) {
      _followUpController.clear();
      showBriefNotice(context, '已发送追加指令');
    } else {
      showBriefNotice(context, '发送失败，当前可能未连接');
    }
  }

  @override
  Widget build(BuildContext context) {
    final state = ref.watch(skydiveStateProvider);
    final phoneBg = ref.watch(phoneProvider.select((s) => s.status.background));

    return AppPage.list(
      title: 'Skydive 实时视觉实验室',
      subtitle: const Text('ChatGPT 实时视频流与原生语音控屏'),
      children: [
        _AccountSection(
          state: state,
          onBrowserLogin: state.authBusy ? null : () => unawaited(_startBrowserLogin()),
          onPasteCallback: state.authBusy ? null : () => unawaited(_openPasteCallbackSheet()),
          onManageAccount: state.authBusy ? null : () => unawaited(_showAccountSheet()),
        ),
        _sectionGap,
        _ChannelVoiceSection(
          state: state,
          phoneBg: phoneBg,
          onToggleExperimental: (v) => unawaited(_ctrl.setUseAsExperimentalChannel(v)),
          onToggleVoice: (v) => unawaited(_toggleVoice(v)),
          onToggleVoicePlayback: (v) => unawaited(_ctrl.setVoicePlayback(v)),
          onToggleDrawing: (v) => unawaited(_ctrl.setDrawingEnabled(v)),
          onToggleOverlay: (v) => unawaited(_ctrl.setOverlayEnabled(v)),
          onOpenVoiceSettings: () => unawaited(_ctrl.openVoiceSettings()),
          onOpenOverlaySettings: () => unawaited(_ctrl.openOverlaySettings()),
          onPickMode: () => unawaited(_pickCaptureMode()),
        ),
        _cardGap,
        _SpeedReasoningCard(
          state: state,
          onPickSpeed: (s) => unawaited(_ctrl.setSpeed(s)),
          onPickReasoning: (r) => unawaited(_ctrl.setReasoning(r)),
        ),
        _sectionGap,
        _LiveControlSection(
          state: state,
          taskController: _taskController,
          followUpController: _followUpController,
          quickPrompts: _quickPrompts,
          selectedQuickPrompt: _selectedQuickPrompt,
          onSelectQuickPrompt: (prompt) {
            setState(() => _selectedQuickPrompt = prompt);
            _taskController.text = prompt;
          },
          onTaskChanged: (text) {
            if (_selectedQuickPrompt != null && text != _selectedQuickPrompt) {
              setState(() => _selectedQuickPrompt = null);
            }
          },
          onStart: state.sessionActive ? null : () => unawaited(_startLiveSession()),
          onStop: () => unawaited(_ctrl.stopSession()),
          onToggleMicMute: () => unawaited(_ctrl.setMicMuted(!state.micMuted)),
          onToggleSpeakerMute: () => unawaited(_ctrl.setSpeakerMuted(!state.speakerMuted)),
          onClearAnnotations: () => unawaited(_ctrl.clearAnnotations()),
          onSendAudioClear: () => unawaited(_ctrl.sendAudioClear()),
          onResolveConfirm: (commandId, approved) =>
              unawaited(_ctrl.resolveConfirm(approved, commandId: commandId)),
          onSendFollowUp: () => unawaited(_sendFollowUp()),
          onHandoff: () => unawaited(_ctrl.handoffToMain()),
        ),
        _sectionGap,
        _ProbeCard(
          state: state,
          onProbe: state.probing ? null : () => unawaited(_ctrl.runProbe()),
        ),
        _cardGap,
        PhoneOptionsFold(
          title: '高级选项',
          children: [
            _cardGap,
            ListPageCard(
              children: [
                MergeSemantics(
                  child: ListPageRow(
                    icon: AppIcons.unlockSystem,
                    title: '放行系统设置（实验）',
                    subtitle: '仅放行 com.android.settings，金融与安全系统页仍硬熔断',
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
                    icon: AppIcons.readScreen,
                    title: '首帧附带控件提示',
                    subtitle: '无障碍可用时附带首屏控件坐标，提高首步点击准确率',
                    subtitleMaxLines: 2,
                    onTap: () => unawaited(_ctrl.setUiContext(!state.uiContext)),
                    trailing: Switch(
                      key: const ValueKey('skydive-ui-context-switch'),
                      value: state.uiContext,
                      onChanged: feelToggle((v) => unawaited(_ctrl.setUiContext(v))),
                    ),
                  ),
                ),
                Padding(
                  padding: const EdgeInsets.fromLTRB(16, 6, 16, 14),
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.stretch,
                    children: [
                      Text(
                        '后台屏初始包名（可选）',
                        style: Theme.of(context).textTheme.labelMedium?.copyWith(
                          color: DshColors.of(context).textTertiary,
                        ),
                      ),
                      const SizedBox(height: 6),
                      _SoftField(
                        controller: _initialPkgController,
                        hintText: '如 com.android.settings，留空由模型自主启动',
                        maxLines: 1,
                      ),
                    ],
                  ),
                ),
              ],
            ),
          ],
        ),
        if (state.actions.isNotEmpty) ...[
          _sectionGap,
          _ActionLogCard(actions: state.actions, onClear: _ctrl.clearActionLog),
        ],
        const SizedBox(height: 28),
      ],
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

ButtonStyle _capsuleButtonStyle({
  bool compact = false,
  Color? backgroundColor,
  Color? foregroundColor,
}) => FilledButton.styleFrom(
  shape: const StadiumBorder(),
  backgroundColor: backgroundColor,
  foregroundColor: foregroundColor,
  visualDensity: compact ? VisualDensity.compact : VisualDensity.standard,
  minimumSize: Size(compact ? 64 : 0, compact ? 36 : 44),
  padding: EdgeInsets.symmetric(horizontal: compact ? 14 : 18),
);

String _captureModeShortLabel(SkydiveCaptureMode mode) => switch (mode) {
  SkydiveCaptureMode.backgroundVirtual => '后台虚拟屏',
  SkydiveCaptureMode.mainPrivileged => '主屏特权',
  SkydiveCaptureMode.mainA11y => '主屏无障碍',
};

class _SoftField extends StatelessWidget {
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
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final scheme = theme.colorScheme;
    final dark = theme.brightness == Brightness.dark;
    final fill = dark
        ? Colors.white.withValues(alpha: 0.06)
        : scheme.surfaceContainerHighest.withValues(alpha: 0.55);
    final hairline = scheme.outlineVariant.withValues(alpha: dark ? 0.35 : 0.45);
    return DecoratedBox(
      decoration: ShapeDecoration(
        color: fill,
        shape: RoundedSuperellipseBorder(
          borderRadius: AppShape.radiusMd,
          side: BorderSide(color: hairline, width: 0.5),
        ),
      ),
      child: TextField(
        controller: controller,
        minLines: minLines,
        maxLines: maxLines,
        textInputAction: textInputAction,
        onSubmitted: onSubmitted,
        onChanged: onChanged,
        style: theme.textTheme.bodyMedium,
        decoration: InputDecoration(
          hintText: hintText,
          hintStyle: theme.textTheme.bodyMedium?.copyWith(color: DshColors.of(context).textTertiary),
          border: InputBorder.none,
          enabledBorder: InputBorder.none,
          focusedBorder: InputBorder.none,
          isDense: true,
          contentPadding: const EdgeInsets.symmetric(horizontal: 14, vertical: 11),
        ),
      ),
    );
  }
}

class _AccountSection extends StatelessWidget {
  const _AccountSection({
    required this.state,
    required this.onBrowserLogin,
    required this.onPasteCallback,
    required this.onManageAccount,
  });

  final SkydiveState state;
  final VoidCallback? onBrowserLogin;
  final VoidCallback? onPasteCallback;
  final VoidCallback? onManageAccount;

  @override
  Widget build(BuildContext context) {
    final creds = state.credentials;
    final colors = DshColors.of(context);
    final isFree = creds != null && !creds.isPaidPlan;

    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        ListPageCard(
          title: 'ChatGPT 账号',
          children: [
            if (creds == null) ...[
              ListPageRow(
                icon: AppIcons.account,
                iconColor: colors.textTertiary,
                title: '未登录 ChatGPT 账号',
                subtitle: state.callbackListening
                    ? '正在监听 127.0.0.1:1455，请在浏览器完成授权'
                    : '需 Plus / Pro / Team 等付费订阅，凭据仅加密存本机',
                subtitleMaxLines: 2,
                trailing: state.authBusy
                    ? const SizedBox.square(
                        dimension: 18,
                        child: CircularProgressIndicator(strokeWidth: 2, strokeCap: StrokeCap.round),
                      )
                    : FixButton(label: '登录', onPressed: onBrowserLogin),
              ),
              ListPageRow(
                icon: AppIcons.paste,
                title: '粘贴回调链接',
                subtitle: '若浏览器未自动跳回，可手动粘贴回调地址',
                onTap: onPasteCallback,
              ),
            ] else
              ListPageRow(
                key: const ValueKey('skydive-account-row'),
                icon: AppIcons.account,
                iconColor: isFree ? colors.warning : colors.success,
                title: creds.email ?? '账号 ${creds.accountId}',
                subtitle: '到期：${_formatExpiry(creds)} · 点击管理登录与凭据',
                subtitleMaxLines: 2,
                trailing: state.authBusy
                    ? const SizedBox.square(
                        dimension: 18,
                        child: CircularProgressIndicator(strokeWidth: 2, strokeCap: StrokeCap.round),
                      )
                    : StatusChip(
                        tone: isFree ? StatusTone.warn : StatusTone.ok,
                        label: creds.planLabel,
                      ),
                chevron: !state.authBusy,
                onTap: onManageAccount,
              ),
          ],
        ),
        if (isFree) ...[
          _noteGap,
          const PhoneNote(
            tone: NoteTone.warn,
            title: '套餐提示',
            text: '当前账号为非付费套餐（Free），Skydive 实时通道需要付费订阅，握手可能返回 403。',
            margin: _noteMargin,
          ),
        ],
        if (state.authNotice case final notice? when notice.isNotEmpty) ...[
          _noteGap,
          PhoneNote(
            tone: notice.contains('失败') ? NoteTone.warn : NoteTone.info,
            text: notice,
            margin: _noteMargin,
          ),
        ],
      ],
    );
  }

  static String _formatExpiry(SkydiveCredentials creds) {
    final dt = creds.expiresAtDateTime;
    if (dt == null) return '未知';
    if (creds.isExpired()) return '即将过期';
    String pad(int n) => n.toString().padLeft(2, '0');
    return '${pad(dt.month)}-${pad(dt.day)} ${pad(dt.hour)}:${pad(dt.minute)}';
  }
}

class _ChannelVoiceSection extends StatelessWidget {
  const _ChannelVoiceSection({
    required this.state,
    required this.phoneBg,
    required this.onToggleExperimental,
    required this.onToggleVoice,
    required this.onToggleVoicePlayback,
    required this.onToggleDrawing,
    required this.onToggleOverlay,
    required this.onOpenVoiceSettings,
    required this.onOpenOverlaySettings,
    required this.onPickMode,
  });

  final SkydiveState state;
  final PhoneBackgroundStatus phoneBg;
  final ValueChanged<bool> onToggleExperimental;
  final ValueChanged<bool> onToggleVoice;
  final ValueChanged<bool> onToggleVoicePlayback;
  final ValueChanged<bool> onToggleDrawing;
  final ValueChanged<bool> onToggleOverlay;
  final VoidCallback onOpenVoiceSettings;
  final VoidCallback onOpenOverlaySettings;
  final VoidCallback onPickMode;

  @override
  Widget build(BuildContext context) {
    final native = state.nativeStatus;
    final privReady = native.ready ? native.privilegedReady : phoneBg.effectiveReady;
    final privMode = native.ready && native.privilegedMode != 'off'
        ? native.privilegedMode
        : phoneBg.effectiveMode.name;
    final modeSubtitle = switch (state.captureMode) {
      SkydiveCaptureMode.backgroundVirtual => privReady ? '特权已就绪（$privMode）· 免弹窗不打扰' : '特权未就绪（$privMode）· 点此切换或配置',
      SkydiveCaptureMode.mainPrivileged => '主屏录屏 + 特权高精准注入',
      SkydiveCaptureMode.mainA11y => native.a11yConnected ? '主屏录屏 + 无障碍已连接' : '主屏录屏 + 需开启无障碍服务',
    };
    final overlayNeedsPermission = (state.drawingEnabled || state.overlayEnabled) &&
        native.ready &&
        !native.overlayAvailable;

    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        ListPageCard(
          title: '实验渠道与原生语音',
          children: [
            MergeSemantics(
              child: ListPageRow(
                icon: AppIcons.running,
                title: '设为手机操控实验性渠道',
                subtitle: '开启后 mcp__phone__task 优先走 Skydive，前置不可用自动回落原链路',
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
                icon: AppIcons.voice,
                title: '原生实时语音控屏',
                subtitle: state.sessionActive
                    ? '会话运行中，停止后可切换'
                    : (state.voiceEnabled ? '已启用 48kHz 真麦上行与实时语音对话' : '开启后可直接说话下指令，无需打字'),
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
                  icon: AppIcons.readAloud,
                  title: '播放模型语音回复',
                  subtitle: state.sessionActive ? '会话运行中，请使用下方外放胶囊控制' : '通过媒体通道外放模型实时语音回复',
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
            MergeSemantics(
              child: ListPageRow(
                icon: AppIcons.readScreen,
                title: '屏幕画图与标记',
                subtitle: state.sessionActive
                    ? '会话运行中，停止后可切换'
                    : '允许模型在屏幕透明层实时画框、手绘笔迹与文字注记',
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
                icon: AppIcons.dndMode,
                title: '跨应用悬浮互动胶囊',
                subtitle: state.sessionActive
                    ? '会话运行中，停止后可切换'
                    : native.overlayMode == 'accessibility'
                    ? '已就绪（无障碍透明层）· 任意应用上方实时字幕与快捷回复'
                    : native.overlayMode == 'application'
                    ? '已就绪（系统悬浮窗）· 任意应用上方实时字幕与快捷回复'
                    : '在任意应用上方展示实时状态、快捷打字追问与确认操作',
                subtitleMaxLines: 2,
                onTap: state.sessionActive ? null : () => onToggleOverlay(!state.overlayEnabled),
                trailing: Switch(
                  key: const ValueKey('skydive-overlay-switch'),
                  value: state.overlayEnabled,
                  onChanged: state.sessionActive ? null : feelToggle(onToggleOverlay),
                ),
              ),
            ),
            ListPageRow(
              key: const ValueKey('skydive-capture-mode-row'),
              icon: AppIcons.dndMode,
              title: '采集与注入模式',
              subtitle: modeSubtitle,
              value: _captureModeShortLabel(state.captureMode),
              onTap: onPickMode,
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
            action: state.micPermissionBlocked ? FixButton(label: '去设置', onPressed: onOpenVoiceSettings) : null,
          ),
        ],
        if (overlayNeedsPermission) ...[
          _noteGap,
          PhoneNote(
            key: const ValueKey('skydive-overlay-permission-note'),
            tone: NoteTone.info,
            icon: AppIcons.dndMode,
            text: '当前未连接无障碍且未授予悬浮窗权限，跨应用画板与悬浮胶囊将自动回落应用内反馈。',
            margin: _noteMargin,
            action: FixButton(label: '去开启', onPressed: onOpenOverlaySettings),
          ),
        ],
      ],
    );
  }
}

class _SpeedReasoningCard extends StatelessWidget {
  const _SpeedReasoningCard({
    required this.state,
    required this.onPickSpeed,
    required this.onPickReasoning,
  });

  final SkydiveState state;
  final ValueChanged<SkydiveSpeed> onPickSpeed;
  final ValueChanged<SkydiveReasoning> onPickReasoning;

  @override
  Widget build(BuildContext context) {
    final labelStyle = Theme.of(context).textTheme.labelMedium?.copyWith(
      color: DshColors.of(context).textTertiary,
    );
    return ListPageCard(
      title: '速度与推理',
      children: [
        Padding(
          padding: const EdgeInsets.fromLTRB(16, 8, 16, 14),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              Text('模型速度', style: labelStyle),
              const SizedBox(height: 6),
              SegmentedPill<SkydiveSpeed>(
                key: const ValueKey('skydive-speed-pill'),
                segments: const [
                  PillSegment(SkydiveSpeed.standard, '标准 1×'),
                  PillSegment(SkydiveSpeed.ultrafast, '极速 10×'),
                ],
                selected: state.speed,
                onChanged: onPickSpeed,
              ),
              const SizedBox(height: 12),
              Text('推理强度', style: labelStyle),
              const SizedBox(height: 6),
              SegmentedPill<SkydiveReasoning>(
                key: const ValueKey('skydive-reasoning-pill'),
                segments: const [
                  PillSegment(SkydiveReasoning.low, '低'),
                  PillSegment(SkydiveReasoning.medium, '中'),
                  PillSegment(SkydiveReasoning.high, '高'),
                ],
                selected: state.reasoning,
                onChanged: onPickReasoning,
              ),
            ],
          ),
        ),
      ],
    );
  }
}

class _LiveControlSection extends StatelessWidget {
  const _LiveControlSection({
    required this.state,
    required this.taskController,
    required this.followUpController,
    required this.quickPrompts,
    required this.selectedQuickPrompt,
    required this.onSelectQuickPrompt,
    required this.onTaskChanged,
    required this.onStart,
    required this.onStop,
    required this.onToggleMicMute,
    required this.onToggleSpeakerMute,
    required this.onClearAnnotations,
    required this.onSendAudioClear,
    required this.onResolveConfirm,
    required this.onSendFollowUp,
    required this.onHandoff,
  });

  final SkydiveState state;
  final TextEditingController taskController;
  final TextEditingController followUpController;
  final List<String> quickPrompts;
  final String? selectedQuickPrompt;
  final ValueChanged<String> onSelectQuickPrompt;
  final ValueChanged<String> onTaskChanged;
  final VoidCallback? onStart;
  final VoidCallback onStop;
  final VoidCallback onToggleMicMute;
  final VoidCallback onToggleSpeakerMute;
  final VoidCallback onClearAnnotations;
  final VoidCallback onSendAudioClear;
  final void Function(String commandId, bool approved) onResolveConfirm;
  final VoidCallback onSendFollowUp;
  final VoidCallback onHandoff;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final scheme = theme.colorScheme;
    final colors = DshColors.of(context);
    final dark = theme.brightness == Brightness.dark;
    final (statusTone, statusLabel) = _phaseBadge(state);

    final t = state.telemetry;
    final native = state.nativeStatus;
    final sizeText = t.width > 0 && t.height > 0
        ? '${t.width}×${t.height}'
        : native.recommendedStreamWidth > 0 && native.recommendedStreamHeight > 0
        ? '${native.recommendedStreamWidth}×${native.recommendedStreamHeight}'
        : '—';
    final metrics = [
      if (state.sessionActive) '${t.fps.toStringAsFixed(1)} fps',
      sizeText,
      if (t.framesSent > 0) '${t.framesSent} 帧',
      if (t.rttMs != null) '${t.rttMs!.toStringAsFixed(0)}ms',
    ].join(' · ');

    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        ListPageCard(
          title: '真机实时控屏',
          children: [
            Padding(
              padding: const EdgeInsets.fromLTRB(16, 10, 16, 14),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: [
                  Row(
                    children: [
                      StatusChip(tone: statusTone, label: statusLabel),
                      const SizedBox(width: 8),
                      Expanded(
                        child: Align(
                          alignment: AlignmentDirectional.centerEnd,
                          child: DecoratedBox(
                            decoration: ShapeDecoration(
                              color: dark
                                  ? Colors.white.withValues(alpha: 0.06)
                                  : scheme.onSurface.withValues(alpha: 0.05),
                              shape: const StadiumBorder(),
                            ),
                            child: Padding(
                              padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 4),
                              child: Text(
                                metrics,
                                maxLines: 1,
                                overflow: TextOverflow.ellipsis,
                                style: AppType.tabular(
                                  theme.textTheme.labelSmall!.copyWith(color: colors.textTertiary),
                                ),
                              ),
                            ),
                          ),
                        ),
                      ),
                    ],
                  ),
                  if (t.topPackage case final pkg? when pkg.isNotEmpty) ...[
                    const SizedBox(height: 6),
                    Text(
                      '当前前台：$pkg',
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                      style: theme.textTheme.bodySmall?.copyWith(color: colors.textTertiary),
                    ),
                  ],
                  if (state.reconnectNotice case final notice? when notice.isNotEmpty) ...[
                    const SizedBox(height: 8),
                    DecoratedBox(
                      decoration: ShapeDecoration(
                        color: colors.warningContainer,
                        shape: RoundedSuperellipseBorder(borderRadius: AppShape.radiusMd),
                      ),
                      child: Padding(
                        padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 8),
                        child: Text(
                          notice,
                          style: theme.textTheme.bodySmall?.copyWith(color: colors.onWarningContainer),
                        ),
                      ),
                    ),
                  ],
                  if (state.pendingConfirm case final confirm?) ...[
                    const SizedBox(height: 10),
                    DecoratedBox(
                      key: const ValueKey('skydive-confirm-card'),
                      decoration: ShapeDecoration(
                        color: dark
                            ? Colors.white.withValues(alpha: 0.07)
                            : scheme.primaryContainer.withValues(alpha: 0.35),
                        shape: RoundedSuperellipseBorder(
                          borderRadius: AppShape.radiusMd,
                          side: BorderSide(color: scheme.primary.withValues(alpha: 0.35), width: 0.75),
                        ),
                      ),
                      child: Padding(
                        padding: const EdgeInsets.all(12),
                        child: Column(
                          crossAxisAlignment: CrossAxisAlignment.stretch,
                          children: [
                            Text(
                              '等待你的确认',
                              style: theme.textTheme.labelMedium?.copyWith(color: scheme.primary),
                            ),
                            const SizedBox(height: 4),
                            Text(
                              confirm.prompt,
                              style: theme.textTheme.bodyMedium?.copyWith(height: 1.4),
                            ),
                            const SizedBox(height: 10),
                            Row(
                              mainAxisAlignment: MainAxisAlignment.end,
                              children: [
                                FilledButton.tonal(
                                  key: const ValueKey('skydive-confirm-deny'),
                                  onPressed: () => onResolveConfirm(confirm.commandId, false),
                                  style: _capsuleButtonStyle(
                                    compact: true,
                                    backgroundColor: colors.dangerContainer,
                                    foregroundColor: colors.onDangerContainer,
                                  ),
                                  child: const Text('拒绝'),
                                ),
                                const SizedBox(width: 8),
                                FilledButton(
                                  key: const ValueKey('skydive-confirm-allow'),
                                  onPressed: () => onResolveConfirm(confirm.commandId, true),
                                  style: _capsuleButtonStyle(compact: true),
                                  child: const Text('允许继续'),
                                ),
                              ],
                            ),
                          ],
                        ),
                      ),
                    ),
                  ],
                  if (state.messages.isNotEmpty) ...[
                    const SizedBox(height: 10),
                    DecoratedBox(
                      key: const ValueKey('skydive-messages-box'),
                      decoration: ShapeDecoration(
                        color: dark
                            ? Colors.white.withValues(alpha: 0.04)
                            : scheme.surfaceContainerHighest.withValues(alpha: 0.4),
                        shape: RoundedSuperellipseBorder(
                          borderRadius: AppShape.radiusMd,
                          side: BorderSide(
                            color: scheme.outlineVariant.withValues(alpha: dark ? 0.25 : 0.35),
                            width: 0.5,
                          ),
                        ),
                      ),
                      child: ConstrainedBox(
                        constraints: const BoxConstraints(maxHeight: 168),
                        child: ListView.separated(
                          shrinkWrap: true,
                          padding: const EdgeInsets.all(10),
                          itemCount: state.messages.length,
                          separatorBuilder: (_, _) => const SizedBox(height: 6),
                          itemBuilder: (context, index) {
                            final msg = state.messages[index];
                            final isUser = msg.role == 'user';
                            return Align(
                              alignment: isUser ? AlignmentDirectional.centerEnd : AlignmentDirectional.centerStart,
                              child: DecoratedBox(
                                decoration: ShapeDecoration(
                                  color: isUser
                                      ? scheme.primary.withValues(alpha: dark ? 0.28 : 0.14)
                                      : (dark
                                            ? Colors.white.withValues(alpha: 0.07)
                                            : scheme.surface.withValues(alpha: 0.9)),
                                  shape: RoundedSuperellipseBorder(borderRadius: AppShape.radiusSm),
                                ),
                                child: Padding(
                                  padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 6),
                                  child: Row(
                                    mainAxisSize: MainAxisSize.min,
                                    children: [
                                      if (msg.streaming) ...[
                                        const StatusDot(tone: StatusTone.busy, size: 6),
                                        const SizedBox(width: 6),
                                      ],
                                      Flexible(
                                        child: Text(
                                          msg.text,
                                          style: theme.textTheme.bodySmall?.copyWith(
                                            color: isUser ? scheme.onSurface : scheme.onSurfaceVariant,
                                            height: 1.35,
                                          ),
                                        ),
                                      ),
                                    ],
                                  ),
                                ),
                              ),
                            );
                          },
                        ),
                      ),
                    ),
                  ],
                  const SizedBox(height: 12),
                  _SoftField(
                    controller: taskController,
                    hintText: state.voiceEnabled ? '可留空直接说话，或输入首句文字指令…' : '输入任务指令，例如：打开设置查看电池',
                    minLines: 1,
                    maxLines: 3,
                    onChanged: onTaskChanged,
                  ),
                  const SizedBox(height: 10),
                  SingleChildScrollView(
                    scrollDirection: Axis.horizontal,
                    child: Row(
                      children: [
                        for (final (i, prompt) in quickPrompts.indexed) ...[
                          if (i > 0) const SizedBox(width: 8),
                          CapsuleChoiceChip(
                            label: prompt,
                            selected: selectedQuickPrompt == prompt,
                            onSelected: () => onSelectQuickPrompt(prompt),
                          ),
                        ],
                      ],
                    ),
                  ),
                  if (state.voiceEnabled) ...[
                    const SizedBox(height: 8),
                    Row(
                      children: [
                        Icon(AppIcons.voice, size: 14, color: scheme.primary),
                        const SizedBox(width: 6),
                        Expanded(
                          child: Text(
                            '已开启麦克风，任务可留空直接开口说话',
                            style: theme.textTheme.bodySmall?.copyWith(color: colors.textTertiary),
                          ),
                        ),
                      ],
                    ),
                  ],
                  const SizedBox(height: 14),
                  if (!state.sessionActive)
                    FilledButton.icon(
                      key: const ValueKey('skydive-start-button'),
                      onPressed: onStart,
                      style: _capsuleButtonStyle(),
                      icon: Icon(state.voiceEnabled ? AppIcons.voice : AppIcons.play, size: 18),
                      label: Text(state.voiceEnabled ? '开始语音控屏' : '开始实时控屏'),
                    )
                  else ...[
                    Wrap(
                      spacing: 8,
                      runSpacing: 8,
                      children: [
                        if (state.activeVoiceEnabled) ...[
                          FilledButton.tonalIcon(
                            key: const ValueKey('skydive-mic-mute-button'),
                            onPressed: onToggleMicMute,
                            style: _capsuleButtonStyle(
                              compact: true,
                              backgroundColor: state.micMuted ? colors.warningContainer : null,
                              foregroundColor: state.micMuted ? colors.onWarningContainer : null,
                            ),
                            icon: Icon(state.micMuted ? AppIcons.micMuted : AppIcons.voice, size: 16),
                            label: Text(state.micMuted ? '已静音' : '麦克风'),
                          ),
                          FilledButton.tonalIcon(
                            key: const ValueKey('skydive-speaker-mute-button'),
                            onPressed: onToggleSpeakerMute,
                            style: _capsuleButtonStyle(
                              compact: true,
                              backgroundColor: state.speakerMuted
                                  ? (dark
                                        ? Colors.white.withValues(alpha: 0.08)
                                        : scheme.onSurface.withValues(alpha: 0.08))
                                  : null,
                              foregroundColor: state.speakerMuted ? colors.textTertiary : null,
                            ),
                            icon: const Icon(AppIcons.readAloud, size: 16),
                            label: Text(state.speakerMuted ? '外放静音' : '外放开启'),
                          ),
                          FilledButton.tonalIcon(
                            key: const ValueKey('skydive-audio-clear-button'),
                            onPressed: onSendAudioClear,
                            style: _capsuleButtonStyle(compact: true),
                            icon: const Icon(AppIcons.stop, size: 15),
                            label: const Text('打断播报'),
                          ),
                        ],
                        if (state.drawingCount > 0)
                          FilledButton.tonalIcon(
                            key: const ValueKey('skydive-clear-annotations-button'),
                            onPressed: onClearAnnotations,
                            style: _capsuleButtonStyle(compact: true),
                            icon: const Icon(AppIcons.clearAll, size: 16),
                            label: Text('清除标记 (${state.drawingCount})'),
                          ),
                        FilledButton.tonalIcon(
                          key: const ValueKey('skydive-stop-button'),
                          onPressed: onStop,
                          style: _capsuleButtonStyle(
                            compact: true,
                            backgroundColor: colors.dangerContainer,
                            foregroundColor: colors.onDangerContainer,
                          ),
                          icon: const Icon(AppIcons.stop, size: 16),
                          label: const Text('停止'),
                        ),
                      ],
                    ),
                    const SizedBox(height: 10),
                    Row(
                      children: [
                        Expanded(
                          child: _SoftField(
                            controller: followUpController,
                            hintText: '运行中追加文字指令…',
                            maxLines: 1,
                            textInputAction: TextInputAction.send,
                            onSubmitted: (_) => onSendFollowUp(),
                          ),
                        ),
                        const SizedBox(width: 8),
                        FixButton(label: '发送', onPressed: onSendFollowUp),
                      ],
                    ),
                  ],
                  if (state.lastError case final err? when err.isNotEmpty) ...[
                    const SizedBox(height: 10),
                    Text(err, style: theme.textTheme.bodySmall?.copyWith(color: colors.danger, height: 1.4)),
                  ],
                  if (state.lastStopReason case final reason? when reason.isNotEmpty && !state.sessionActive) ...[
                    const SizedBox(height: 6),
                    Text('上次结束：$reason', style: theme.textTheme.bodySmall?.copyWith(color: colors.textTertiary)),
                  ],
                ],
              ),
            ),
          ],
        ),
        if (state.safetyAlert case final alert?) ...[
          _noteGap,
          PhoneNote(
            tone: NoteTone.danger,
            title: '安全熔断（${alert.code}）',
            text: [
              alert.reason,
              if (alert.packageName != null && alert.packageName!.isNotEmpty) '包名：${alert.packageName}',
            ].join(' · '),
            margin: _noteMargin,
            action: alert.canHandoff ? FixButton(label: '移到主屏接管', onPressed: onHandoff) : null,
          ),
        ],
      ],
    );
  }

  static (StatusTone, String) _phaseBadge(SkydiveState state) => switch (state.phase) {
    'starting' || 'connecting' => (StatusTone.busy, '连接中'),
    'reconnecting' => (StatusTone.warn, '重连中'),
    'streaming' => (StatusTone.ok, state.activeVoiceEnabled ? '语音控屏中' : '运行中'),
    'paused_safety' => (StatusTone.warn, '安全暂停'),
    'stopping' => (StatusTone.busy, '停止中'),
    'stopped' => (StatusTone.idle, '已停止'),
    _ => (StatusTone.idle, '空闲'),
  };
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
    showBriefNotice(context, '已复制授权链接');
  }

  void _submit() {
    final raw = _controller.text.trim();
    if (raw.isEmpty) {
      setState(() => _errorText = '请先粘贴回调链接');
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
            const SheetHeader('粘贴回调链接'),
            Padding(
              padding: const EdgeInsets.symmetric(horizontal: kSheetGutter),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: [
                  Text(
                    '在浏览器完成登录后，复制地址栏的 localhost:1455/auth/callback?... 链接粘贴到下方。',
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
                        label: const Text('从剪贴板粘贴'),
                      ),
                      FilledButton.tonalIcon(
                        onPressed: () => unawaited(_copyAuthorizeUrl()),
                        style: _capsuleButtonStyle(compact: true),
                        icon: const Icon(AppIcons.copy, size: 16),
                        label: const Text('复制授权链接'),
                      ),
                    ],
                  ),
                  const SizedBox(height: 16),
                  FilledButton(
                    onPressed: _submit,
                    style: _capsuleButtonStyle(),
                    child: const Text('完成登录'),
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

class _ProbeCard extends StatelessWidget {
  const _ProbeCard({required this.state, required this.onProbe});

  final SkydiveState state;
  final VoidCallback? onProbe;

  @override
  Widget build(BuildContext context) {
    final result = state.probeResult;
    final colors = DshColors.of(context);
    return ListPageCard(
      title: '协议与 WebRTC 自检',
      children: [
        ListPageRow(
          icon: AppIcons.testConnection,
          title: '/realtime/sd 握手与 ICE 自检',
          subtitle: '校验 H.264 协商、skydive_v1 数据通道与延迟',
          subtitleMaxLines: 2,
          trailing: state.probing
              ? const StatusChip(tone: StatusTone.busy, label: '检测中')
              : FixButton(label: '自检', onPressed: onProbe),
        ),
        if (result != null)
          Padding(
            padding: const EdgeInsets.fromLTRB(16, 0, 16, 12),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                StatusChip(
                  tone: result.ok ? StatusTone.ok : StatusTone.error,
                  label: result.ok ? '联通正常' : '自检失败',
                ),
                const SizedBox(height: 6),
                _buildResultDetail(context, result, colors),
              ],
            ),
          ),
      ],
    );
  }

  Widget _buildResultDetail(BuildContext context, SkydiveProbeResult r, DshColors colors) {
    final style = Theme.of(context).textTheme.bodySmall!;
    if (r.ok) {
      final metrics = [
        if (r.handshakeMs != null) '握手 ${r.handshakeMs}ms',
        if (r.iceMs != null) 'ICE ${r.iceMs}ms',
        if (r.sessionCreatedMs != null) '就绪 ${r.sessionCreatedMs}ms',
        if (r.rttMs != null) 'RTT ${r.rttMs!.toStringAsFixed(0)}ms',
      ].join(' · ');
      return Text(
        [if (metrics.isNotEmpty) metrics, if (r.sessionId != null) 'Session: ${r.sessionId}'].join('\n'),
        style: AppType.tabular(style.copyWith(color: colors.textTertiary, height: 1.5)),
      );
    }
    final hint = _troubleshootHint(r.errorCode, r.errorMessage);
    return Text(
      '${r.errorCode ?? 'error'}：${r.errorMessage ?? '未知错误'}${hint == null ? '' : '\n排障建议：$hint'}',
      style: style.copyWith(color: colors.danger, height: 1.5),
    );
  }

  static String? _troubleshootHint(String? code, String? msg) {
    final merged = '${code ?? ''} ${msg ?? ''}'.toLowerCase();
    if (merged.contains('403') || merged.contains('forbidden')) {
      return '当前账号可能未开通 Plus / Pro 等付费套餐或地区受限。';
    }
    if (merged.contains('401') || merged.contains('unauthorized')) {
      return '登录态已失效，请重新执行浏览器登录。';
    }
    if (merged.contains('ice') || merged.contains('timeout') || merged.contains('udp') || merged.contains('webrtc')) {
      return 'WebRTC 媒体通道未通，请检查代理是否已开启 UDP 转发。';
    }
    return null;
  }
}

class _ActionLogCard extends StatelessWidget {
  const _ActionLogCard({required this.actions, required this.onClear});

  final List<SkydiveActionLogEntry> actions;
  final VoidCallback onClear;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colors = DshColors.of(context);
    return ListPageCard(
      title: '动作流水（最新 ${actions.length} 条）',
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
        ListPageRow(
          icon: AppIcons.clearAll,
          title: '清空流水',
          chevron: false,
          onTap: onClear,
        ),
      ],
    );
  }
}
