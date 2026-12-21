import 'dart:async';

import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:shared_preferences/shared_preferences.dart';

import '../phone/skydive/skydive_auth.dart';
import '../phone/skydive/skydive_channel.dart';

export '../phone/skydive/skydive_auth.dart';
export '../phone/skydive/skydive_channel.dart';

final skydiveAuthServiceProvider = Provider<SkydiveAuthService>((ref) => SkydiveAuthService());

final skydiveChannelProvider = Provider<SkydiveChannel>((ref) => SkydiveChannel());

final skydiveStateProvider = NotifierProvider<SkydiveController, SkydiveState>(SkydiveController.new);

class SkydiveTelemetry {
  const SkydiveTelemetry({
    this.fps = 0,
    this.width = 0,
    this.height = 0,
    this.framesSent = 0,
    this.keyFramesSent = 0,
    this.rttMs,
    this.topPackage,
  });

  final double fps;
  final int width;
  final int height;
  final int framesSent;
  final int keyFramesSent;
  final double? rttMs;
  final String? topPackage;
}

class SkydiveActionLogEntry {
  const SkydiveActionLogEntry({
    required this.commandType,
    required this.summary,
    required this.status,
    required this.at,
    this.code,
  });

  final String commandType;
  final String summary;
  final String status;
  final String? code;
  final DateTime at;
}

class SkydiveState {
  static const _sentinel = Object();

  const SkydiveState({
    this.loaded = false,
    this.credentials,
    this.pendingSession,
    this.authBusy = false,
    this.callbackListening = false,
    this.authNotice,
    this.useAsExperimentalChannel = false,
    this.captureMode = SkydiveCaptureMode.backgroundVirtual,
    this.speed = SkydiveSpeed.standard,
    this.reasoning = SkydiveReasoning.low,
    this.allowSettings = false,
    this.uiContext = true,
    this.nativeStatus = const SkydiveNativeStatus.unavailable(),
    this.probing = false,
    this.probeResult,
    this.sessionActive = false,
    this.phase = 'idle',
    this.sessionId,
    this.telemetry = const SkydiveTelemetry(),
    this.actions = const [],
    this.safetyAlert,
    this.lastError,
    this.lastStopReason,
  });

  final bool loaded;
  final SkydiveCredentials? credentials;
  final SkydivePkceSession? pendingSession;
  final bool authBusy;
  final bool callbackListening;
  final String? authNotice;

  final bool useAsExperimentalChannel;
  final SkydiveCaptureMode captureMode;
  final SkydiveSpeed speed;
  final SkydiveReasoning reasoning;
  final bool allowSettings;
  final bool uiContext;

  final SkydiveNativeStatus nativeStatus;
  final bool probing;
  final SkydiveProbeResult? probeResult;

  final bool sessionActive;
  final String phase;
  final String? sessionId;
  final SkydiveTelemetry telemetry;
  final List<SkydiveActionLogEntry> actions;
  final SkydiveSafetyEvent? safetyAlert;
  final String? lastError;
  final String? lastStopReason;

