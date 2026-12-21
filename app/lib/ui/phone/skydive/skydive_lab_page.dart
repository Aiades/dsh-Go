import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../../../feel/feel.dart';
import '../../../state/phone_state.dart';
import '../../../state/skydive_state.dart';
import '../../common/app_dialog.dart';
import '../../common/brief_notice.dart';
import '../../common/list_page_row.dart';
import '../../shell/page_frame.dart';
import '../../theme/app_icons.dart';
import '../../theme/theme.dart';
import '../dnd_mode_page.dart';
import '../phone_widgets.dart';

/// Skydive 实时视觉控屏实验页（Android 专属）。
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

  static const _quickPrompts = <String>[
    '打开设置查看电池',
    '返回桌面并打开浏览器',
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

  Future<void> _openPasteCallbackDialog() async {
    final session = _ctrl.ensurePendingSession();
    final controller = TextEditingController();
    String? errorText;
    try {
      final submitted = await showAppDialog<bool>(
        context: context,
        builder: (dialog) => StatefulBuilder(
          builder: (dialog, setDialogState) => AlertDialog(
            title: const Text('粘贴回调链接'),
            content: SingleChildScrollView(
              child: Column(
                mainAxisSize: MainAxisSize.min,
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: [
                  Text(
                    '在浏览器完成登录后，复制地址栏的 localhost:1455/auth/callback?... 链接粘贴到下方。',
                    style: Theme.of(dialog).textTheme.bodySmall?.copyWith(color: DshColors.of(dialog).textTertiary),
                  ),
                  const SizedBox(height: 12),
                  TextField(
                    controller: controller,
                    maxLines: 3,
                    minLines: 2,
                    decoration: InputDecoration(
                      hintText: 'http://localhost:1455/auth/callback?code=...&state=...',
                      errorText: errorText,
                      border: const OutlineInputBorder(borderRadius: AppShape.radiusMd),
                    ),
                  ),
                  const SizedBox(height: 8),
                  Wrap(
                    spacing: 8,
                    children: [
                      TextButton.icon(
                        onPressed: () async {
                          final data = await Clipboard.getData(Clipboard.kTextPlain);
                          if (data?.text case final clip? when clip.isNotEmpty) {
                            controller.text = clip.trim();
                            setDialogState(() => errorText = null);
                          }
                        },
                        icon: const Icon(AppIcons.paste, size: 16),
                        label: const Text('从剪贴板粘贴'),
                      ),
                      TextButton.icon(
                        onPressed: () async {
                          await Clipboard.setData(ClipboardData(text: session.authorizeUrl));
                          if (dialog.mounted) showBriefNotice(dialog, '已复制登录链接');
                        },
                        icon: const Icon(AppIcons.copy, size: 16),
                        label: const Text('复制登录链接'),
                      ),
                    ],
                  ),
                ],
              ),
            ),
            actions: [
              TextButton(onPressed: () => Navigator.pop(dialog, false), child: const Text('取消')),
              FilledButton(
                onPressed: () {
                  final raw = controller.text.trim();
                  if (raw.isEmpty) {
                    setDialogState(() => errorText = '请先粘贴回调链接');
                    return;
                  }
                  Navigator.pop(dialog, true);
                },
                child: const Text('完成登录'),
              ),
            ],
          ),
        ),
      );
      if (submitted == true && mounted) {
        final ok = await _ctrl.completeManualCallback(controller.text);
        if (mounted) {
          showBriefNotice(context, ok ? 'ChatGPT 登录成功' : (ref.read(skydiveStateProvider).authNotice ?? '登录失败'));
        }
      }
    } finally {
      controller.dispose();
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
    const gap = SizedBox(height: 20);

    return AppPage.list(
      title: 'Skydive 实时视觉实验室',
      subtitle: const Text('ChatGPT 实时视频流控屏（实验性渠道）'),
      children: [
        _AccountCard(
          state: state,
          onBrowserLogin: state.authBusy ? null : () => unawaited(_startBrowserLogin()),
          onPasteCallback: state.authBusy ? null : () => unawaited(_openPasteCallbackDialog()),
          onCopyAuthUrl: state.pendingSession == null ? null : () => unawaited(_copyAuthorizeUrl()),
          onLogout: state.authBusy ? null : () => unawaited(_ctrl.logout()),
        ),
        gap,
        _ChannelSettingsCard(
          state: state,
          phoneBg: phoneBg,
          onToggleExperimental: (v) => unawaited(_ctrl.setUseAsExperimentalChannel(v)),
          onPickMode: (m) => unawaited(_ctrl.setCaptureMode(m)),
          onOpenDnd: () => Navigator.of(context).push(MaterialPageRoute<void>(builder: (_) => const PhoneDndPage())),
          onPickSpeed: (s) => unawaited(_ctrl.setSpeed(s)),
          onPickReasoning: (r) => unawaited(_ctrl.setReasoning(r)),
          onToggleAllowSettings: (v) => unawaited(_ctrl.setAllowSettings(v)),
          onToggleUiContext: (v) => unawaited(_ctrl.setUiContext(v)),
        ),
        gap,
        _ProbeCard(
          state: state,
          onProbe: state.probing ? null : () => unawaited(_ctrl.runProbe()),
        ),
        gap,
        _LiveTestCard(
          state: state,
          taskController: _taskController,
          initialPkgController: _initialPkgController,
          followUpController: _followUpController,
          quickPrompts: _quickPrompts,
          onStart: state.sessionActive ? null : () => unawaited(_startLiveSession()),
          onStop: () => unawaited(_ctrl.stopSession()),
          onSendFollowUp: () => unawaited(_sendFollowUp()),
          onHandoff: () => unawaited(_ctrl.handoffToMain()),
          onClearLogs: _ctrl.clearActionLog,
        ),
        const SizedBox(height: 24),
      ],
    );
  }
}

class _AccountCard extends StatelessWidget {
  const _AccountCard({
    required this.state,
    required this.onBrowserLogin,
    required this.onPasteCallback,
    required this.onCopyAuthUrl,
    required this.onLogout,
  });

  final SkydiveState state;
  final VoidCallback? onBrowserLogin;
  final VoidCallback? onPasteCallback;
  final VoidCallback? onCopyAuthUrl;
  final VoidCallback? onLogout;

  @override
  Widget build(BuildContext context) {
    final creds = state.credentials;
    final colors = DshColors.of(context);
    final isFree = creds != null && !creds.isPaidPlan;

    final String title;
    final String subtitle;
    if (creds == null) {
      title = '未登录 ChatGPT 账号';
      subtitle = state.callbackListening
          ? '正在监听本地回调 127.0.0.1:1455，请在浏览器完成授权'
          : '使用 ChatGPT 付费账号 OAuth PKCE 登录，凭据仅加密存本机';
    } else {
      title = creds.email ?? '账号 ${creds.accountId}';
      final expiry = _formatExpiry(creds);
      subtitle = '套餐：${creds.planLabel} · 到期：$expiry';
    }

    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        ListPageCard(
          title: 'ChatGPT 账号',
          children: [
            ListPageRow(
              icon: AppIcons.account,
              iconColor: creds == null
                  ? colors.textTertiary
                  : isFree
                  ? colors.warning
                  : colors.success,
              title: title,
              subtitle: subtitle,
              subtitleMaxLines: 2,
              trailing: state.authBusy
                  ? const SizedBox.square(
                      dimension: 18,
                      child: CircularProgressIndicator(strokeWidth: 2, strokeCap: StrokeCap.round),
                    )
                  : null,
            ),
            Padding(
              padding: const EdgeInsets.fromLTRB(16, 4, 16, 12),
              child: Wrap(
                spacing: 8,
                runSpacing: 8,
                children: [
                  FilledButton.tonal(
                    onPressed: onBrowserLogin,
                    child: Text(creds == null ? '浏览器登录' : '重新登录'),
                  ),
                  OutlinedButton(
                    onPressed: onPasteCallback,
                    child: const Text('粘贴回调链接'),
                  ),
                  if (onCopyAuthUrl != null)
                    TextButton(
                      onPressed: onCopyAuthUrl,
                      child: const Text('复制授权链接'),
                    ),
                  if (creds != null)
                    TextButton(
                      onPressed: onLogout,
                      child: Text('退出登录', style: TextStyle(color: colors.danger)),
                    ),
                ],
              ),
            ),
          ],
        ),
        if (isFree)
          const PhoneNote(
            tone: NoteTone.warn,
            title: '套餐提示',
            text: '当前账号为非付费套餐（Free），Skydive 实时通道需要 Plus / Pro / Team 等付费订阅，握手可能返回 403。',
          ),
        if (state.authNotice case final notice? when notice.isNotEmpty)
          PhoneNote(
            tone: notice.contains('失败') ? NoteTone.warn : NoteTone.info,
            text: notice,
          ),
      ],
    );
  }

  static String _formatExpiry(SkydiveCredentials creds) {
    final dt = creds.expiresAtDateTime;
    if (dt == null) return '未知';
    if (creds.isExpired()) return '即将过期/已过期';
    String pad(int n) => n.toString().padLeft(2, '0');
    return '${pad(dt.month)}-${pad(dt.day)} ${pad(dt.hour)}:${pad(dt.minute)}';
  }
}

