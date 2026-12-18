import 'dart:async';
import 'dart:convert';

import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:phone/core/app_updater.dart';
import 'package:phone/core/fake_phone_core.dart';
import 'package:phone/core/phone_core.dart';
import 'package:phone/main.dart';
import 'package:phone/screens/active_call_page.dart';
import 'package:phone/screens/dialer_page.dart';
import 'package:phone/screens/home_shell.dart';
import 'package:phone/screens/numbers_page.dart';
import 'package:phone/screens/provisioning_sheet.dart';
import 'package:phone/state/phone_controller.dart';
import 'package:phone/widgets/update_sheet.dart';

void _setPhoneViewport(WidgetTester tester) {
  tester.view.physicalSize = const Size(412, 915);
  tester.view.devicePixelRatio = 1.0;
  addTearDown(() {
    tester.view.resetPhysicalSize();
    tester.view.resetDevicePixelRatio();
  });
}

void main() {
  testWidgets('unbound launch shows guide and dialpad enters digits', (tester) async {
    _setPhoneViewport(tester);
    await tester.pumpWidget(const SimHubPhoneApp());
    await tester.pumpAndSettle();

    expect(find.text('尚未绑定通话号码'), findsOneWidget);
    expect(find.text('扫码绑定号码'), findsOneWidget);
    expect(find.text('输入电话号码'), findsOneWidget);

    await tester.tap(find.text('1'));
    await tester.tap(find.text('0'));
    await tester.tap(find.text('0'));
    await tester.pump();

    expect(find.text('100'), findsOneWidget);

    await tester.tap(find.byTooltip('退格'));
    await tester.pump();

    expect(find.text('10'), findsOneWidget);
  });

  testWidgets('switches across history and numbers tabs with prominent scan action', (tester) async {
    _setPhoneViewport(tester);
    await tester.pumpWidget(const SimHubPhoneApp());
    await tester.pumpAndSettle();

    await tester.tap(find.text('记录'));
    await tester.pumpAndSettle();
    expect(find.textContaining('全部'), findsOneWidget);

    await tester.tap(find.text('号码'));
    await tester.pumpAndSettle();
    expect(find.text('扫码配置号码'), findsOneWidget);
    expect(find.text('连续批量扫码'), findsOneWidget);
    expect(find.text('粘贴配网链接'), findsWidgets);
  });

  testWidgets('incoming active call page shows caller and target bound number', (tester) async {
    _setPhoneViewport(tester);
    final core = FakePhoneCore(
      initialAccounts: const [
        SipAccountConfig(
          username: 'c_us1',
          phoneNumber: '+12025550187',
          domain: 'webrtc.local',
          registrarUri: 'sip:webrtc.local:5061;transport=tls',
          password: 'pw',
          label: '美区主线',
        ),
      ],
    );
    final controller = PhoneController(core: core);
    addTearDown(controller.dispose);
    await controller.start();

    core.simulateIncoming(peer: '+12025550199', ownNumber: '+12025550187');
    await tester.pumpWidget(
      MaterialApp(
        home: ActiveCallPage(controller: controller),
      ),
    );
    await tester.pump();

    expect(find.text('+12025550199'), findsOneWidget);
    expect(find.text('打给本机：+12025550187'), findsOneWidget);
    expect(find.text('美区主线'), findsOneWidget);
  });

  testWidgets('dialer displays and dismisses remote rejection banner', (tester) async {
    _setPhoneViewport(tester);
    final core = FakePhoneCore(
      initialAccounts: const [
        SipAccountConfig(
          username: 'c_us1',
          phoneNumber: '+12025550187',
          domain: 'webrtc.local',
          registrarUri: 'sip:webrtc.local:5061;transport=tls',
          password: 'pw',
          label: '美区主线',
        ),
      ],
    );
    final controller = PhoneController(core: core);
    addTearDown(controller.dispose);
    await controller.start();

    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: DialerPage(controller: controller),
        ),
      ),
    );
    await tester.pump();

    controller.setNumber('9202');
    await controller.dial();
    core.simulateRemoteEnd(code: 486, reason: 'Busy Here');
    await tester.pump();
    await tester.pump();

    expect(find.text('对方正忙或已拒接 · 9202'), findsOneWidget);
    expect(find.text('对方正在通话中或挂断了来电。'), findsOneWidget);
    expect(find.text('重拨'), findsOneWidget);

    await tester.tap(find.byTooltip('关闭提醒'));
    await tester.pump();

    expect(find.text('对方正忙或已拒接 · 9202'), findsNothing);
  });

  testWidgets('scanAndBindBatchProvisioning imports live stream once and reports feedback', (tester) async {
    _setPhoneViewport(tester);
    final scanCompleter = Completer<List<String>>();
    final core = _StreamingBatchFakeCore(scanCompleter);
    final controller = PhoneController(core: core);
    addTearDown(controller.dispose);
    await controller.start();

    late BuildContext capturedContext;
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: Builder(
            builder: (context) {
              capturedContext = context;
              return const SizedBox.shrink();
            },
          ),
        ),
      ),
    );

    final payload = jsonEncode({
      'mode': 'device',
      'sip_proxy': '<sip:sip.example.test:5061;transport=tls>;lr',
      'accounts': [
        {
          'slot': 0,
          'sip_username': 'd_live001',
          'authorization_username': 'd_live001',
          'number': '+15550001001',
          'domain': 'sip.example.test',
          'ha1': '0123456789abcdef0123456789abcdef',
          'multiplex': true,
        },
        {
          'slot': 1,
          'sip_username': 'd_live001',
          'authorization_username': 'd_live001',
          'number': '+15550001002',
          'domain': 'sip.example.test',
          'ha1': '0123456789abcdef0123456789abcdef',
          'multiplex': true,
        },
      ],
    });

    var flowDone = false;
    unawaited(
      scanAndBindBatchProvisioning(capturedContext, controller).whenComplete(() {
        flowDone = true;
      }),
    );
    await tester.pump();

    core.emitBatchQrScan(payload);
    await tester.pump();
    await tester.pump();

    expect(controller.accounts, hasLength(2));
    expect(core.reportedBatchStatuses, hasLength(1));
    expect(core.reportedBatchStatuses.single.ok, isTrue);

    scanCompleter.complete([payload]);
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 50));

    expect(flowDone, isTrue);
    expect(controller.accounts, hasLength(2));
    expect(core.reportedBatchStatuses, hasLength(1));
    expect(find.textContaining('已绑定 2 个号码'), findsOneWidget);
  });

  testWidgets('numbers page displays background readiness warning and ready card', (
    tester,
  ) async {
    _setPhoneViewport(tester);
    final core = _WidgetReadinessFakeCore(
      const BackgroundReadiness(
        supported: true,
        notificationsEnabled: false,
        fullScreenIntentAllowed: false,
        ignoringBatteryOptimizations: true,
        incomingChannelReady: true,
      ),
    );
    await tester.pumpWidget(MaterialApp(home: HomeShell(core: core)));
    await tester.pumpAndSettle();

    await tester.tap(find.text('号码'));
    await tester.pumpAndSettle();

    expect(find.text('后台与锁屏来电提醒待完善'), findsOneWidget);
    await tester.tap(find.text('开启锁屏全屏来电'));
    await tester.pump();
    expect(core.openedTargets, ['full_screen_intent']);

    core.readiness = const BackgroundReadiness(
      supported: true,
      notificationsEnabled: true,
      fullScreenIntentAllowed: true,
      ignoringBatteryOptimizations: true,
      incomingChannelReady: true,
    );
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.paused);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    await tester.pumpAndSettle();

    expect(find.text('后台保活与锁屏全屏来电提醒已就绪'), findsOneWidget);
  });

  testWidgets('HomeShell shows update banner, opens sheet, and re-checks when stale on resume', (
    tester,
  ) async {
    _setPhoneViewport(tester);
    var now = DateTime.utc(2026, 12, 2, 10, 0);
    var checkCount = 0;
    final updater = AppUpdaterController(
      clock: () => now,
      autoCheckEnabled: true,
      autoCheckInterval: const Duration(hours: 6),
      versionFetcher: () async => const AppVersionInfo(versionName: '0.2.1', versionCode: 201),
      manifestFetcher: () async {
        checkCount++;
        return const UpdateRelease(
          version: '0.2.2',
          tag: 'v0.2.2',
          downloadUrl: 'https://example.test/SimHub-Phone-v0.2.2-arm64-signed.apk',
          apkName: 'SimHub-Phone-v0.2.2-arm64-signed.apk',
          buildNumber: 202,
          notes: '支持后台来电更新提醒',
        );
      },
      pendingOpenConsumer: () async => false,
    );
    addTearDown(updater.dispose);

    await tester.pumpWidget(
      MaterialApp(
        home: HomeShell(
          core: FakePhoneCore(),
          updater: updater,
        ),
      ),
    );
    await tester.pump();
    await tester.pump(const Duration(seconds: 4));
    await tester.pumpAndSettle();

    expect(checkCount, 1);
    expect(find.text('发现新版本 v0.2.2'), findsOneWidget);

    await tester.tap(find.text('升级'));
    await tester.pumpAndSettle();
    expect(find.text('版本与在线更新'), findsOneWidget);
    expect(find.text('支持后台来电更新提醒'), findsOneWidget);

    Navigator.of(tester.element(find.text('版本与在线更新'))).pop();
    await tester.pumpAndSettle();

    // Advance past 6h interval and resume app -> triggers stale re-check
    now = now.add(const Duration(hours: 7));
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.paused);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    await tester.pumpAndSettle();

    expect(checkCount, 2);

    // Unmount HomeShell so periodic/initial timers are disposed cleanly
    await tester.pumpWidget(const SizedBox.shrink());
    await tester.pump();
  });

  testWidgets(
    'HomeShell auto-prompts background readiness sheet for bound accounts and updates on resume',
    (tester) async {
      _setPhoneViewport(tester);
      final core = _WidgetReadinessFakeCore(
        const BackgroundReadiness(
          supported: true,
          notificationsEnabled: true,
          fullScreenIntentAllowed: false,
          ignoringBatteryOptimizations: false,
          incomingChannelReady: true,
        ),
        initialAccounts: const [
          SipAccountConfig(
            username: 'd_u1',
            phoneNumber: '+12025550187',
            domain: 'webrtc.local',
            registrarUri: 'sip:webrtc.local:5061;transport=tls',
            password: 'pw',
          ),
        ],
      );

      await tester.pumpWidget(MaterialApp(home: HomeShell(core: core)));
      await tester.pumpAndSettle();

      expect(find.text('开启后台与锁屏来电提醒'), findsOneWidget);
      await tester.tap(find.text('开启下一项'));
      await tester.pump();
      expect(core.openedTargets, ['battery']);

      core.readiness = const BackgroundReadiness(
        supported: true,
        notificationsEnabled: true,
        fullScreenIntentAllowed: true,
        ignoringBatteryOptimizations: true,
        incomingChannelReady: true,
      );
      tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.paused);
      tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
      await tester.pumpAndSettle();

      expect(find.text('后台与锁屏来电已就绪'), findsOneWidget);
      await tester.tap(find.text('完成'));
      await tester.pumpAndSettle();
      expect(find.text('后台与锁屏来电已就绪'), findsNothing);
    },
  );

  testWidgets(
    'ActiveCallPage supports 1-tap speaker and Bluetooth route picker sheet',
    (tester) async {
      _setPhoneViewport(tester);
      final core = FakePhoneCore();
      final controller = PhoneController(core: core);
      addTearDown(controller.dispose);
      await controller.start();
      await controller.setDemoMode(true);
      controller.setNumber('10086');
      await controller.dial();

      // Case 1: Only earpiece + speaker -> 1-tap toggles speaker directly.
      await tester.pumpWidget(
        MaterialApp(home: ActiveCallPage(controller: controller)),
      );
      await tester.pump();
      await tester.tap(find.byTooltip('免提'));
      await tester.pump();
      expect(controller.audioRoute, AudioRoute.speaker);
      expect(find.text('选择音频输出'), findsNothing);

      // Case 2: Bluetooth headset connected -> opens route picker sheet and switches.
      core.setAvailableAudioRoutes(const [
        AudioRouteDevice(route: AudioRoute.bluetooth, label: 'AirPods Pro', deviceId: 42),
        AudioRouteDevice(route: AudioRoute.earpiece, label: '听筒', deviceId: 1),
        AudioRouteDevice(route: AudioRoute.speaker, label: '扬声器', deviceId: 2),
      ]);
      await tester.pump();
      await tester.tap(find.byTooltip('免提'));
      await tester.pumpAndSettle();
      expect(find.text('选择音频输出'), findsOneWidget);
      expect(find.text('AirPods Pro'), findsOneWidget);

      await tester.tap(find.text('AirPods Pro'));
      await tester.pumpAndSettle();
      expect(controller.audioRoute, AudioRoute.bluetooth);
      expect(find.text('蓝牙'), findsOneWidget);
    },
  );

  testWidgets(
    'ActiveCallPage keeps speaker and hangup positions fixed across connect',
    (tester) async {
      _setPhoneViewport(tester);
      final core = FakePhoneCore();
      final controller = PhoneController(core: core);
      addTearDown(controller.dispose);
      await controller.start();
      await controller.setDemoMode(true);
      controller.setNumber('10086');
      await controller.dial();

      await tester.pumpWidget(
        MaterialApp(home: ActiveCallPage(controller: controller)),
      );
      await tester.pump();

      final muteBefore = tester.getCenter(find.byTooltip('静音'));
      final speakerBefore = tester.getCenter(find.byTooltip('免提'));
      final hangupBefore = tester.getCenter(find.byTooltip('挂断'));
      final keypadBtn = find.ancestor(
        of: find.byTooltip('按键'),
        matching: find.byType(IconButton),
      );
      final holdBtn = find.ancestor(
        of: find.byTooltip('保持'),
        matching: find.byType(IconButton),
      );
      final recordBtn = find.ancestor(
        of: find.byTooltip('录音'),
        matching: find.byType(IconButton),
      );
      // Keypad, record, and hold keep their fixed slots before connect, disabled until active.
      expect(tester.widget<IconButton>(keypadBtn).onPressed, isNull);
      expect(tester.widget<IconButton>(recordBtn).onPressed, isNull);
      expect(tester.widget<IconButton>(holdBtn).onPressed, isNull);
      expect(hangupBefore.dy, greaterThan(speakerBefore.dy + 60));

      core.simulateConnected();
      await tester.pump();

      expect(tester.getCenter(find.byTooltip('静音')), muteBefore);
      expect(tester.getCenter(find.byTooltip('免提')), speakerBefore);
      expect(tester.getCenter(find.byTooltip('挂断')), hangupBefore);
      expect(tester.widget<IconButton>(keypadBtn).onPressed, isNotNull);
      expect(tester.widget<IconButton>(recordBtn).onPressed, isNotNull);
      expect(tester.widget<IconButton>(holdBtn).onPressed, isNotNull);

      await tester.tap(find.byTooltip('录音'));
      await tester.pump();
      expect(controller.call?.recording, isTrue);
      expect(find.text('录音中'), findsOneWidget);
      expect(find.byTooltip('停止录音'), findsOneWidget);
    },
  );

  testWidgets(
    'Dialer and ActiveCallPage show microphone status, warning, and 1-tap fix action',
    (tester) async {
      _setPhoneViewport(tester);
      final core = _WidgetReadinessFakeCore(
        const BackgroundReadiness(
          supported: true,
          notificationsEnabled: true,
          fullScreenIntentAllowed: true,
          ignoringBatteryOptimizations: true,
          incomingChannelReady: true,
          microphoneGranted: false,
          microphoneMuted: false,
        ),
        initialAccounts: const [
          SipAccountConfig(
            username: 'd_u1',
            phoneNumber: '+15550000187',
            domain: 'webrtc.local',
            registrarUri: 'sip:webrtc.local:5061;transport=tls',
            password: 'pw',
          ),
        ],
      );
      final controller = PhoneController(core: core, history: []);
      addTearDown(controller.dispose);
      await controller.start();

      // Dialer warns when microphone permission is missing and opens microphone setting on tap.
      await tester.pumpWidget(
        MaterialApp(home: Scaffold(body: DialerPage(controller: controller))),
      );
      await tester.pump();
      expect(find.text('麦克风未开启，对方将听不到你说话'), findsOneWidget);
      await tester.tap(find.text('去开启'));
      await tester.pump();
      expect(core.openedTargets, ['microphone']);

      // When granted & unmuted, dialer shows '麦克风已开启'.
      core.readiness = const BackgroundReadiness(
        supported: true,
        notificationsEnabled: true,
        fullScreenIntentAllowed: true,
        ignoringBatteryOptimizations: true,
        incomingChannelReady: true,
        microphoneGranted: true,
        microphoneMuted: false,
      );
      await controller.refreshBackgroundReadiness();
      await tester.pump();
      expect(find.text('麦克风已开启'), findsOneWidget);

      // During an active call, muted mic shows live alert with 1-tap unmute.
      controller.setNumber('10086');
      await controller.dial();
      core.simulateConnected();
      await tester.pump();
      await tester.pumpWidget(
        MaterialApp(home: ActiveCallPage(controller: controller)),
      );
      await tester.pump();
      expect(find.text('麦克风已开启'), findsOneWidget);

      await controller.toggleMute();
      await tester.pump();
      expect(find.text('麦克风已静音'), findsOneWidget);
      expect(find.text('通话已静音，对方听不到你说话'), findsOneWidget);
      await tester.tap(find.widgetWithText(FilledButton, '取消静音'));
      await tester.pump();
      expect(controller.call?.muted, isFalse);
    },
  );

  testWidgets(
    'HomeShell skips auto-prompt when enhancement readiness is suppressed unless critical items fail',
    (tester) async {
      _setPhoneViewport(tester);
      const account = SipAccountConfig(
        username: 'd_u2',
        phoneNumber: '+12025550188',
        domain: 'webrtc.local',
        registrarUri: 'sip:webrtc.local:5061;transport=tls',
        password: 'pw',
      );

      final suppressedCore = _WidgetReadinessFakeCore(
        const BackgroundReadiness(
          supported: true,
          notificationsEnabled: true,
          fullScreenIntentAllowed: false,
          ignoringBatteryOptimizations: true,
          incomingChannelReady: true,
          promptSuppressed: true,
        ),
        initialAccounts: const [account],
      );
      await tester.pumpWidget(
        MaterialApp(
          home: HomeShell(key: const ValueKey('suppressed'), core: suppressedCore),
        ),
      );
      await tester.pumpAndSettle();
      expect(find.text('开启后台与锁屏来电提醒'), findsNothing);

      final dismissableCore = _WidgetReadinessFakeCore(
        const BackgroundReadiness(
          supported: true,
          notificationsEnabled: true,
          fullScreenIntentAllowed: false,
          ignoringBatteryOptimizations: true,
          incomingChannelReady: true,
        ),
        initialAccounts: const [account],
      );
      await tester.pumpWidget(
        MaterialApp(
          home: HomeShell(key: const ValueKey('dismissable'), core: dismissableCore),
        ),
      );
      await tester.pumpAndSettle();
      expect(find.text('开启后台与锁屏来电提醒'), findsOneWidget);
      await tester.tap(find.text('稍后提醒'));
      await tester.pumpAndSettle();
      expect(dismissableCore.dismissCalls, 1);

      final criticalCore = _WidgetReadinessFakeCore(
        const BackgroundReadiness(
          supported: true,
          notificationsEnabled: true,
          fullScreenIntentAllowed: false,
          ignoringBatteryOptimizations: true,
          incomingChannelReady: true,
          microphoneGranted: false,
          promptSuppressed: true,
        ),
        initialAccounts: const [account],
      );
      await tester.pumpWidget(
        MaterialApp(
          home: HomeShell(key: const ValueKey('critical'), core: criticalCore),
        ),
      );
      await tester.pumpAndSettle();
      expect(find.text('开启麦克风与通话权限'), findsOneWidget);
    },
  );

  testWidgets(
    'ReleaseNotesMarkdown renders headings, bullets, bold and inline code without raw markers',
    (tester) async {
      await tester.pumpWidget(
        const MaterialApp(
          home: Scaffold(
            body: SingleChildScrollView(
              child: ReleaseNotesMarkdown(
                markdown: '### 新增与优化\n'
                    '- **SIP/TLS 保活**：每 20 秒发送 `OPTIONS` 探测并自动重连\n'
                    '- 支持查看 [发布说明](https://example.invalid/releases)\n',
              ),
            ),
          ),
        ),
      );
      await tester.pumpAndSettle();

      expect(find.textContaining('###'), findsNothing);
      expect(find.textContaining('**'), findsNothing);
      expect(find.textContaining('`'), findsNothing);
      expect(find.textContaining('新增与优化', findRichText: true), findsOneWidget);
      expect(find.textContaining('SIP/TLS 保活', findRichText: true), findsOneWidget);
      expect(find.textContaining('OPTIONS', findRichText: true), findsOneWidget);
      expect(find.textContaining('发布说明', findRichText: true), findsOneWidget);
    },
  );

  testWidgets(
    'NumbersPage supports clear failed, multi-select remove, and clear all flows',
    (tester) async {
      _setPhoneViewport(tester);
      final core = FakePhoneCore(
        initialAccounts: const [
          SipAccountConfig(
            username: 'u1',
            phoneNumber: '+15550007001',
            domain: 'sip.example.test',
            registrarUri: 'sip:sip.example.test:5061;transport=tls',
            password: 'pw',
          ),
          SipAccountConfig(
            username: 'u2',
            phoneNumber: '+15550007002',
            domain: 'sip.example.test',
            registrarUri: 'sip:sip.example.test:5061;transport=tls',
            password: 'pw',
          ),
          SipAccountConfig(
            username: 'u3',
            phoneNumber: '+15550007003',
            domain: 'old.example.test',
            registrarUri: 'sip:old.example.test:5061;transport=tls',
            password: 'pw',
          ),
        ],
      );
      final controller = PhoneController(core: core, history: []);
      addTearDown(controller.dispose);
      await controller.start();
      core.setAccountRegistration(
        'u3@old.example.test',
        CoreRegistration.failed,
        reason: '403 Forbidden',
      );

      await tester.pumpWidget(
        MaterialApp(
          home: Scaffold(
            body: AnimatedBuilder(
              animation: controller,
              builder: (context, _) => NumbersPage(
                controller: controller,
                onDialWithNumber: () {},
              ),
            ),
          ),
        ),
      );
      await tester.pumpAndSettle();

      // 1. Clear failed accounts via cleanup menu.
      await tester.tap(find.byKey(const ValueKey('numbers_cleanup_menu')));
      await tester.pumpAndSettle();
      await tester.tap(find.text('清除失效号码（1）'));
      await tester.pumpAndSettle();
      expect(find.text('清除失效号码'), findsNWidgets(2)); // dialog title + confirm btn
      await tester.tap(find.widgetWithText(FilledButton, '清除失效号码'));
      await tester.pumpAndSettle();
      expect(controller.accounts, hasLength(2));
      expect(find.text('+15550007003'), findsNothing);

      // 2. Multi-select mode and remove one selected account.
      await tester.tap(find.byKey(const ValueKey('numbers_cleanup_menu')));
      await tester.pumpAndSettle();
      await tester.tap(find.text('多选清除'));
      await tester.pumpAndSettle();
      expect(find.byKey(const ValueKey('numbers_selection_bar')), findsOneWidget);
      await tester.tap(find.text('+15550007002'));
      await tester.pumpAndSettle();
      await tester.tap(find.widgetWithText(FilledButton, '删除（1）'));
      await tester.pumpAndSettle();
      await tester.tap(find.widgetWithText(FilledButton, '确认清除'));
      await tester.pumpAndSettle();
      expect(controller.accounts.map((a) => a.displayNumber), ['+15550007001']);

      // 3. Clear all remaining accounts.
      await tester.tap(find.byKey(const ValueKey('numbers_cleanup_menu')));
      await tester.pumpAndSettle();
      await tester.tap(find.text('清除全部号码（1）'));
      await tester.pumpAndSettle();
      await tester.tap(find.widgetWithText(FilledButton, '确认全部清除'));
      await tester.pumpAndSettle();
      expect(controller.accounts, isEmpty);
    },
  );
}