  SkydiveState copyWith({
    bool? loaded,
    Object? credentials = _sentinel,
    Object? pendingSession = _sentinel,
    bool? authBusy,
    bool? callbackListening,
    Object? authNotice = _sentinel,
    bool? useAsExperimentalChannel,
    SkydiveCaptureMode? captureMode,
    SkydiveSpeed? speed,
    SkydiveReasoning? reasoning,
    bool? allowSettings,
    bool? uiContext,
    SkydiveNativeStatus? nativeStatus,
    bool? probing,
    Object? probeResult = _sentinel,
    bool? sessionActive,
    String? phase,
    Object? sessionId = _sentinel,
    SkydiveTelemetry? telemetry,
    List<SkydiveActionLogEntry>? actions,
    Object? safetyAlert = _sentinel,
    Object? lastError = _sentinel,
    Object? lastStopReason = _sentinel,
  }) => SkydiveState(
    loaded: loaded ?? this.loaded,
    credentials: identical(credentials, _sentinel) ? this.credentials : credentials as SkydiveCredentials?,
    pendingSession: identical(pendingSession, _sentinel) ? this.pendingSession : pendingSession as SkydivePkceSession?,
    authBusy: authBusy ?? this.authBusy,
    callbackListening: callbackListening ?? this.callbackListening,
    authNotice: identical(authNotice, _sentinel) ? this.authNotice : authNotice as String?,
    useAsExperimentalChannel: useAsExperimentalChannel ?? this.useAsExperimentalChannel,
    captureMode: captureMode ?? this.captureMode,
    speed: speed ?? this.speed,
    reasoning: reasoning ?? this.reasoning,
    allowSettings: allowSettings ?? this.allowSettings,
    uiContext: uiContext ?? this.uiContext,
    nativeStatus: nativeStatus ?? this.nativeStatus,
    probing: probing ?? this.probing,
    probeResult: identical(probeResult, _sentinel) ? this.probeResult : probeResult as SkydiveProbeResult?,
    sessionActive: sessionActive ?? this.sessionActive,
    phase: phase ?? this.phase,
    sessionId: identical(sessionId, _sentinel) ? this.sessionId : sessionId as String?,
    telemetry: telemetry ?? this.telemetry,
    actions: actions ?? this.actions,
    safetyAlert: identical(safetyAlert, _sentinel) ? this.safetyAlert : safetyAlert as SkydiveSafetyEvent?,
    lastError: identical(lastError, _sentinel) ? this.lastError : lastError as String?,
    lastStopReason: identical(lastStopReason, _sentinel) ? this.lastStopReason : lastStopReason as String?,
  );
}

class SkydiveController extends Notifier<SkydiveState> {
  static const maxActionEntries = 80;

  static const _prefUseExperimental = 'skydive_use_experimental_channel_v1';
  static const _prefCaptureMode = 'skydive_capture_mode_v1';
  static const _prefSpeed = 'skydive_speed_v1';
  static const _prefReasoning = 'skydive_reasoning_v1';
  static const _prefAllowSettings = 'skydive_allow_settings_v1';
  static const _prefUiContext = 'skydive_ui_context_v1';

  StreamSubscription<SkydiveEvent>? _eventSub;
  SkydiveCallbackServer? _callbackServer;
  Future<void>? _initialLoad;
  bool _startingSession = false;

  SkydiveAuthService get _auth => ref.read(skydiveAuthServiceProvider);
  SkydiveChannel get _channel => ref.read(skydiveChannelProvider);

  @override
  SkydiveState build() {
    ref.onDispose(() {
      unawaited(_eventSub?.cancel());
      _eventSub = null;
      unawaited(_callbackServer?.close());
      _callbackServer = null;
    });
    _initialLoad = _loadInitial();
    return const SkydiveState();
  }

  /// Waits until persisted preferences and credentials have been loaded once.
  Future<SkydiveState> ensureLoaded() async {
    if (!state.loaded) {
      await _initialLoad;
    }
    return state;
  }

  Future<void> _loadInitial() async {
    var useExperimental = false;
    var captureMode = SkydiveCaptureMode.backgroundVirtual;
    var speed = SkydiveSpeed.standard;
    var reasoning = SkydiveReasoning.low;
    var allowSettings = false;
    var uiContext = true;

    try {
      final prefs = await SharedPreferences.getInstance();
      useExperimental = prefs.getBool(_prefUseExperimental) ?? false;
      captureMode = SkydiveCaptureMode.parse(prefs.getString(_prefCaptureMode));
      speed = SkydiveSpeed.parse(prefs.getString(_prefSpeed));
      reasoning = SkydiveReasoning.parse(prefs.getString(_prefReasoning));
      allowSettings = prefs.getBool(_prefAllowSettings) ?? false;
      uiContext = prefs.getBool(_prefUiContext) ?? true;
    } on Object {
      // Fall back to defaults if SharedPreferences is unavailable.
    }

    SkydiveCredentials? creds;
    try {
      creds = await _auth.loadStoredCredentials();
    } on Object {
      creds = null;
    }

    if (!ref.mounted) return;
    state = state.copyWith(
      loaded: true,
      credentials: creds,
      useAsExperimentalChannel: useExperimental,
      captureMode: captureMode,
      speed: speed,
      reasoning: reasoning,
      allowSettings: allowSettings,
      uiContext: uiContext,
    );
  }