class _ChannelSettingsCard extends StatelessWidget {
  const _ChannelSettingsCard({
    required this.state,
    required this.phoneBg,
    required this.onToggleExperimental,
    required this.onPickMode,
    required this.onOpenDnd,
    required this.onPickSpeed,
    required this.onPickReasoning,
    required this.onToggleAllowSettings,
    required this.onToggleUiContext,
  });

  final SkydiveState state;
  final PhoneBackgroundStatus phoneBg;
  final ValueChanged<bool> onToggleExperimental;
  final ValueChanged<SkydiveCaptureMode> onPickMode;
  final VoidCallback onOpenDnd;
  final ValueChanged<SkydiveSpeed> onPickSpeed;
  final ValueChanged<SkydiveReasoning> onPickReasoning;
  final ValueChanged<bool> onToggleAllowSettings;
  final ValueChanged<bool> onToggleUiContext;

  @override
  Widget build(BuildContext context) {
    final native = state.nativeStatus;
    final privReady = native.ready ? native.privilegedReady : phoneBg.effectiveReady;
    final privMode = native.ready && native.privilegedMode != 'off'
        ? native.privilegedMode
        : phoneBg.effectiveMode.name;
    final privSubtitle = privReady
        ? '特权通道已就绪（$privMode），后台独立虚拟屏不打扰前台'
        : '需先就绪 Shizuku / 无线 ADB / Root（当前：$privMode 未就绪）';

    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        ListPageCard(
          title: '实验性渠道设置',
          children: [
            MergeSemantics(
              child: ListPageRow(
                icon: AppIcons.running,
                title: '将 Skydive 设为手机操控实验性渠道',
                subtitle: '开启后 mcp__phone__task 优先走 Skydive，未登录自动回落原链路',
                subtitleMaxLines: 2,
                onTap: () => onToggleExperimental(!state.useAsExperimentalChannel),
                trailing: Switch.adaptive(
                  key: const ValueKey('skydive-experimental-switch'),
                  value: state.useAsExperimentalChannel,
                  onChanged: feelToggle(onToggleExperimental),
                ),
              ),
            ),
            MergeSemantics(
              child: ListPageRow(
                icon: AppIcons.unlockSystem,
                title: '放行系统设置（实验）',
                subtitle: '仅放行 com.android.settings，金融与安全系统页仍硬熔断',
                subtitleMaxLines: 2,
                onTap: () => onToggleAllowSettings(!state.allowSettings),
                trailing: Switch.adaptive(
                  value: state.allowSettings,
                  onChanged: feelToggle(onToggleAllowSettings),
                ),
              ),
            ),
            MergeSemantics(
              child: ListPageRow(
                icon: AppIcons.readScreen,
                title: '首帧附带控件提示',
                subtitle: '无障碍可用时附带首屏控件坐标，提高首步点击准确率',
                subtitleMaxLines: 2,
                onTap: () => onToggleUiContext(!state.uiContext),
                trailing: Switch.adaptive(
                  value: state.uiContext,
                  onChanged: feelToggle(onToggleUiContext),
                ),
              ),
            ),
          ],
        ),
        const SizedBox(height: 12),
        ListPageCard(
          title: '采集与注入模式',
          children: [
            _ModeRow(
              selected: state.captureMode == SkydiveCaptureMode.backgroundVirtual,
              title: '后台虚拟屏（特权·免弹窗不打扰）',
              subtitle: privSubtitle,
              onTap: () => onPickMode(SkydiveCaptureMode.backgroundVirtual),
              trailing: !privReady ? FixButton(label: '去配置', onPressed: onOpenDnd) : null,
            ),
            _ModeRow(
              selected: state.captureMode == SkydiveCaptureMode.mainPrivileged,
              title: '主屏特权操控（所见即所得·高精准）',
              subtitle: 'MediaProjection 采主屏 + 特权 InputManager 注入',
              onTap: () => onPickMode(SkydiveCaptureMode.mainPrivileged),
            ),
            _ModeRow(
              selected: state.captureMode == SkydiveCaptureMode.mainA11y,
              title: '主屏无障碍兜底（免特权）',
              subtitle: native.a11yConnected
                  ? 'MediaProjection 采主屏 + 无障碍手势（无障碍已连接）'
                  : 'MediaProjection 采主屏 + 无障碍手势（需开启无障碍服务）',
              onTap: () => onPickMode(SkydiveCaptureMode.mainA11y),
            ),
          ],
        ),
        const SizedBox(height: 12),
        ListPageCard(
          title: '速度与推理档位',
          children: [
            Padding(
              padding: const EdgeInsets.fromLTRB(16, 10, 16, 10),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: [
                  SegmentedButton<SkydiveSpeed>(
                    segments: const [
                      ButtonSegment(value: SkydiveSpeed.standard, label: Text('sd-fast (1×)')),
                      ButtonSegment(value: SkydiveSpeed.ultrafast, label: Text('sd-ultrafast (极速 10×)')),
                    ],
                    selected: {state.speed},
                    onSelectionChanged: (set) => onPickSpeed(set.first),
                  ),
                  const SizedBox(height: 10),
                  SegmentedButton<SkydiveReasoning>(
                    segments: const [
                      ButtonSegment(value: SkydiveReasoning.low, label: Text('推理 低')),
                      ButtonSegment(value: SkydiveReasoning.medium, label: Text('推理 中')),
                      ButtonSegment(value: SkydiveReasoning.high, label: Text('推理 高')),
                    ],
                    selected: {state.reasoning},
                    onSelectionChanged: (set) => onPickReasoning(set.first),
                  ),
                ],
              ),
            ),
          ],
        ),
      ],
    );
  }
}

