import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:phone/core/app_updater.dart';
import 'package:phone/core/fake_phone_core.dart';
import 'package:phone/core/phone_core.dart';
import 'package:phone/models/phone_models.dart';
import 'package:phone/models/sound_settings.dart';
import 'package:phone/screens/active_call_page.dart';
import 'package:phone/screens/dialer_page.dart';
import 'package:phone/screens/home_shell.dart';
import 'package:phone/screens/provisioning_sheet.dart';
import 'package:phone/screens/sound_settings_page.dart';
import 'package:phone/state/phone_controller.dart';
import 'package:phone/widgets/readiness_dialog.dart';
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
  test('PhoneSoundSettings and SoundEnvironment round-trip and clamp defaults', () {
    const original = PhoneSoundSettings(
      ringtoneMode: RingtoneMode.customFile,
      ringtoneUri: 'content://media/external/audio/media/42',
      ringtoneTitle: '系统铃声A',
      customFilePath: '/data/user/0/local.simhub.phone/files/ringtones/custom_ringtone.mp3',
      customFileName: 'favorite.mp3',
      customDurationMs: 28500,
      ringtoneVolume: 85,
      ascendingRingtone: true,
      vibrateOnIncoming: true,
      vibrationPattern: VibrationPattern.heartbeat,
      volumeKeySilencesRing: false,
      dialpadHapticEnabled: true,
      dialpadHapticStrength: HapticStrength.strong,
      dialpadToneEnabled: false,
      callStateVibrate: false,
      aiNoiseSuppression: false,
    );

    final decoded = PhoneSoundSettings.fromMap(original.toMap());
    expect(decoded.ringtoneMode, RingtoneMode.customFile);
    expect(decoded.customFileName, 'favorite.mp3');
    expect(decoded.customDurationMs, 28500);
    expect(decoded.ringtoneVolume, 85);
    expect(decoded.ascendingRingtone, isTrue);
    expect(decoded.vibrationPattern, VibrationPattern.heartbeat);
    expect(decoded.volumeKeySilencesRing, isFalse);
    expect(decoded.dialpadHapticStrength, HapticStrength.strong);
    expect(decoded.dialpadToneEnabled, isFalse);
    expect(decoded.callStateVibrate, isFalse);
    expect(decoded.aiNoiseSuppression, isFalse);

    final fallback = PhoneSoundSettings.fromMap({
      'ringtone_mode': 'unknown_mode',
      'ringtone_volume': 240,
      'vibration_pattern': 'bogus',
      'dialpad_haptic_strength': 'invalid',
    });
    expect(fallback.ringtoneMode, RingtoneMode.systemDefault);
    expect(fallback.ringtoneVolume, 100);
    expect(fallback.vibrationPattern, VibrationPattern.standard);
    expect(fallback.dialpadHapticStrength, HapticStrength.medium);
    expect(fallback.aiNoiseSuppression, isTrue);

    final env = SoundEnvironment.fromMap({
      'supported': true,
      'system_default_ringtone_title': 'MiRemix',
      'system_ringer_mode': 'vibrate',
      'system_ring_volume_pct': 0,
      'has_vibrator': true,
      'ai_noise_suppression_supported': true,
    });
    expect(env.supported, isTrue);
    expect(env.systemDefaultRingtoneTitle, 'MiRemix');
    expect(env.systemRingerMode, SystemRingerMode.vibrate);
    expect(env.isSystemMuted, isTrue);
    expect(env.aiNoiseSuppressionSupported, isTrue);
  });

  test('PhoneController loads, picks, updates and deletes sound settings', () async {
    final core = FakePhoneCore()
      ..soundSettings = const PhoneSoundSettings(
        ringtoneMode: RingtoneMode.builtinSoft,
        ringtoneVolume: 70,
      )
      ..soundEnvironment = const SoundEnvironment(
        supported: true,
        systemDefaultRingtoneTitle: '默认铃声',
      );
    final controller = PhoneController(core: core, history: []);
    addTearDown(controller.dispose);

    await controller.start();
    expect(controller.soundSettings.ringtoneMode, RingtoneMode.builtinSoft);
    expect(controller.soundSettings.ringtoneVolume, 70);
    expect(controller.soundEnvironment.systemDefaultRingtoneTitle, '默认铃声');

    core.fakeSystemPickerResult = const PickedSystemRingtone(
      mode: RingtoneMode.systemUri,
      uri: 'content://settings/system/ringtone/99',
      title: '清晨微风',
    );
    await controller.pickSystemRingtone();
    expect(controller.soundSettings.ringtoneMode, RingtoneMode.systemUri);
    expect(controller.soundSettings.ringtoneTitle, '清晨微风');
    expect(core.soundSettings.ringtoneUri, 'content://settings/system/ringtone/99');

    core.fakeCustomPickerResult = const ImportedCustomRingtone(
      filePath: '/tmp/custom_ringtone.mp3',
      fileName: 'my_song.mp3',
      durationMs: 18000,
    );
    await controller.pickCustomRingtone();
    expect(controller.soundSettings.ringtoneMode, RingtoneMode.customFile);
    expect(controller.soundSettings.customFileName, 'my_song.mp3');

    await controller.removeCustomRingtone();
    expect(core.deleteCustomRingtoneCalls, 1);
    expect(controller.soundSettings.ringtoneMode, RingtoneMode.systemDefault);
    expect(controller.soundSettings.hasCustomFile, isFalse);
  });

  test('dialpad, DTMF, call connection and call end trigger expected feedback', () async {
    final core = FakePhoneCore(
      initialAccounts: const [
        SipAccountConfig(
          username: 'c_1001',
          phoneNumber: '+15550001001',
          domain: 'sip.example.test',
          registrarUri: 'sip:sip.example.test:5061;transport=tls',
          password: 'pw',
        ),
      ],
    );
    final controller = PhoneController(core: core, history: []);
    addTearDown(controller.dispose);
    await controller.start();

    controller.appendDigit('1');
    controller.appendDigit('2');
    controller.backspace();
    controller.clearNumber();
    expect(core.recordedDialKeys, ['1', '2']);
    expect(core.recordedHaptics, ['key', 'action']);

    controller.setNumber('10086');
    await controller.dial();
    core.simulateConnected();
    await controller.sendDtmf('#');
    await controller.hangup();

    expect(core.recordedDialKeys, ['1', '2', '#']);
    expect(core.recordedHaptics, containsAllInOrder(['key', 'action', 'action', 'call_connected', 'action', 'call_ended']));
  });

  test('demo incoming call starts ringing preview and stops on silence, answer or hangup', () async {
    final core = FakePhoneCore();
    final controller = PhoneController(core: core, history: []);
    addTearDown(controller.dispose);
    await controller.start();
    await controller.setDemoMode(true);

    controller.simulateIncoming();
    expect(core.previewPlaying, isTrue);
    expect(core.lastPreviewWithVibration, isTrue);
    expect(controller.ringSilenced, isFalse);

    await controller.silenceIncomingRing();
    expect(controller.ringSilenced, isTrue);
    expect(core.previewPlaying, isFalse);

    await controller.hangup();
    expect(controller.call, isNull);
    expect(controller.ringSilenced, isFalse);

    controller.simulateIncoming();
    expect(core.previewPlaying, isTrue);
    await controller.answer();
    expect(controller.call?.phase, CallPhase.active);
    expect(core.previewPlaying, isFalse);
  });

  testWidgets('dialpad long-press 0 enters + and long-press backspace clears number', (tester) async {
    _setPhoneViewport(tester);
    final core = FakePhoneCore();
    final controller = PhoneController(core: core, history: []);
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

    await tester.longPress(find.byKey(const ValueKey('dial-key-0')));
    await tester.tap(find.byKey(const ValueKey('dial-key-8')));
    await tester.tap(find.byKey(const ValueKey('dial-key-6')));
    await tester.pump();

    expect(controller.number, '+86');
    expect(core.recordedDialKeys, ['+', '8', '6']);

    await tester.longPress(find.byTooltip('退格'));
    await tester.pump();
    expect(controller.number, isEmpty);
  });

  testWidgets('SoundSettingsPage previews ringtones, patterns, strengths and stops on pop', (tester) async {
    _setPhoneViewport(tester);
    final core = FakePhoneCore();

    await tester.pumpWidget(
      MaterialApp(
        home: HomeShell(core: core),
      ),
    );
    await tester.pumpAndSettle();

    await tester.tap(find.byTooltip('铃声与触感'));
    await tester.pumpAndSettle();

    expect(find.text('铃声与触感'), findsOneWidget);
    expect(find.text('来电铃声'), findsOneWidget);

    await tester.tap(find.text('轻柔和弦（内置）'));
    await tester.pumpAndSettle();
    expect(core.soundSettings.ringtoneMode, RingtoneMode.builtinSoft);

    await tester.tap(find.text('试听当前铃声'));
    await tester.pump();
    expect(core.previewPlaying, isTrue);
    expect(find.text('停止试听'), findsOneWidget);

    await tester.scrollUntilVisible(find.text('心跳节拍'), 200);
    await tester.ensureVisible(find.text('心跳节拍'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('心跳节拍'));
    await tester.pump();
    expect(core.soundSettings.vibrationPattern, VibrationPattern.heartbeat);
    expect(core.previewedPatterns, [VibrationPattern.heartbeat]);

    await tester.scrollUntilVisible(find.text('干脆'), 200);
    await tester.ensureVisible(find.text('干脆'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('干脆'));
    await tester.pump();
    expect(core.soundSettings.dialpadHapticStrength, HapticStrength.strong);
    expect(core.previewedStrengths, [HapticStrength.strong]);

    Navigator.of(tester.element(find.text('铃声与触感'))).pop();
    await tester.pumpAndSettle();
    expect(core.previewPlaying, isFalse);
  });

  testWidgets('ActiveCallPage incoming call allows silencing ringtone without hanging up', (tester) async {
    _setPhoneViewport(tester);
    final core = FakePhoneCore();
    final controller = PhoneController(core: core, history: []);
    addTearDown(controller.dispose);
    await controller.start();
    await controller.setDemoMode(true);
    controller.simulateIncoming();

    await tester.pumpWidget(
      MaterialApp(
        home: ActiveCallPage(controller: controller),
      ),
    );
    await tester.pump();

    expect(find.text('静音铃声'), findsOneWidget);
    await tester.tap(find.text('静音铃声'));
    await tester.pump();

    expect(find.text('铃声已静音'), findsOneWidget);
    expect(controller.ringSilenced, isTrue);
    expect(controller.call, isNotNull);
  });

  testWidgets('screens and bottom sheets clear Android 3-button navigation bar inset', (
    tester,
  ) async {
    _setPhoneViewport(tester);
    tester.view.padding = const FakeViewPadding(top: 32, bottom: 48);
    tester.view.viewPadding = const FakeViewPadding(top: 32, bottom: 48);
    addTearDown(() {
      tester.view.resetPadding();
      tester.view.resetViewPadding();
    });
    const navBarTop = 915.0 - 48.0;

    final core = _BottomInsetFakeCore(
      const BackgroundReadiness(
        supported: true,
        notificationsEnabled: false,
        fullScreenIntentAllowed: false,
        ignoringBatteryOptimizations: false,
        incomingChannelReady: true,
      ),
    );
    final updater = AppUpdaterController.disabled();
    addTearDown(updater.dispose);

    await tester.pumpWidget(
      MaterialApp(
        home: HomeShell(core: core, updater: updater),
      ),
    );
    await tester.pumpAndSettle();

    expect(tester.getRect(find.text('拨号')).bottom, lessThanOrEqualTo(navBarTop));

    // SoundSettingsPage ListView stays strictly above the 48dp bottom nav bar.
    await tester.tap(find.byTooltip('铃声与触感'));
    await tester.pumpAndSettle();
    expect(
      tester.getRect(find.byType(ListView)).bottom,
      lessThanOrEqualTo(navBarTop),
    );
    Navigator.of(tester.element(find.byType(SoundSettingsPage))).pop();
    await tester.pumpAndSettle();

    // Readiness bottom sheet CTA clears 48dp bottom nav bar.
    final shellContext = tester.element(find.byType(DialerPage));
    final controller =
        tester.widget<DialerPage>(find.byType(DialerPage)).controller;
    showBackgroundReadinessDialog(shellContext, controller: controller);
    await tester.pumpAndSettle();
    expect(
      tester.getRect(find.text('开启下一项')).bottom,
      lessThanOrEqualTo(navBarTop),
    );
    Navigator.of(shellContext).pop();
    await tester.pumpAndSettle();

    // Update bottom sheet CTA clears 48dp bottom nav bar.
    showUpdateSheet(
      shellContext,
      updater: updater,
      isInCall: () => false,
    );
    await tester.pumpAndSettle();
    expect(
      tester.getRect(find.text('检查更新')).bottom,
      lessThanOrEqualTo(navBarTop),
    );
    Navigator.of(shellContext).pop();
    await tester.pumpAndSettle();

    // Provisioning bottom sheet CTA clears 48dp bottom nav bar.
    showProvisioningSheet(shellContext, controller);
    await tester.pumpAndSettle();
    expect(
      tester.getRect(find.text('解析并绑定')).bottom,
      lessThanOrEqualTo(navBarTop),
    );
    Navigator.of(shellContext).pop();
    await tester.pumpAndSettle();
  });

  testWidgets('SoundSettingsPage toggles AI noise suppression when supported by engine', (
    tester,
  ) async {
    _setPhoneViewport(tester);
    final core = FakePhoneCore()
      ..soundEnvironment = const SoundEnvironment(
        supported: true,
        aiNoiseSuppressionSupported: true,
      );
    final controller = PhoneController(core: core, history: []);
    addTearDown(controller.dispose);
    await controller.start();

    await tester.pumpWidget(
      MaterialApp(
        home: SoundSettingsPage(controller: controller),
      ),
    );
    await tester.pumpAndSettle();

    final toggleFinder = find.text('AI 语音降噪（RNNoise）');
    await tester.scrollUntilVisible(toggleFinder, 250);
    expect(toggleFinder, findsOneWidget);
    expect(controller.soundSettings.aiNoiseSuppression, isTrue);

    await tester.tap(toggleFinder);
    await tester.pumpAndSettle();
    expect(controller.soundSettings.aiNoiseSuppression, isFalse);
    expect(core.soundSettings.aiNoiseSuppression, isFalse);
  });

  testWidgets('SoundSettingsPage toggles auto-record and CallRecord round-trips recording metadata', (
    tester,
  ) async {
    _setPhoneViewport(tester);
    final core = FakePhoneCore()
      ..soundEnvironment = const SoundEnvironment(
        supported: true,
        aiNoiseSuppressionSupported: true,
        callRecordingSupported: true,
      );
    final controller = PhoneController(core: core, history: []);
    addTearDown(controller.dispose);
    await controller.start();

    await tester.pumpWidget(
      MaterialApp(
        home: SoundSettingsPage(controller: controller),
      ),
    );
    await tester.pumpAndSettle();

    final autoRecFinder = find.text('通话自动录音');
    await tester.scrollUntilVisible(autoRecFinder, 250);
    expect(autoRecFinder, findsOneWidget);
    expect(controller.soundSettings.autoRecordCalls, isFalse);

    await tester.tap(autoRecFinder);
    await tester.pumpAndSettle();
    expect(controller.soundSettings.autoRecordCalls, isTrue);
    expect(core.soundSettings.autoRecordCalls, isTrue);

    final rec = CallRecord(
      id: 'rec-1',
      peer: '15550100010',
      direction: CallDirection.outgoing,
      outcome: CallOutcome.completed,
      startedAt: DateTime.utc(2026, 12, 18, 10, 0),
      lineLabel: '测试线路',
      duration: const Duration(seconds: 38),
      recordingPath: '/data/user/0/local.simhub.phone.baresip/files/recordings/call_1.m4a',
      recordingDurationMs: 36500,
    );
    final restored = CallRecord.fromJson(rec.toJson());
    expect(restored.hasRecording, isTrue);
    expect(restored.recordingPath, rec.recordingPath);
    expect(restored.recordingDurationMs, 36500);
    expect(restored.copyWithoutRecording().hasRecording, isFalse);
  });
}

class _BottomInsetFakeCore extends FakePhoneCore {
  _BottomInsetFakeCore(this._readiness);

  final BackgroundReadiness _readiness;

  @override
  Future<BackgroundReadiness?> getBackgroundReadiness() async => _readiness;
}
