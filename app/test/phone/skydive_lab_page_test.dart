import 'dart:async';
import 'dart:typed_data';

import 'package:dsh_app/runtime/runtime_state.dart';
import 'package:dsh_app/state/skydive_state.dart';
import 'package:dsh_app/state/voice_state.dart';
import 'package:dsh_app/ui/common/capsule_chip.dart';
import 'package:dsh_app/ui/common/segmented_pill.dart';
import 'package:dsh_app/ui/common/status_chip.dart';
import 'package:dsh_app/ui/phone/phone_widgets.dart';
import 'package:dsh_app/ui/phone/skydive/skydive_lab_page.dart';
import 'package:dsh_app/ui/theme/app_icons.dart';
import 'package:dsh_app/ui/theme/motion.dart';
import 'package:dsh_app/voice/voice_bridge.dart';
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:shared_preferences/shared_preferences.dart';

import '../shell/golden_harness.dart';
import 'harness.dart';
import 'support.dart';

class _MemCredStore implements SkydiveCredentialStore {
  _MemCredStore([this.current]);
  SkydiveCredentials? current;

  @override
  Future<SkydiveCredentials?> read() async => current;

  @override
  Future<void> write(SkydiveCredentials credentials) async => current = credentials;

  @override
  Future<void> clear() async => current = null;
}

class _LabFakeVoiceBridge implements VoiceBridge {
  _LabFakeVoiceBridge(this.permission);

  VoicePermission permission;
  int requestCount = 0;
  int openSettingsCount = 0;

  @override
  Future<VoicePermission> requestPermission() async {
    requestCount++;
    return permission;
  }

  @override
  Future<void> openSettings() async {
    openSettingsCount++;
  }

  @override
  Future<VoiceCapabilities> capabilities() async => VoiceCapabilities.none;

  @override
  Stream<VoiceEvent> get events => const Stream<VoiceEvent>.empty();

  @override
  Future<void> startRecognizer({String? language}) async {}

  @override
  Future<void> startRecorder({required int maxSeconds}) async {}

  @override
  Future<Uint8List?> stop() async => null;

  @override
  Future<void> cancel() async {}
}

class _LabFakeChannel extends SkydiveChannel {
  _LabFakeChannel(this._events, {this.overlayAvailable = true});

  final Stream<SkydiveEvent> _events;
  final bool overlayAvailable;
  final List<Map<String, Object?>> starts = [];
  final List<bool> micMutes = [];
  final List<bool> speakerMutes = [];
  final List<(String, bool)> resolvedConfirms = [];
  int clearAnnotationsCalls = 0;
  int audioClearCalls = 0;
  int openOverlaySettingsCalls = 0;
  int stopCalls = 0;
  final instructions = <String>[];
  Completer<bool>? nextSend;

  @override
  Future<bool> sendInstruction(String text) {
    instructions.add(text);
    return nextSend?.future ?? Future.value(true);
  }

  @override
  Future<bool> handoffToMain() async => false;

  @override
  Stream<SkydiveEvent> get events => _events;

  @override
  Future<SkydiveNativeStatus> status() async => SkydiveNativeStatus(
    ready: true,
    privilegedMode: 'shizuku',
    privilegedReady: true,
    a11yConnected: overlayAvailable,
    recommendedStreamWidth: 480,
    recommendedStreamHeight: 1056,
    micPermissionGranted: true,
    overlayMode: overlayAvailable ? 'accessibility' : 'none',
    overlayAvailable: overlayAvailable,
  );

  @override
  Future<SkydiveStartResult> startSession({
    required String accessToken,
    String? accountId,
    required String prompt,
    SkydiveCaptureMode captureMode = SkydiveCaptureMode.backgroundVirtual,
    SkydiveSpeed speed = SkydiveSpeed.standard,
    SkydiveReasoning reasoning = SkydiveReasoning.low,
    String? model,
    bool once = false,
    int? maxDurationSec,
    String? initialPackage,
    bool allowSettings = false,
    bool uiContext = true,
    bool voiceEnabled = false,
    bool voicePlayback = true,
    bool drawingEnabled = true,
    bool overlayEnabled = true,
    bool pointerEnabled = true,
  }) async {
    starts.add({
      'prompt': prompt,
      'captureMode': captureMode.wire,
      'speed': speed.wire,
      'reasoning': reasoning.wire,
      'maxDurationSec': maxDurationSec,
      'uiContext': uiContext,
      'voiceEnabled': voiceEnabled,
      'voicePlayback': voicePlayback,
      'drawingEnabled': drawingEnabled,
      'overlayEnabled': overlayEnabled,
      'pointerEnabled': pointerEnabled,
    });
    return const SkydiveStartResult(ok: true, sessionId: 'sd_lab_1');
  }