  Future<void> refreshStatus() async {
    await ensureLoaded();
    final native = await _channel.status();
    if (!ref.mounted) return;
    state = state.copyWith(
      nativeStatus: native,
      sessionActive: native.active,
      phase: native.active ? native.phase : (state.sessionActive ? 'idle' : state.phase),
    );
    if (native.ready) {
      _subscribeEvents();
    }
  }

  void _subscribeEvents() {
    if (_eventSub != null) return;
    _eventSub = _channel.events.listen(_onEvent, onError: (_) {});
  }

  void _onEvent(SkydiveEvent event) {
    if (!ref.mounted) return;
    switch (event) {
      case SkydivePhaseEvent(:final phase, :final sessionId):
        final active = phase != 'idle' && phase != 'stopped' && phase != 'failed';
        state = state.copyWith(
          phase: phase,
          sessionActive: active,
          sessionId: sessionId ?? state.sessionId,
        );
      case SkydiveTelemetryEvent():
        state = state.copyWith(
          telemetry: SkydiveTelemetry(
            fps: event.fps,
            width: event.width,
            height: event.height,
            framesSent: event.framesSent,
            keyFramesSent: event.keyFramesSent,
            rttMs: event.rttMs ?? state.telemetry.rttMs,
            topPackage: event.topPackage ?? state.telemetry.topPackage,
          ),
        );
      case SkydiveActionEvent():
        final entry = SkydiveActionLogEntry(
          commandType: event.commandType,
          summary: event.summary,
          status: event.status,
          code: event.code,
          at: event.timestampMs != null
              ? DateTime.fromMillisecondsSinceEpoch(event.timestampMs!)
              : DateTime.now(),
        );
        final next = [entry, ...state.actions];
        if (next.length > maxActionEntries) {
          next.removeRange(maxActionEntries, next.length);
        }
        state = state.copyWith(actions: List.unmodifiable(next));
      case SkydiveSafetyEvent():
        state = state.copyWith(
          safetyAlert: event,
          phase: event.paused ? 'paused_safety' : state.phase,
        );
      case SkydiveErrorEvent(:final code, :final message):
        state = state.copyWith(lastError: '$code: $message');
      case SkydiveStoppedEvent(:final reason, :final topPackage):
        state = state.copyWith(
          sessionActive: false,
          phase: 'stopped',
          lastStopReason: reason,
          telemetry: topPackage == null
              ? state.telemetry
              : SkydiveTelemetry(
                  fps: state.telemetry.fps,
                  width: state.telemetry.width,
                  height: state.telemetry.height,
                  framesSent: state.telemetry.framesSent,
                  keyFramesSent: state.telemetry.keyFramesSent,
                  rttMs: state.telemetry.rttMs,
                  topPackage: topPackage,
                ),
        );
      case SkydiveUnknownEvent():
        break;
    }
  }

  // ── OAuth PKCE Login ───────────────────────────────────────────────────────

  Future<SkydiveLoginHandle> startBrowserLogin() async {
    await _closeCallbackServer();
    state = state.copyWith(authBusy: true, authNotice: null);
    final handle = await _auth.startBrowserLogin();
    if (!ref.mounted) {
      await handle.server?.close();
      return handle;
    }
    _callbackServer = handle.server;
    final notice = handle.serverError ??
        (handle.browserLaunched
            ? '已在外部浏览器打开登录页，授权后将自动回传本地回调；也可手动粘贴回调链接。'
            : '未能自动拉起浏览器，请复制登录链接手动打开，完成后粘贴回调链接。');
    state = state.copyWith(
      authBusy: false,
      pendingSession: handle.session,
      callbackListening: handle.server != null,
      authNotice: notice,
    );
    if (handle.server case final server?) {
      unawaited(_awaitCallbackServer(server, handle.session));
    }
    return handle;
  }