class _ModeRow extends StatelessWidget {
  const _ModeRow({
    required this.selected,
    required this.title,
    required this.subtitle,
    required this.onTap,
    this.trailing,
  });

  final bool selected;
  final String title;
  final String subtitle;
  final VoidCallback onTap;
  final Widget? trailing;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return ListPageRow(
      icon: selected ? AppIcons.radioOn : AppIcons.radioOff,
      iconColor: selected ? scheme.primary : null,
      title: title,
      subtitle: subtitle,
      subtitleMaxLines: 2,
      trailing: trailing,
      chevron: false,
      onTap: onTap,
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
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        ListPageCard(
          title: 'POC 1 协议与网络联通自检',
          children: [
            ListPageRow(
              icon: AppIcons.testConnection,
              title: '/realtime/sd 握手 + WebRTC ICE',
              subtitle: '校验 H.264 协商、skydive_v1 数据通道与 session.created',
              subtitleMaxLines: 2,
              trailing: state.probing
                  ? const SizedBox.square(
                      dimension: 20,
                      child: CircularProgressIndicator(strokeWidth: 2, strokeCap: StrokeCap.round),
                    )
                  : FixButton(label: '自检', onPressed: onProbe),
            ),
            if (result != null)
              Padding(
                padding: const EdgeInsets.fromLTRB(16, 4, 16, 12),
                child: _buildResultText(context, result, colors),
              ),
          ],
        ),
      ],
    );
  }

  Widget _buildResultText(BuildContext context, SkydiveProbeResult r, DshColors colors) {
    final style = Theme.of(context).textTheme.bodySmall;
    if (r.ok) {
      final metrics = [
        if (r.handshakeMs != null) '握手 ${r.handshakeMs}ms',
        if (r.iceMs != null) 'ICE ${r.iceMs}ms',
        if (r.sessionCreatedMs != null) '就绪 ${r.sessionCreatedMs}ms',
        if (r.rttMs != null) 'RTT ${r.rttMs!.toStringAsFixed(0)}ms',
      ].join(' · ');
      return Text(
        '联通成功${metrics.isEmpty ? '' : '（$metrics）'}'
        '${r.sessionId != null ? '\nSession: ${r.sessionId}' : ''}',
        style: AppType.tabular(style!.copyWith(color: colors.success, height: 1.5)),
      );
    }
    final hint = _troubleshootHint(r.errorCode, r.errorMessage);
    return Text(
      '自检失败（${r.errorCode ?? 'error'}）：${r.errorMessage ?? '未知错误'}${hint == null ? '' : '\n排障建议：$hint'}',
      style: style?.copyWith(color: colors.danger, height: 1.5),
    );
  }

  static String? _troubleshootHint(String? code, String? msg) {
    final merged = '${code ?? ''} ${msg ?? ''}'.toLowerCase();
    if (merged.contains('403') || merged.contains('forbidden')) {
      return '当前账号可能未开通 Plus/Pro 等付费套餐或地区受限。';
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

class _LiveTestCard extends StatelessWidget {
  const _LiveTestCard({
    required this.state,
    required this.taskController,
    required this.initialPkgController,
    required this.followUpController,
    required this.quickPrompts,
    required this.onStart,
    required this.onStop,
    required this.onSendFollowUp,
    required this.onHandoff,
    required this.onClearLogs,
  });

  final SkydiveState state;
  final TextEditingController taskController;
  final TextEditingController initialPkgController;
  final TextEditingController followUpController;
  final List<String> quickPrompts;
  final VoidCallback? onStart;
  final VoidCallback onStop;
  final VoidCallback onSendFollowUp;
  final VoidCallback onHandoff;
  final VoidCallback onClearLogs;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colors = DshColors.of(context);
    final t = state.telemetry;
    final sizeText = t.width > 0 && t.height > 0 ? '${t.width}×${t.height}' : '—';
    final statusStrip = [
      state.phase,
      '${t.fps.toStringAsFixed(1)} fps',
      sizeText,
      if (t.framesSent > 0) '${t.framesSent} 帧',
      if (t.rttMs != null) '${t.rttMs!.toStringAsFixed(0)}ms',
      if (t.topPackage != null && t.topPackage!.isNotEmpty) t.topPackage!,
    ].join(' · ');

    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        ListPageCard(
          title: 'POC 2 真机实时控屏测试',
          children: [
            Padding(
              padding: const EdgeInsets.fromLTRB(16, 10, 16, 12),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: [
                  TextField(
                    controller: taskController,
                    maxLines: 2,
                    minLines: 1,
                    decoration: const InputDecoration(
                      labelText: '任务指令',
                      hintText: '例如：打开设置查看电池',
                      border: OutlineInputBorder(borderRadius: AppShape.radiusMd),
                    ),
                  ),
                  const SizedBox(height: 8),
                  Wrap(
                    spacing: 8,
                    runSpacing: 6,
                    children: [
                      for (final prompt in quickPrompts)
                        ActionChip(
                          label: Text(prompt),
                          onPressed: () => taskController.text = prompt,
                        ),
                    ],
                  ),
                  if (state.captureMode == SkydiveCaptureMode.backgroundVirtual) ...[
                    const SizedBox(height: 10),
                    TextField(
                      controller: initialPkgController,
                      decoration: const InputDecoration(
                        labelText: '后台屏初始启动包名（可选）',
                        hintText: '如 com.android.settings，留空则由模型自主启动',
                        border: OutlineInputBorder(borderRadius: AppShape.radiusMd),
                      ),
                    ),
                  ],
                  const SizedBox(height: 12),
                  Row(
                    children: [
                      Expanded(
                        child: FilledButton.icon(
                          onPressed: onStart,
                          icon: const Icon(AppIcons.play, size: 18),
                          label: const Text('开始实时试验'),
                        ),
                      ),
                      const SizedBox(width: 10),
                      FilledButton.tonalIcon(
                        onPressed: onStop,
                        style: state.sessionActive
                            ? FilledButton.styleFrom(
                                backgroundColor: colors.dangerContainer,
                                foregroundColor: colors.onDangerContainer,
                              )
                            : null,
                        icon: const Icon(AppIcons.stop, size: 18),
                        label: const Text('立即停止'),
                      ),
                    ],
                  ),
                  if (state.sessionActive) ...[
                    const SizedBox(height: 10),
                    Row(
                      children: [
                        Expanded(
                          child: TextField(
                            controller: followUpController,
                            textInputAction: TextInputAction.send,
                            onSubmitted: (_) => onSendFollowUp(),
                            decoration: const InputDecoration(
                              isDense: true,
                              hintText: '运行中追加指令（input.text.append）',
                              border: OutlineInputBorder(borderRadius: AppShape.radiusMd),
                            ),
                          ),
                        ),
                        const SizedBox(width: 8),
                        FixButton(label: '发送', onPressed: onSendFollowUp),
                      ],
                    ),
                  ],
                  const SizedBox(height: 10),
                  Text(
                    statusStrip,
                    style: AppType.tabular(theme.textTheme.bodySmall!.copyWith(color: colors.textTertiary)),
                  ),
                  if (state.lastError case final err? when err.isNotEmpty) ...[
                    const SizedBox(height: 6),
                    Text(err, style: theme.textTheme.bodySmall?.copyWith(color: colors.danger)),
                  ],
                  if (state.lastStopReason case final reason? when reason.isNotEmpty && !state.sessionActive) ...[
                    const SizedBox(height: 4),
                    Text('上次停止：$reason', style: theme.textTheme.bodySmall?.copyWith(color: colors.textTertiary)),
                  ],
                ],
              ),
            ),
          ],
        ),
        if (state.safetyAlert case final alert?)
          PhoneNote(
            tone: NoteTone.danger,
            title: '安全熔断（${alert.code}）',
            text: [
              alert.reason,
              if (alert.packageName != null && alert.packageName!.isNotEmpty) '包名：${alert.packageName}',
            ].join(' · '),
            action: alert.canHandoff ? FixButton(label: '移到主屏接管', onPressed: onHandoff) : null,
          ),
        if (state.actions.isNotEmpty) ...[
          const SizedBox(height: 12),
          ListPageCard(
            title: '动作与事件流水（最新 ${state.actions.length} 条）',
            children: [
              Padding(
                padding: const EdgeInsets.fromLTRB(14, 8, 14, 8),
                child: ConstrainedBox(
                  constraints: const BoxConstraints(maxHeight: 220),
                  child: ListView.separated(
                    shrinkWrap: true,
                    itemCount: state.actions.length,
                    separatorBuilder: (_, _) => const SizedBox(height: 4),
                    itemBuilder: (context, index) {
                      final entry = state.actions[index];
                      final failed = entry.status != 'succeeded';
                      final time =
                          '${entry.at.hour.toString().padLeft(2, '0')}:'
                          '${entry.at.minute.toString().padLeft(2, '0')}:'
                          '${entry.at.second.toString().padLeft(2, '0')}';
                      final line = [
                        time,
                        entry.commandType,
                        if (entry.summary.isNotEmpty) entry.summary,
                        if (failed) '[${entry.code ?? entry.status}]',
                      ].join(' · ');
                      return Text(
                        line,
                        style: theme.textTheme.bodySmall?.copyWith(
                          fontFamily: AppType.monoFamily,
                          fontFamilyFallback: AppType.monoFallback,
                          color: failed ? colors.danger : theme.colorScheme.onSurfaceVariant,
                        ),
                      );
                    },
                  ),
                ),
              ),
              Align(
                alignment: AlignmentDirectional.centerEnd,
                child: TextButton(onPressed: onClearLogs, child: const Text('清空流水')),
              ),
            ],
          ),
        ],
      ],
    );
  }
}