  @override
  Future<bool> setMicMuted(bool muted) async {
    micMutes.add(muted);
    return true;
  }

  @override
  Future<bool> setSpeakerMuted(bool muted) async {
    speakerMutes.add(muted);
    return true;
  }

  @override
  Future<bool> clearAnnotations() async {
    clearAnnotationsCalls++;
    return true;
  }

  @override
  Future<bool> resolveConfirm({required String commandId, required bool approved}) async {
    resolvedConfirms.add((commandId, approved));
    return true;
  }

  @override
  Future<bool> sendAudioClear() async {
    audioClearCalls++;
    return true;
  }

  @override
  Future<bool> openOverlaySettings() async {
    openOverlaySettingsCalls++;
    return true;
  }

  @override
  Future<SkydiveProbeResult> probe({
    required String accessToken,
    String? accountId,
    SkydiveSpeed speed = SkydiveSpeed.standard,
    SkydiveReasoning reasoning = SkydiveReasoning.low,
    String? model,
  }) async => const SkydiveProbeResult(
    ok: true,
    sessionId: 'sd_probe_1',
    handshakeMs: 112,
    iceMs: 48,
    sessionCreatedMs: 190,
    rttMs: 36,
  );

  @override
  Future<bool> stopSession() async {
    stopCalls++;
    return true;
  }
}

Future<void> _pumpLab(
  WidgetTester tester, {
  required _LabFakeChannel channel,
  required _LabFakeVoiceBridge voice,
  Size size = const Size(390, 2200),
  Brightness brightness = Brightness.light,
  bool animations = false,
  SkydiveCredentials? creds,
}) async {
  tester.view.devicePixelRatio = 2;
  tester.view.physicalSize = size * 2;
  tester.view.padding = const FakeViewPadding(top: 32 * 2, bottom: 24 * 2);
  tester.view.viewPadding = const FakeViewPadding(top: 32 * 2, bottom: 24 * 2);
  addTearDown(tester.view.reset);

  final fakePhone = FakePhoneNative()..install();
  addTearDown(removePhoneNative);
  final runtime = PhoneTestRuntime(const LocalRuntimeState(loaded: true, status: runningRuntime));
  final auth = SkydiveAuthService(store: _MemCredStore(creds), nowUnixSecs: () => 1000);

  await tester.pumpWidget(
    goldenApp(
      home: const AppMotionScope(fluid: true, child: SkydiveLabPage()),
      animations: animations,
      brightness: brightness,
      overrides: [
        ...phoneOverrides(runtime),
        skydiveChannelProvider.overrideWithValue(channel),
        skydiveAuthServiceProvider.overrideWithValue(auth),
        voiceBridgeProvider.overrideWithValue(voice),
      ],
    ),
  );
  await settlePhone(tester);
  expect(fakePhone.calls, isNotEmpty);
}

Future<void> _startPhoneSession(
  WidgetTester tester,
  _LabFakeChannel channel,
  Brightness brightness, {
  bool animations = false,
}) async {
  await _pumpLab(
    tester,
    channel: channel,
    voice: _LabFakeVoiceBridge(VoicePermission.granted),
    size: const Size(390, 844),
    brightness: brightness,
    animations: animations,
    creds: const SkydiveCredentials(
      accessToken: 'tok_lab',
      accountId: 'acct_lab',
      planType: 'plus',
      expiresAt: 9999999999,
    ),
  );
  expect(find.byKey(const ValueKey('skydive-account-button')).hitTestable(), findsOneWidget);
  await tester.tap(find.text('打开设置查看电池'));
  await settlePhone(tester);
  await tester.tap(find.byKey(const ValueKey('skydive-start-button')));
  await settlePhone(tester);
  expect(channel.starts, hasLength(1));
  expect(find.byKey(const ValueKey('skydive-send')).hitTestable(), findsOneWidget);
}