  Future<void> _awaitCallbackServer(SkydiveCallbackServer server, SkydivePkceSession session) async {
    try {
      final result = await server.future;
      if (!ref.mounted || !identical(_callbackServer, server)) return;
      state = state.copyWith(authBusy: true, callbackListening: false, authNotice: '已收到回调，正在换取令牌…');
      final creds = await _auth.exchangeCode(code: result.code, codeVerifier: session.codeVerifier);
      if (!ref.mounted) return;
      _callbackServer = null;
      state = state.copyWith(
        credentials: creds,
        pendingSession: null,
        authBusy: false,
        callbackListening: false,
        authNotice: '登录成功',
      );
    } on SkydiveAuthException catch (e) {
      if (!ref.mounted || !identical(_callbackServer, server)) return;
      _callbackServer = null;
      if (e.code == 'cancelled') {
        state = state.copyWith(callbackListening: false);
        return;
      }
      state = state.copyWith(
        authBusy: false,
        callbackListening: false,
        authNotice: '登录失败：${e.message}',
      );
    } on Object {
      if (!ref.mounted || !identical(_callbackServer, server)) return;
      _callbackServer = null;
      state = state.copyWith(authBusy: false, callbackListening: false);
    }
  }

  SkydivePkceSession ensurePendingSession() {
    final existing = state.pendingSession;
    if (existing != null) return existing;
    final created = generateSkydivePkceSession();
    state = state.copyWith(pendingSession: created);
    return created;
  }

  Future<bool> completeManualCallback(String input) async {
    final session = state.pendingSession;
    if (session == null) {
      state = state.copyWith(authNotice: '请先点击「浏览器登录」发起授权会话');
      return false;
    }
    state = state.copyWith(authBusy: true, authNotice: null);
    try {
      final creds = await _auth.completeWithCallbackInput(input, session: session);
      await _closeCallbackServer();
      if (!ref.mounted) return true;
      state = state.copyWith(
        credentials: creds,
        pendingSession: null,
        authBusy: false,
        callbackListening: false,
        authNotice: '登录成功',
      );
      return true;
    } on SkydiveAuthException catch (e) {
      if (!ref.mounted) return false;
      state = state.copyWith(authBusy: false, authNotice: e.message);
      return false;
    } on Object {
      if (!ref.mounted) return false;
      state = state.copyWith(authBusy: false, authNotice: '回调解析或令牌换取失败');
      return false;
    }
  }

  Future<void> logout() async {
    await _closeCallbackServer();
    await _auth.logout();
    if (!ref.mounted) return;
    state = state.copyWith(
      credentials: null,
      pendingSession: null,
      callbackListening: false,
      authNotice: '已退出登录',
    );
  }

  Future<void> _closeCallbackServer() async {
    final server = _callbackServer;
    _callbackServer = null;
    if (server != null) {
      await server.close();
    }
  }

  // ── Persisted Settings ─────────────────────────────────────────────────────

  Future<void> setUseAsExperimentalChannel(bool enabled) async {
    state = state.copyWith(useAsExperimentalChannel: enabled);
    await _savePref((prefs) => prefs.setBool(_prefUseExperimental, enabled));
  }

  Future<void> setCaptureMode(SkydiveCaptureMode mode) async {
    state = state.copyWith(captureMode: mode);
    await _savePref((prefs) => prefs.setString(_prefCaptureMode, mode.wire));
  }

  Future<void> setSpeed(SkydiveSpeed speed) async {
    state = state.copyWith(speed: speed);
    await _savePref((prefs) => prefs.setString(_prefSpeed, speed.wire));
  }

  Future<void> setReasoning(SkydiveReasoning reasoning) async {
    state = state.copyWith(reasoning: reasoning);
    await _savePref((prefs) => prefs.setString(_prefReasoning, reasoning.wire));
  }

  Future<void> setAllowSettings(bool allow) async {
    state = state.copyWith(allowSettings: allow);
    await _savePref((prefs) => prefs.setBool(_prefAllowSettings, allow));
  }

  Future<void> setUiContext(bool enabled) async {
    state = state.copyWith(uiContext: enabled);
    await _savePref((prefs) => prefs.setBool(_prefUiContext, enabled));
  }

  Future<void> _savePref(Future<bool> Function(SharedPreferences prefs) write) async {
    try {
      final prefs = await SharedPreferences.getInstance();
      await write(prefs);
    } on Object {
      // Keep in-memory state if storage is unavailable.
    }
  }