class _StreamingBatchFakeCore extends FakePhoneCore {
  _StreamingBatchFakeCore(this._completer);

  final Completer<List<String>> _completer;

  @override
  Future<List<String>> scanQrCodes() => _completer.future;
}

class _WidgetReadinessFakeCore extends FakePhoneCore {
  _WidgetReadinessFakeCore(this.readiness, {super.initialAccounts});

  BackgroundReadiness readiness;
  final List<String> openedTargets = [];
  int dismissCalls = 0;

  @override
  Future<BackgroundReadiness?> getBackgroundReadiness() async => readiness;

  @override
  Future<BackgroundReadiness?> dismissBackgroundReadinessPrompt() async {
    dismissCalls++;
    readiness = BackgroundReadiness(
      supported: readiness.supported,
      notificationsEnabled: readiness.notificationsEnabled,
      fullScreenIntentAllowed: readiness.fullScreenIntentAllowed,
      ignoringBatteryOptimizations: readiness.ignoringBatteryOptimizations,
      incomingChannelReady: readiness.incomingChannelReady,
      microphoneGranted: readiness.microphoneGranted,
      microphoneMuted: readiness.microphoneMuted,
      promptSuppressed: true,
      manufacturer: readiness.manufacturer,
    );
    return readiness;
  }

  @override
  Future<void> openBackgroundSetting(String target) async {
    openedTargets.add(target);
  }
}
