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
  }) async {
    starts.add({
      'prompt': prompt,
      'captureMode': captureMode.wire,
      'speed': speed.wire,
      'reasoning': reasoning.wire,
      'maxDurationSec': maxDurationSec,
      'voiceEnabled': voiceEnabled,
      'voicePlayback': voicePlayback,
      'drawingEnabled': drawingEnabled,
      'overlayEnabled': overlayEnabled,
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
  Future<bool> stopSession() async {
    stopCalls++;
    return true;
  }
}

Future<void> _pumpLab(
  WidgetTester tester, {
  required _LabFakeChannel channel,
  required _LabFakeVoiceBridge voice,
  SkydiveCredentials? creds,
}) async {
  tester.view.devicePixelRatio = 2;
  tester.view.physicalSize = const Size(390, 2200) * 2;
  tester.view.padding = const FakeViewPadding(top: 32 * 2, bottom: 24 * 2);
  tester.view.viewPadding = const FakeViewPadding(top: 32 * 2, bottom: 24 * 2);
  addTearDown(tester.view.reset);

  final fakePhone = FakePhoneNative()..install();
  addTearDown(removePhoneNative);
  final runtime = PhoneTestRuntime(const LocalRuntimeState(loaded: true, status: runningRuntime));
  final auth = SkydiveAuthService(store: _MemCredStore(creds), nowUnixSecs: () => 1000);

  await tester.pumpWidget(
    goldenApp(
      home: const SkydiveLabPage(),
      brightness: Brightness.light,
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
    await tester.tap(find.text('极速 10×'));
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
    expect(find.text('会话运行中，停止后可切换'), findsNWidgets(3));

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
}