  // ── POC 1 Probe & POC 2 Live Session ──────────────────────────────────────

  Future<SkydiveProbeResult> runProbe() async {
    if (state.probing) {
      return state.probeResult ?? const SkydiveProbeResult(ok: false, errorCode: 'busy', errorMessage: '自检进行中');
    }
    state = state.copyWith(probing: true, probeResult: null, lastError: null);
    try {
      final creds = await _auth.ensureFreshCredentials();
      if (!ref.mounted) {
        return const SkydiveProbeResult(ok: false, errorCode: 'disposed', errorMessage: '页面已关闭');
      }
      if (creds == null) {
        const res = SkydiveProbeResult(ok: false, errorCode: 'not_logged_in', errorMessage: '请先登录 ChatGPT 账号');
        state = state.copyWith(probing: false, probeResult: res);
        return res;
      }
      state = state.copyWith(credentials: creds);
      final result = await _channel.probe(
        accessToken: creds.accessToken,
        accountId: creds.accountId,
        model: state.speed.defaultModel,
        reasoning: state.reasoning,
      );
      if (!ref.mounted) return result;
      state = state.copyWith(probing: false, probeResult: result);
      return result;
    } on SkydiveAuthException catch (e) {
      final res = SkydiveProbeResult(ok: false, errorCode: e.code, errorMessage: e.message);
      if (ref.mounted) state = state.copyWith(probing: false, probeResult: res);
      return res;
    }
  }

  Future<bool> startSession({
    required String prompt,
    String? initialPackage,
    bool once = false,
    int? maxDurationSec,
  }) async {
    if (_startingSession || state.sessionActive) {
      return false;
    }
    final trimmedPrompt = prompt.trim();
    if (trimmedPrompt.isEmpty) {
      state = state.copyWith(lastError: '请输入任务指令');
      return false;
    }
    _startingSession = true;
    try {
      final creds = await _auth.ensureFreshCredentials();
      if (!ref.mounted) return false;
      if (creds == null) {
        state = state.copyWith(lastError: '请先登录 ChatGPT 账号');
        return false;
      }
      _subscribeEvents();
      state = state.copyWith(
        credentials: creds,
        lastError: null,
        lastStopReason: null,
        safetyAlert: null,
        phase: 'connecting',
        sessionActive: true,
      );
      final res = await _channel.startSession(
        accessToken: creds.accessToken,
        accountId: creds.accountId,
        prompt: trimmedPrompt,
        captureMode: state.captureMode,
        speed: state.speed,
        reasoning: state.reasoning,
        once: once,
        maxDurationSec: maxDurationSec,
        initialPackage: initialPackage,
        allowSettings: state.allowSettings,
        uiContext: state.uiContext,
      );
      if (!ref.mounted) return res.ok;
      if (!res.ok) {
        state = state.copyWith(
          sessionActive: false,
          phase: 'idle',
          lastError: res.errorMessage ?? res.errorCode ?? '启动实时会话失败',
        );
        return false;
      }
      state = state.copyWith(sessionId: res.sessionId ?? state.sessionId);
      return true;
    } on SkydiveAuthException catch (e) {
      if (ref.mounted) {
        state = state.copyWith(sessionActive: false, phase: 'idle', lastError: e.message);
      }
      return false;
    } finally {
      _startingSession = false;
    }
  }

  Future<bool> sendInstruction(String text) async {
    final trimmed = text.trim();
    if (trimmed.isEmpty) return false;
    return _channel.sendInstruction(trimmed);
  }

  Future<bool> handoffToMain() async {
    final ok = await _channel.handoffToMain();
    if (ok && ref.mounted) {
      state = state.copyWith(safetyAlert: null);
    }
    return ok;
  }

  Future<bool> stopSession() async {
    final ok = await _channel.stopSession();
    if (ref.mounted) {
      state = state.copyWith(
        sessionActive: false,
        phase: 'stopped',
        safetyAlert: null,
      );
    }
    return ok;
  }

  void clearActionLog() {
    state = state.copyWith(actions: const [], lastError: null, lastStopReason: null, safetyAlert: null);
  }
}