void main() {
  setUp(() => SharedPreferences.setMockInitialValues({}));

  testWidgets('uses native dsh-Go widgets (SegmentedPill, CapsuleChoiceChip, sheet mode picker) and zero legacy M3 clutter', (
    tester,
  ) async {
    final events = StreamController<SkydiveEvent>.broadcast();
    addTearDown(events.close);
    final channel = _LabFakeChannel(events.stream);
    final voice = _LabFakeVoiceBridge(VoicePermission.granted);

    await _pumpLab(
      tester,
      channel: channel,
      voice: voice,
      creds: const SkydiveCredentials(
        accessToken: 'tok_ui',
        accountId: 'acct_ui',
        email: 'tester@example.com',
        planType: 'pro',
        expiresAt: 9999999999,
      ),
    );

    // Zero foreign Material 3 widgets on the redesigned lab page.
    expect(find.byType(SegmentedButton<SkydiveSpeed>), findsNothing);
    expect(find.byType(SegmentedButton<SkydiveReasoning>), findsNothing);
    expect(find.byType(ActionChip), findsNothing);
    expect(find.byType(OutlinedButton), findsNothing);

    // Native dsh-Go controls present.
    expect(find.byType(SegmentedPill<SkydiveSpeed>), findsOneWidget);
    expect(find.byType(SegmentedPill<SkydiveReasoning>), findsOneWidget);
    expect(find.byType(CapsuleChoiceChip), findsNWidgets(3));
    expect(find.byType(StatusChip), findsWidgets);
    expect(find.byType(PhoneOptionsFold), findsOneWidget);

    // Tap SegmentedPill segments and quick prompt CapsuleChoiceChip.
    expect(find.text('极速模式会消耗更多额度'), findsOneWidget);
    await tester.tap(find.text('极速'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('高'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('打开设置查看电池'));
    await tester.pumpAndSettle();

    // Open native bottom sheet to pick capture mode.
    await tester.tap(find.byKey(const ValueKey('skydive-capture-mode-row')));
    await tester.pumpAndSettle();
    expect(find.text('主屏特权操控（所见即所得）'), findsOneWidget);
    await tester.tap(find.text('主屏特权操控（所见即所得）'));
    await tester.pumpAndSettle();
    expect(find.text('主屏特权'), findsOneWidget);

    // Start live session and verify chosen speed/reasoning/mode/prompt were forwarded.
    await tester.tap(find.byKey(const ValueKey('skydive-start-button')));
    await settlePhone(tester);
    expect(channel.starts, hasLength(1));
    expect(channel.starts.single['speed'], 'ultrafast');
    expect(channel.starts.single['reasoning'], 'high');
    expect(channel.starts.single['captureMode'], 'main_privileged');
    expect(channel.starts.single['prompt'], '打开设置查看电池');
    expect(channel.starts.single['voiceEnabled'], isFalse);
  });

  testWidgets('voice switch handles blocked permission and live voice controls (mute mic/speaker & blank prompt start)', (
    tester,
  ) async {
    final events = StreamController<SkydiveEvent>.broadcast();
    addTearDown(events.close);
    final channel = _LabFakeChannel(events.stream);
    final voice = _LabFakeVoiceBridge(VoicePermission.blocked);

    await _pumpLab(
      tester,
      channel: channel,
      voice: voice,
      creds: const SkydiveCredentials(
        accessToken: 'tok_voice',
        accountId: 'acct_voice',
        email: 'voice@example.com',
        planType: 'plus',
        expiresAt: 9999999999,
      ),
    );

    // 1) Toggle voice with blocked permission -> stays off and offers 去设置 capsule.
    await tester.tap(find.byKey(const ValueKey('skydive-voice-switch')));
    await tester.pumpAndSettle();
    expect(voice.requestCount, 1);
    expect(tester.widget<Switch>(find.byKey(const ValueKey('skydive-voice-switch'))).value, isFalse);
    expect(find.text('去设置'), findsOneWidget);
    await tester.tap(find.text('去设置'));
    await tester.pumpAndSettle();
    expect(voice.openSettingsCount, 1);

    // 2) Grant permission -> switch turns on, playback row expands, CTA becomes 开始语音控屏.
    voice.permission = VoicePermission.granted;
    await tester.tap(find.byKey(const ValueKey('skydive-voice-switch')));
    await tester.pumpAndSettle();
    expect(tester.widget<Switch>(find.byKey(const ValueKey('skydive-voice-switch'))).value, isTrue);
    expect(find.text('播放模型语音回复'), findsOneWidget);
    expect(find.text('开始语音控屏'), findsOneWidget);

    // 3) Start with empty prompt in voice mode -> succeeds and shows live mic/speaker mute capsules.
    await tester.tap(find.byKey(const ValueKey('skydive-start-button')));
    await settlePhone(tester);
    expect(channel.starts, hasLength(1));
    expect(channel.starts.single['prompt'], '');
    expect(channel.starts.single['voiceEnabled'], isTrue);
    expect(channel.starts.single['voicePlayback'], isTrue);

    expect(find.byKey(const ValueKey('skydive-mic-mute-button')), findsOneWidget);
    expect(find.byKey(const ValueKey('skydive-speaker-mute-button')), findsOneWidget);

    // While session is active, voice, playback, drawing & overlay switches are locked to prevent state mismatch (R15).
    expect(tester.widget<Switch>(find.byKey(const ValueKey('skydive-voice-switch'))).onChanged, isNull);
    expect(tester.widget<Switch>(find.byKey(const ValueKey('skydive-voice-playback-switch'))).onChanged, isNull);
    expect(tester.widget<Switch>(find.byKey(const ValueKey('skydive-drawing-switch'))).onChanged, isNull);
    expect(tester.widget<Switch>(find.byKey(const ValueKey('skydive-overlay-switch'))).onChanged, isNull);
    expect(find.text('会话运行中，停止后可切换'), findsOneWidget);

    await tester.tap(find.byKey(const ValueKey('skydive-mic-mute-button')));
    await tester.pumpAndSettle();
    expect(channel.micMutes, [true]);
    expect(find.text('已静音'), findsOneWidget);

    await tester.tap(find.byKey(const ValueKey('skydive-speaker-mute-button')));
    await tester.pumpAndSettle();
    expect(channel.speakerMutes, [true]);
    expect(find.text('外放静音'), findsOneWidget);

    await tester.tap(find.byKey(const ValueKey('skydive-stop-button')));
    await tester.pumpAndSettle();
    expect(channel.stopCalls, 1);

    // After stopping, voice, drawing & overlay switches unlock again.
    expect(tester.widget<Switch>(find.byKey(const ValueKey('skydive-voice-switch'))).onChanged, isNotNull);
    expect(tester.widget<Switch>(find.byKey(const ValueKey('skydive-drawing-switch'))).onChanged, isNotNull);
    expect(tester.widget<Switch>(find.byKey(const ValueKey('skydive-overlay-switch'))).onChanged, isNotNull);
  });

  testWidgets('paste callback sheet disposes controller cleanly across exit animation without error', (tester) async {
    final events = StreamController<SkydiveEvent>.broadcast();
    addTearDown(events.close);
    final channel = _LabFakeChannel(events.stream);
    final voice = _LabFakeVoiceBridge(VoicePermission.granted);

    await _pumpLab(tester, channel: channel, voice: voice, creds: null);

    // Open paste callback sheet from logged-out card.
    await tester.tap(find.text('粘贴回调链接'));
    await tester.pumpAndSettle();
    expect(find.text('完成登录'), findsOneWidget);

    // Submit empty input shows validation message, then dismiss sheet cleanly during exit animation.
    await tester.tap(find.text('完成登录'));
    await tester.pump();
    expect(find.text('请先粘贴回调链接'), findsOneWidget);

    // Pop the sheet and pump through full exit transition to verify zero TextEditingController use-after-dispose.
    Navigator.of(tester.element(find.text('完成登录'))).pop();
    await tester.pump(const Duration(milliseconds: 50));
    await tester.pumpAndSettle();
    expect(tester.takeException(), isNull);
  });

  testWidgets('full interactive controls: overlay prompt, live messages, confirm card, clear annotations, audio clear', (
    tester,
  ) async {
    final events = StreamController<SkydiveEvent>.broadcast();
    addTearDown(events.close);
    final channel = _LabFakeChannel(events.stream, overlayAvailable: false);
    final voice = _LabFakeVoiceBridge(VoicePermission.granted);

    await _pumpLab(
      tester,
      channel: channel,
      voice: voice,
      creds: const SkydiveCredentials(
        accessToken: 'tok_full',
        accountId: 'acct_full',
        email: 'full@example.com',
        planType: 'pro',
        expiresAt: 9999999999,
      ),
    );

    // Drawing & overlay switches default to true; missing overlay permission shows 去开启 prompt.
    expect(tester.widget<Switch>(find.byKey(const ValueKey('skydive-drawing-switch'))).value, isTrue);
    expect(tester.widget<Switch>(find.byKey(const ValueKey('skydive-overlay-switch'))).value, isTrue);
    expect(find.byKey(const ValueKey('skydive-overlay-permission-note')), findsOneWidget);
    await tester.tap(find.text('去开启'));
    await tester.pumpAndSettle();
    expect(channel.openOverlaySettingsCalls, 1);

    // Enable voice and start interactive session (passes maxDurationSec: 0).
    await tester.tap(find.byKey(const ValueKey('skydive-voice-switch')));
    await tester.pumpAndSettle();
    await tester.tap(find.byKey(const ValueKey('skydive-start-button')));
    await settlePhone(tester);
    expect(channel.starts.single['maxDurationSec'], 0);
    expect(channel.starts.single['drawingEnabled'], isTrue);
    expect(channel.starts.single['overlayEnabled'], isTrue);
    expect(channel.starts.single['pointerEnabled'], isTrue);

    // Emit streaming label, confirmation request, drawing count, and reconnect notice.
    events.add(const SkydiveLabelEvent(text: '我已找到设置开关', streaming: true, labelId: 'lbl_1'));
    events.add(const SkydiveConfirmRequestEvent(commandId: 'cfm_42', prompt: '确认打开蓝牙吗？'));
    events.add(const SkydiveDrawingStateEvent(count: 3));
    events.add(const SkydiveReconnectEvent(attempt: 1, maxAttempts: 5, reason: 'webrtc_failed'));
    await tester.pumpAndSettle();

    expect(find.byKey(const ValueKey('skydive-messages-box')), findsOneWidget);
    expect(find.text('我已找到设置开关'), findsOneWidget);
    expect(find.byKey(const ValueKey('skydive-confirm-card')), findsOneWidget);
    expect(find.text('确认打开蓝牙吗？'), findsOneWidget);
    expect(find.text('清除标记 (3)'), findsOneWidget);
    expect(find.text('打断播报'), findsOneWidget);
    expect(find.text('重连中'), findsOneWidget);

    await tester.tap(find.byKey(const ValueKey('skydive-confirm-allow')));
    await tester.pumpAndSettle();
    expect(channel.resolvedConfirms, [('cfm_42', true)]);
    expect(find.byKey(const ValueKey('skydive-confirm-card')), findsNothing);

    await tester.tap(find.byKey(const ValueKey('skydive-clear-annotations-button')));
    await tester.pumpAndSettle();
    expect(channel.clearAnnotationsCalls, 1);

    await tester.tap(find.byKey(const ValueKey('skydive-audio-clear-button')));
    await tester.pumpAndSettle();
    expect(channel.audioClearCalls, 1);
  });

  testWidgets('follow-up drafts wait for connection and protect edits across send replies', (tester) async {
    final events = StreamController<SkydiveEvent>.broadcast();
    addTearDown(events.close);
    final channel = _LabFakeChannel(events.stream);
    await _startPhoneSession(tester, channel, Brightness.light);

    final send = find.byKey(const ValueKey('skydive-send'));
    final draft = find.byType(TextField).first;
    await tester.enterText(draft, '  回到桌面  ');
    expect(tester.widget<IconButton>(send).onPressed, isNull);
    events.add(const SkydivePhaseEvent(phase: 'streaming'));
    await settlePhone(tester);

    final sending = channel.nextSend = Completer<bool>();
    await tester.tap(send);
    await tester.pump();
    expect(tester.widget<IconButton>(send).onPressed, isNull);
    expect(channel.instructions, ['回到桌面']);
    await tester.enterText(draft, '查看系统版本');
    sending.complete(true);
    await settlePhone(tester);
    expect(tester.widget<TextField>(draft).controller!.text, '查看系统版本');

    channel.nextSend = Completer<bool>()..complete(false);
    await tester.tap(send);
    await settlePhone(tester);
    expect(tester.widget<TextField>(draft).controller!.text, '查看系统版本');
    expect(find.text('未能发送，已保留输入内容'), findsWidgets);
    channel.nextSend = null;
    await tester.tap(send);
    await settlePhone(tester);
    expect(tester.widget<TextField>(draft).controller!.text, isEmpty);
  });

  testWidgets('streaming captions preserve history position and isolate fast updates', (tester) async {
    final events = StreamController<SkydiveEvent>.broadcast();
    addTearDown(events.close);
    await _startPhoneSession(tester, _LabFakeChannel(events.stream), Brightness.dark);
    events.add(const SkydivePhaseEvent(phase: 'streaming'));
    await settlePhone(tester);
    expect(find.text('正在与 ChatGPT 共享所选屏幕'), findsOneWidget);
    expect(find.byKey(const ValueKey('skydive-account-button')), findsNothing);
    events.add(const SkydiveLabelEvent(text: '当前电量 18%，省电模式未开启。', labelId: 'battery'));
    events.add(const SkydiveConfirmRequestEvent(commandId: 'cfm', prompt: '是否开启省电模式？后台同步可能会暂停。'));
    await tester.pumpAndSettle();
    expect(find.byKey(const ValueKey('skydive-confirm-deny')).hitTestable(), findsOneWidget);
    await tester.tap(find.byKey(const ValueKey('skydive-confirm-deny')));
    await tester.pumpAndSettle();
    final voice = find.byKey(const ValueKey('skydive-voice-switch'));
    final previous = tester.widget<Switch>(voice);
    const captions = [
      '正在查看耗电统计', '上次充电到现在', '已使用 7 小时', '亮屏 3 小时',
      '按耗电量排序', '查看后台用电', '已找到主要耗电应用', '地图占比 22%',
      '浏览器占比 15%', '检查屏幕亮度', '自动亮度已开启', '核对电池健康度',
      '电池状态正常', '未连接充电器', '正在估算剩余时间', '预计还能使用 2 小时',
    ];
    for (var i = 0; i < captions.length; i++) {
      events.add(SkydiveLabelEvent(
        text: captions[i],
        streaming: i == 15,
        labelId: 'label_$i',
        timestampMs: DateTime(2026, 1, 1, 18, 20 + i ~/ 2).millisecondsSinceEpoch,
      ));
    }
    events.add(const SkydiveTelemetryEvent(
      fps: 10, width: 480, height: 1056, framesSent: 100, keyFramesSent: 5, rttMs: 38,
    ));
    await tester.pumpAndSettle();
    expect(tester.widget<Switch>(voice), same(previous));
    expect(find.textContaining('100 帧'), findsOneWidget);
    expect(find.text(captions.last).hitTestable(), findsOneWidget);
    expect(find.textContaining(captions[14]), findsNothing);
    final compact = find.byKey(const ValueKey('skydive-messages-box'));
    expect(tester.getSize(compact).height, lessThan(90));
    expect(find.descendant(of: compact, matching: find.byIcon(AppIcons.generating)), findsNothing);
    expect(find.descendant(of: compact, matching: find.byIcon(AppIcons.steer)), findsNothing);
    expect(tester.getTopLeft(find.text(captions.last)).dx, tester.getTopLeft(compact).dx);
    await tester.tap(find.byKey(const ValueKey('skydive-history-toggle')));
    await tester.pumpAndSettle();
    final timeline = find.byKey(const ValueKey('skydive-history'));
    expect(find.descendant(of: timeline, matching: find.byType(Icon)), findsNothing);
    expect(tester.getTopLeft(find.text(captions.last)).dx, tester.getTopLeft(timeline).dx);
    expect(find.textContaining(captions[14]).hitTestable(), findsOneWidget);
    await tester.drag(timeline, const Offset(0, 170));
    await tester.pumpAndSettle();
    events.add(const SkydiveLabelEvent(text: '预计还能使用 2 小时 10 分钟', streaming: false, labelId: 'label_15'));
    await tester.pumpAndSettle();
    expect(find.text('预计还能使用 2 小时 10 分钟').hitTestable(), findsNothing);
    await tester.tap(find.text('回到最新消息'));
    await tester.pumpAndSettle();
    expect(find.text('预计还能使用 2 小时 10 分钟').hitTestable(), findsOneWidget);
    await tester.tap(find.byKey(const ValueKey('skydive-history-toggle')));
    await tester.pumpAndSettle();
    expect(find.text('预计还能使用 2 小时 10 分钟').hitTestable(), findsOneWidget);
    expect(find.textContaining(captions[14]), findsNothing);

    events.add(const SkydiveSafetyEvent(code: 'blocked', reason: '需要手动操作', canHandoff: true));
    await tester.pumpAndSettle();
    await tester.tap(find.text('移到主屏接管'));
    await tester.pumpAndSettle();
    expect(find.text('未能移到主屏，请重试'), findsOneWidget);
    await tester.drag(find.byKey(const ValueKey('skydive-voice-switch')), const Offset(0, -460));
    await tester.pumpAndSettle();
    expect(find.byKey(const ValueKey('skydive-stop-button')).hitTestable(), findsOneWidget);
  });

  testWidgets('smart UI assistance follows the selected display and is fixed for a running session', (tester) async {
    final events = StreamController<SkydiveEvent>.broadcast();
    addTearDown(events.close);
    final channel = _LabFakeChannel(events.stream);
    await _pumpLab(
      tester,
      channel: channel,
      voice: _LabFakeVoiceBridge(VoicePermission.granted),
      creds: const SkydiveCredentials(accessToken: 'tok_lab', accountId: 'acct_lab', expiresAt: 9999999999),
    );
    await tester.tap(find.text('高级选项'));
    await tester.pumpAndSettle();
    final toggle = find.byKey(const ValueKey('skydive-ui-context-switch'));
    expect(find.text('智能界面辅助'), findsOneWidget);
    expect(find.textContaining('仅随你的文字指令'), findsOneWidget);
    expect(tester.widget<Switch>(toggle).value, isTrue);
    await tester.tap(find.text('打开设置查看电池'));
    await tester.pumpAndSettle();

    for (final (mode, enabled) in [
      ('后台虚拟屏（特权·不打扰）', false),
      ('主屏无障碍操控（免特权）', true),
      ('主屏特权操控（所见即所得）', false),
    ]) {
      await tester.tap(find.byKey(const ValueKey('skydive-capture-mode-row')));
      await tester.pumpAndSettle();
      await tester.tap(find.text(mode));
      await tester.pumpAndSettle();
      expect(tester.widget<Switch>(toggle).onChanged, isNotNull);
      await tester.tap(toggle);
      await tester.pumpAndSettle();
      expect(tester.widget<Switch>(toggle).value, enabled);
      await tester.tap(find.byKey(const ValueKey('skydive-start-button')));
      await settlePhone(tester);
      expect(channel.starts.last['uiContext'], enabled);
      expect(tester.widget<Switch>(toggle).onChanged, isNull);
      await tester.tap(find.byKey(const ValueKey('skydive-stop-button')));
      await tester.pumpAndSettle();
    }
  });

  testWidgets('pointer and phone edge glow can be changed separately from drawing', (tester) async {
    final events = StreamController<SkydiveEvent>.broadcast();
    addTearDown(events.close);
    await _pumpLab(
      tester,
      channel: _LabFakeChannel(events.stream),
      voice: _LabFakeVoiceBridge(VoicePermission.granted),
      creds: const SkydiveCredentials(accessToken: 'test', accountId: 'demo', planType: 'plus', expiresAt: 9999999999),
    );
    final pointer = find.byKey(const ValueKey('skydive-pointer-switch'));
    final glow = find.byKey(const ValueKey('skydive-edge-glow-switch'));
    expect(tester.widget<Switch>(pointer).value, isTrue);
    final oldGlow = tester.widget<Switch>(glow).value;
    await tester.tap(pointer);
    await tester.pumpAndSettle();
    expect(tester.widget<Switch>(pointer).value, isFalse);
    expect(tester.widget<Switch>(glow).value, oldGlow);
    await tester.tap(glow);
    await tester.pumpAndSettle();
    expect(tester.widget<Switch>(glow).value, !oldGlow);
    expect(tester.widget<Switch>(find.byKey(const ValueKey('skydive-drawing-switch'))).value, isTrue);
  });

  testWidgets('motion keeps the stop control available and captions stationary as text finalizes', (tester) async {
    final events = StreamController<SkydiveEvent>.broadcast();
    addTearDown(events.close);
    final channel = _LabFakeChannel(events.stream);
    await _startPhoneSession(tester, channel, Brightness.light, animations: true);
    events.add(const SkydivePhaseEvent(phase: 'streaming'));
    events.add(const SkydiveLabelEvent(text: '正在查看电池用量', streaming: true, labelId: 'battery'));
    await settlePhone(tester);
    await tester.pump(AppMotion.standard);
    final caption = find.text('正在查看电池用量');
    final original = tester.getRect(caption);
    events.add(const SkydiveLabelEvent(text: '正在查看电池用量', labelId: 'battery'));
    await settlePhone(tester);
    expect(tester.getRect(caption), original);

    events.add(const SkydiveConfirmRequestEvent(commandId: 'approve', prompt: '是否启用省电模式？'));
    await tester.pump();
    await tester.pump(AppMotion.press);
    final stop = find.byKey(const ValueKey('skydive-stop-button'));
    expect(stop.hitTestable(), findsOneWidget);
    await tester.tap(stop);
    await settlePhone(tester);
    expect(channel.stopCalls, 1);
    expect(find.byKey(const ValueKey('skydive-confirm-card')), findsNothing);
    expect(find.byKey(const ValueKey('skydive-account-button')).hitTestable(), findsOneWidget);
  });

  testWidgets('splits core channel and visual feedback cards with horizontal prompt strip and probe reveal', (
    tester,
  ) async {
    final events = StreamController<SkydiveEvent>.broadcast();
    addTearDown(events.close);
    final channel = _LabFakeChannel(events.stream);
    await _pumpLab(
      tester,
      channel: channel,
      voice: _LabFakeVoiceBridge(VoicePermission.granted),
      animations: true,
      creds: const SkydiveCredentials(
        accessToken: 'tok_split',
        accountId: 'acct_split',
        planType: 'plus',
        expiresAt: 9999999999,
      ),
    );

    // 2 focused cards replace the single 7-switch card.
    final coreCard = find.byKey(const ValueKey('skydive-core-channel-card'));
    final visualCard = find.byKey(const ValueKey('skydive-visual-feedback-card'));
    expect(coreCard, findsOneWidget);
    expect(visualCard, findsOneWidget);
    expect(find.text('核心通道'), findsOneWidget);
    expect(find.text('屏幕视觉反馈'), findsOneWidget);
    expect(find.descendant(of: coreCard, matching: find.byKey(const ValueKey('skydive-voice-switch'))), findsOneWidget);
    expect(find.descendant(of: visualCard, matching: find.byKey(const ValueKey('skydive-drawing-switch'))), findsOneWidget);
    expect(find.descendant(of: visualCard, matching: find.byKey(const ValueKey('skydive-pointer-switch'))), findsOneWidget);
    expect(find.descendant(of: visualCard, matching: find.byKey(const ValueKey('skydive-edge-glow-switch'))), findsOneWidget);

    // Prompt chips live in a single horizontal strip.
    final promptStrip = find.byKey(const ValueKey('skydive-prompt-strip'));
    expect(promptStrip, findsOneWidget);
    expect(tester.widget<SingleChildScrollView>(promptStrip).scrollDirection, Axis.horizontal);

    // Probe card expands its result smoothly on tap.
    await tester.tap(find.text('自检'));
    await tester.pumpAndSettle();
    expect(find.text('连接正常'), findsOneWidget);
    expect(find.textContaining('sd_probe_1'), findsOneWidget);
  });
}
