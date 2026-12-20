// Linux desktop Dart adaptation unit tests:
// - Tray icon asset selection and Linux tray_manager lifecycle (without unsupported setToolTip)
// - XDG autostart desktop-entry path, escaping, read/write/delete, and failure honesty
// - Linux `dsh/files` open command selection (`xdg-open`, folder fallback for runnables) and
//   `saveToDownloads` separator + null Downloads directory fallback
// - Graceful Linux degradation for Windows-only desktop capabilities

import 'dart:io';

import 'package:dsh_app/desktop/channels.dart';
import 'package:dsh_app/desktop/clipboard_attachments.dart';
import 'package:dsh_app/desktop/native/files_channel.dart';
import 'package:dsh_app/desktop/window.dart';
import 'package:dsh_app/desktop/windows_firewall.dart';
import 'package:dsh_app/l10n/l10n.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:shared_preferences/shared_preferences.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  final messenger = TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;

  group('DesktopWindow Linux tray', () {
    const trayChannel = MethodChannel('tray_manager');
    const wmChannel = MethodChannel('window_manager');

    late List<MethodCall> trayCalls;
    late List<MethodCall> wmCalls;
    late List<int> exitCodes;

    setUp(() {
      SharedPreferences.setMockInitialValues({});
      AppLocale.use(AppLocale.zhCN);
      DesktopWindow.instance.debugReset();
      DesktopWindow.instance.debugIsWindows = false;
      DesktopWindow.instance.debugIsLinux = true;
      DesktopWindow.instance.debugQuitGrace = Duration.zero;
      trayCalls = [];
      wmCalls = [];
      exitCodes = [];
      DesktopWindow.instance.debugExit = exitCodes.add;

      messenger.setMockMethodCallHandler(trayChannel, (call) async {
        trayCalls.add(call);
        // Mirrors tray_manager 0.5.3 on Linux where setToolTip is not implemented.
        if (call.method == 'setToolTip') {
          throw MissingPluginException('No implementation found for method setToolTip');
        }
        return true;
      });
      messenger.setMockMethodCallHandler(wmChannel, (call) async {
        wmCalls.add(call);
        if (call.method == 'isMinimized' || call.method == 'isMaximized') return false;
        return null;
      });
    });

    tearDown(() {
      DesktopWindow.instance.debugReset();
      AppLocale.use(AppLocale.zhCN);
      messenger.setMockMethodCallHandler(trayChannel, null);
      messenger.setMockMethodCallHandler(wmChannel, null);
    });

    test('trayIconAsset uses PNG on Linux and ICO on Windows', () {
      expect(DesktopWindow.trayIconAsset(isLinux: true), 'desktop/app_icon.png');
      expect(DesktopWindow.trayIconAsset(isLinux: false), 'desktop/app_icon.ico');
    });

    test('initializes Linux tray with PNG icon, skips setToolTip, refreshes locale, and tears down cleanly', () async {
      await DesktopWindow.instance.debugInitTray();
      expect(DesktopWindow.instance.isTrayReady, isTrue);

      final iconCall = trayCalls.singleWhere((c) => c.method == 'setIcon');
      final iconPath = (iconCall.arguments! as Map)['iconPath'] as String;
      expect(iconPath.replaceAll('\\', '/'), endsWith('/data/flutter_assets/desktop/app_icon.png'));
      expect(trayCalls.where((c) => c.method == 'setToolTip'), isEmpty);

      final menuCalls = trayCalls.where((c) => c.method == 'setContextMenu').toList();
      expect(menuCalls, hasLength(1));
      final zhItems = (((menuCalls.single.arguments! as Map)['menu'] as Map)['items'] as List).cast<Map>();
      expect(
        zhItems.map((e) => e['label']).whereType<String>().where((s) => s.isNotEmpty).toList(),
        ['打开', '配对手机', '检查更新', '退出'],
      );

      await DesktopChannels.handlers['dsh/notify']!('updateChannels', const {'locale': 'en'});
      expect(trayCalls.where((c) => c.method == 'setToolTip'), isEmpty);
      final updatedItems = (((trayCalls.last.arguments! as Map)['menu'] as Map)['items'] as List).cast<Map>();
      expect(
        updatedItems.map((e) => e['label']).whereType<String>().where((s) => s.isNotEmpty).toList(),
        ['Open', 'Pair a phone', 'Check for updates', 'Quit'],
      );

      await DesktopWindow.instance.quit();
      expect(trayCalls.where((c) => c.method == 'destroy'), hasLength(1));
      expect(wmCalls.map((c) => c.method), containsAll(['hide', 'setPreventClose', 'destroy']));
      expect(exitCodes, [0]);
      expect(DesktopWindow.instance.isTrayReady, isFalse);
    });
  });

  group('DesktopWindow Linux XDG autostart', () {
    late Directory tempDir;

    setUp(() {
      tempDir = Directory.systemTemp.createTempSync('dsh-linux-autostart-');
      DesktopWindow.instance.debugReset();
      DesktopWindow.instance.debugIsWindows = false;
      DesktopWindow.instance.debugIsLinux = true;
      DesktopWindow.instance.debugEnvironment = {'XDG_CONFIG_HOME': tempDir.path};
      DesktopWindow.instance.debugResolvedExecutable = '/opt/dsh-go/dsh_go';
    });

    tearDown(() {
      DesktopWindow.instance.debugReset();
      if (tempDir.existsSync()) tempDir.deleteSync(recursive: true);
    });

    test('linuxAutoStartPath prefers XDG_CONFIG_HOME, falls back to HOME/.config, and returns null if unset', () {
      expect(
        DesktopWindow.linuxAutoStartPath(environment: {'XDG_CONFIG_HOME': '/tmp/xdg/', 'HOME': '/home/alice'}),
        '/tmp/xdg/autostart/dsh-go.desktop',
      );
      expect(
        DesktopWindow.linuxAutoStartPath(environment: {'XDG_CONFIG_HOME': '   ', 'HOME': '/home/alice/'}),
        '/home/alice/.config/autostart/dsh-go.desktop',
      );
      expect(DesktopWindow.linuxAutoStartPath(environment: const {}), isNull);
    });

    test('linuxAutoStartEntry formats Exec with --minimized and escapes reserved characters', () {
      final simple = DesktopWindow.linuxAutoStartEntry('/opt/dsh-go/dsh_go');
      expect(simple, contains('[Desktop Entry]\n'));
      expect(simple, contains('Type=Application\n'));
      expect(simple, contains('Name=DSH Go\n'));
      expect(simple, contains('Exec="/opt/dsh-go/dsh_go" --minimized\n'));
      expect(simple, contains('Terminal=false\n'));
      expect(simple, contains('X-GNOME-Autostart-enabled=true\n'));

      final escaped = DesktopWindow.linuxAutoStartEntry(r'/home/alice/DSH 100% $Go/dsh"go');
      expect(escaped, contains(r'Exec="/home/alice/DSH 100%% \\$Go/dsh\\"go" --minimized'));

      expect(() => DesktopWindow.linuxAutoStartEntry(''), throwsArgumentError);
      expect(() => DesktopWindow.linuxAutoStartEntry('/opt/dsh\nEvil=1'), throwsArgumentError);
    });

    test('setAutoStart writes, syncs, and deletes dsh-go.desktop on Linux', () async {
      final desktopFile = File('${tempDir.path}/autostart/dsh-go.desktop');
      expect(desktopFile.existsSync(), isFalse);

      expect(await DesktopWindow.instance.setAutoStart(true), isTrue);
      expect(DesktopWindow.instance.autoStart.value, isTrue);
      expect(desktopFile.existsSync(), isTrue);
      expect(await desktopFile.readAsString(), contains('Exec="/opt/dsh-go/dsh_go" --minimized\n'));

      DesktopWindow.instance.autoStart.value = false;
      await DesktopWindow.instance.debugSyncAutoStart();
      expect(DesktopWindow.instance.autoStart.value, isTrue);

      expect(await DesktopWindow.instance.setAutoStart(false), isTrue);
      expect(DesktopWindow.instance.autoStart.value, isFalse);
      expect(desktopFile.existsSync(), isFalse);

      // Disabling when already absent stays idempotent.
      expect(await DesktopWindow.instance.setAutoStart(false), isTrue);
      expect(DesktopWindow.instance.autoStart.value, isFalse);
    });

    test('setAutoStart reports failure without mutating state when path is missing or I/O fails', () async {
      // Neither XDG_CONFIG_HOME nor HOME is available.
      DesktopWindow.instance.debugEnvironment = const {};
      expect(await DesktopWindow.instance.setAutoStart(true), isFalse);
      expect(DesktopWindow.instance.autoStart.value, isFalse);

      // XDG_CONFIG_HOME points at a regular file so creating `<file>/autostart` fails.
      final blocker = File('${tempDir.path}/not-a-dir')..writeAsStringSync('x');
      DesktopWindow.instance.debugEnvironment = {'XDG_CONFIG_HOME': blocker.path};
      expect(await DesktopWindow.instance.setAutoStart(true), isFalse);
      expect(DesktopWindow.instance.autoStart.value, isFalse);

      // Delete failure: target path is a non-empty directory so File.delete() fails.
      final dirTarget = Directory('${tempDir.path}/bad/autostart/dsh-go.desktop')..createSync(recursive: true);
      File('${dirTarget.path}/keep').writeAsStringSync('x');
      DesktopWindow.instance.debugEnvironment = {'XDG_CONFIG_HOME': '${tempDir.path}/bad'};
      DesktopWindow.instance.autoStart.value = true;
      expect(await DesktopWindow.instance.setAutoStart(false), isFalse);
      expect(DesktopWindow.instance.autoStart.value, isTrue);
    });

    test('unsupported non-Windows/non-Linux platforms do not pretend setAutoStart succeeded', () async {
      DesktopWindow.instance.debugIsWindows = false;
      DesktopWindow.instance.debugIsLinux = false;
      expect(await DesktopWindow.instance.setAutoStart(true), isFalse);
      expect(DesktopWindow.instance.autoStart.value, isFalse);
    });
  });

  group('files_channel Linux behavior', () {
    late Directory tempDir;

    setUp(() {
      tempDir = Directory.systemTemp.createTempSync('dsh-linux-files-');
      debugResetFilesChannel();
    });

    tearDown(() {
      debugResetFilesChannel();
      if (tempDir.existsSync()) tempDir.deleteSync(recursive: true);
    });

    test('desktopOpenCommand picks xdg-open on Linux and opens parent folder for runnable files', () {
      final pdf = desktopOpenCommand('/home/alice/docs/report.pdf', operatingSystem: 'linux');
      expect(pdf.executable, 'xdg-open');
      expect(pdf.arguments, ['/home/alice/docs/report.pdf']);

      for (final path in [
        '/home/alice/scripts/install.sh',
        '/home/alice/apps/tool.AppImage',
        '/home/alice/apps/launcher.desktop',
        '/home/alice/bin/setup.run',
        '/home/alice/bin/app.jar',
      ]) {
        final cmd = desktopOpenCommand(path, operatingSystem: 'linux');
        expect(cmd.executable, 'xdg-open');
        expect(cmd.arguments, [path.substring(0, path.lastIndexOf('/'))]);
      }

      final rootScript = desktopOpenCommand('/root-script.sh', operatingSystem: 'linux');
      expect(rootScript.executable, 'xdg-open');
      expect(rootScript.arguments, ['/']);

      // Windows behavior stays intact.
      final winPdf = desktopOpenCommand(r'C:\Users\Alice\report.pdf', operatingSystem: 'windows');
      expect(winPdf.executable, 'explorer.exe');
      expect(winPdf.arguments, [r'C:\Users\Alice\report.pdf']);

      final winExe = desktopOpenCommand(r'C:\Users\Alice\tool.exe', operatingSystem: 'windows');
      expect(winExe.executable, 'explorer.exe');
      expect(winExe.arguments, [r'/select,C:\Users\Alice\tool.exe']);
    });

    test('handleFilesChannel open reports Linux xdg-open errors cleanly and preserves Windows explorer exit 1', () async {
      final calls = <({String exe, List<String> args})>[];
      debugFilesOperatingSystem = 'linux';
      debugProcessRunner = (exe, args) async {
        calls.add((exe: exe, args: args));
        return ProcessResult(0, 0, '', '');
      };

      await handleFilesChannel('open', {'path': '/home/alice/notes.md'});
      await handleFilesChannel('open', {'path': '/home/alice/bin/run.sh'});
      expect(calls, hasLength(2));
      expect(calls[0].exe, 'xdg-open');
      expect(calls[0].args, ['/home/alice/notes.md']);
      expect(calls[1].exe, 'xdg-open');
      expect(calls[1].args, ['/home/alice/bin']);

      debugProcessRunner = (exe, args) async => ProcessResult(0, 4, '', 'xdg-open: no method available');
      await expectLater(
        handleFilesChannel('open', {'path': '/home/alice/notes.md'}),
        throwsA(isA<PlatformException>().having((e) => e.code, 'code', 'open_failed')),
      );

      debugProcessRunner = (exe, args) async => throw ProcessException(exe, args, 'No such file or directory');
      await expectLater(
        handleFilesChannel('open', {'path': '/home/alice/notes.md'}),
        throwsA(isA<PlatformException>().having((e) => e.code, 'code', 'open_failed')),
      );

      // Windows explorer.exe often returns exit code 1 even on success.
      debugFilesOperatingSystem = 'windows';
      debugProcessRunner = (exe, args) async => ProcessResult(0, 1, '', '');
      await expectLater(handleFilesChannel('open', {'path': r'C:\notes.md'}), completes);
    });

    test('resolveDesktopDownloadsFolder joins with pathSeparator and handles null Downloads directory', () {
      expect(
        resolveDesktopDownloadsFolder(
          downloadsDir: Directory('/home/alice/Downloads'),
          operatingSystem: 'linux',
          pathSeparator: '/',
        )?.path,
        '/home/alice/Downloads/DSH-Go',
      );
      expect(
        resolveDesktopDownloadsFolder(
          downloadsDir: null,
          environment: {'HOME': '/home/alice/'},
          operatingSystem: 'linux',
          pathSeparator: '/',
        )?.path,
        '/home/alice/Downloads/DSH-Go',
      );
      expect(
        resolveDesktopDownloadsFolder(
          downloadsDir: null,
          environment: const {},
          operatingSystem: 'linux',
          pathSeparator: '/',
        ),
        isNull,
      );
      expect(
        resolveDesktopDownloadsFolder(
          downloadsDir: Directory(r'C:\Users\Alice\Downloads'),
          operatingSystem: 'windows',
          pathSeparator: r'\',
        )?.path,
        r'C:\Users\Alice\Downloads\DSH-Go',
      );
    });

    test('saveToDownloads falls back to HOME/Downloads when getDownloadsDirectory is null and errors cleanly without HOME', () async {
      final source = File('${tempDir.path}/sample.txt')..writeAsStringSync('hello linux');
      debugFilesOperatingSystem = 'linux';
      debugDownloadsDirectory = () async => null;
      debugFilesEnvironment = {'HOME': tempDir.path};

      final saved = await handleFilesChannel('saveToDownloads', {'path': source.path, 'name': 'dir/sample.txt'}) as String;
      expect(saved, '${tempDir.path}${Platform.pathSeparator}Downloads${Platform.pathSeparator}DSH-Go${Platform.pathSeparator}sample.txt');
      expect(await File(saved).readAsString(), 'hello linux');

      debugFilesEnvironment = const {};
      await expectLater(
        handleFilesChannel('saveToDownloads', {'path': source.path, 'name': 'sample.txt'}),
        throwsA(isA<PlatformException>().having((e) => e.code, 'code', 'downloads_unavailable')),
      );
    });
  });

  group('Linux graceful degradation for Windows-only desktop capabilities', () {
    test('firewall and clipboard attachment readers degrade cleanly off Windows', () async {
      const firewall = WindowsFirewallChannel(isWindows: false);
      expect((await firewall.allowHost(program: '/opt/dsh-go/data/node/node')).outcome, WindowsFirewallOutcome.unavailable);

      const clipboard = WindowsDesktopClipboardReader(isWindows: false);
      expect(await clipboard.hasAttachment(), isFalse);
      expect(await clipboard.readAttachment(), isA<DesktopClipboardNone>());
    });
  });
}
