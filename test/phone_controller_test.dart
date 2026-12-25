import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:phone/core/call_history_store.dart';
import 'package:phone/core/fake_phone_core.dart';
import 'package:phone/core/native_phone_core.dart';
import 'package:phone/core/phone_core.dart';
import 'package:phone/core/provisioning.dart';
import 'package:phone/models/phone_models.dart';
import 'package:phone/state/phone_controller.dart';
import 'package:phone/utils/format.dart';

class _MemoryHistoryStore implements CallHistoryStore {
  List<CallRecord> saved = [];

  @override
  Future<List<CallRecord>> load() async => saved;

  @override
  Future<void> save(List<CallRecord> records) async {
    saved = List.of(records);
  }
}

SipAccountConfig _sampleAccount({
  required String username,
  bool enabled = true,
  String label = '',
  String group = '默认分组',
}) {
  return SipAccountConfig(
    username: username,
    authUsername: username,
    domain: 'sip.example.test',
    registrarUri: 'sip:sip.example.test:5061;transport=tls',
    transport: 'tls',
    srtp: 'mandatory',
    ha1: '0123456789abcdef0123456789abcdef',
    label: label,
    group: group,
    enabled: enabled,
  );
}

class _PendingDialCore extends FakePhoneCore {
  _PendingDialCore() : super(initialAccounts: [_sampleAccount(username: 'test')]);

  final accepted = Completer<void>();
  final ends = StreamController<CallEndInfo>.broadcast(sync: true);
  final states = StreamController<CoreCall?>.broadcast(sync: true);

  @override
  Stream<CallEndInfo> get callEnded => ends.stream;

  @override
  Stream<CoreCall?> get calls => states.stream;

  @override
  Future<void> dial(String number, {String? accountKey, String? attemptId}) => accepted.future;

  @override
  Future<void> dispose() async {
    await ends.close();
    await states.close();
    await super.dispose();
  }
}

void main() {
  test('revoked explicit caller blocks just that line even when SIP stays registered', () async {
    final core = FakePhoneCore(initialAccounts: [
      _sampleAccount(username: 'sample-a'),
      _sampleAccount(username: 'sample-b'),
    ]);
    final phone = PhoneController(core: core, history: []);
    addTearDown(phone.dispose);
    await phone.start();
    phone.setNumber('+1234');
    await phone.dial();
    core.simulateRemoteEnd(code: 403, sipReasons: const [
      'SIP;cause=403;text="OUTBOUND_NUMBER_NOT_BOUND"',
    ]);
    expect(phone.callNotice?.title, '主叫号码未绑定');
    expect(phone.canDial, isFalse);
    expect(phone.lines.last.canDial, isTrue);
    expect(phone.history.single.peer, '+1234');
  });

  test('Baresip setup failure keeps the selected target and only a numeric diagnostic', () async {
    final core = _PendingDialCore();
    final phone = PhoneController(core: core, history: []);
    addTearDown(phone.dispose);
    await phone.start();
    phone.setNumber('+1234');
    final dialing = phone.dial();
    core.accepted.completeError(const PhoneCoreException(
      'BARESIP_ERROR', 'private detail', nativeStatus: 101,
    ));
    await expectLater(dialing, throwsA(isA<PhoneCoreException>()));
    expect(phone.callNotice?.message, contains('网络'));
    expect(phone.callNotice?.message, isNot(contains('private detail')));
    expect(phone.history.single.diagnostic, matches(r'^Baresip 101 · [a-f0-9]{16}$'));
    expect(phone.number, '+1234');
    expect(phone.canDial, isTrue);
  });

  test('dial feedback: Telecom refusal preserves the target and records one safe failure', () async {
    final core = _PendingDialCore();
    final store = _MemoryHistoryStore();
    final phone = PhoneController(core: core, historyStore: store, history: []);
    addTearDown(phone.dispose);
    await phone.start();
    phone.setNumber('+1234');
    final result = phone.dial();
    expect(phone.canDial, isFalse);
    core.accepted.completeError(const PhoneCoreException('TELECOM_REJECTED', 'private detail'));
    await expectLater(result, throwsA(isA<PhoneCoreException>()));
    expect(phone.number, '+1234');
    expect(phone.callNotice?.message, contains('系统'));
    expect(phone.callNotice?.message, isNot(contains('private detail')));
    expect(store.saved.single.outcome, CallOutcome.failed);
    final restored = CallRecord.fromJson(store.saved.single.toJson());
    expect(restored.diagnostic, matches(r'^TELECOM_REJECTED · [a-f0-9]{16}$'));
    expect(restored.diagnostic, phone.callNotice?.diagnostic);
    expect(phone.canDial, isTrue);
  });

  test('dial feedback: an end before the first state survives a duplicate callback', () async {
    final core = _PendingDialCore();
    final phone = PhoneController(core: core, history: []);
    addTearDown(phone.dispose);
    await phone.start();
    phone.setNumber('+1234');
    core.accepted.complete();
    await phone.dial();
    for (var i = 0; i < 2; i++) {
      core.ends.add(const CallEndInfo(code: 486));
      core.states.add(null);
    }
    expect(phone.number, '+1234');
    expect(phone.history.single.outcome, CallOutcome.rejected);
    expect(phone.callNotice?.title, contains('正忙'));
  });

  testWidgets('dial feedback: no callback times out and cannot erase newly typed digits', (tester) async {
    final core = _PendingDialCore();
    final phone = PhoneController(core: core, history: []);
    addTearDown(phone.dispose);
    await phone.start();
    phone.setNumber('+1234');
    core.accepted.complete();
    await phone.dial();
    expect(phone.number, '+1234');
    expect(phone.canDial, isFalse);
    await tester.pump(const Duration(seconds: 16));
    expect(phone.history.single.outcome, CallOutcome.failed);
    expect(phone.callNotice?.message, contains('超时'));
    expect(phone.canDial, isTrue);
    phone.setNumber('4321');
    core.states.add(null);
    expect(phone.number, '4321');
    expect(phone.history, hasLength(1));
  });

  test('dial feedback: a non-local end without a SIP status is not a cancellation', () async {
    final core = FakePhoneCore(initialAccounts: [_sampleAccount(username: 'test')]);
    final phone = PhoneController(core: core, history: []);
    addTearDown(phone.dispose);
    await phone.start();
    phone.setNumber('+1234');
    await phone.dial();
    core.simulateRemoteEnd(code: 0, reason: 'private detail');
    expect(phone.history.single.outcome, CallOutcome.failed);
    expect(phone.callNotice?.message, isNot(contains('private detail')));
    expect(phone.number, '+1234');
  });

  test('fresh controller with no accounts prompts binding and disables dialing', () async {
    final controller = PhoneController(history: []);
    await controller.start();

    expect(controller.needsBinding, isTrue);
    expect(controller.demoMode, isFalse);
    expect(controller.selectedLine.id, 'unbound');

    controller.appendDigit('1');
    controller.appendDigit('0');
    controller.appendDigit('0');
    expect(controller.canDial, isFalse);
  });

  test('call history is persisted across controller starts', () async {
    final store = _MemoryHistoryStore();
    final first = PhoneController(historyStore: store);
    await first.start();
    await first.setDemoMode(true);

    first.appendDigit('1');
    first.appendDigit('0');
    first.appendDigit('0');
    await first.dial();
    first.simulateConnected();
    await first.hangup();
    await Future<void>.delayed(Duration.zero);

    expect(store.saved, hasLength(1));

    final second = PhoneController(historyStore: store);
    await second.start();
    expect(second.history, hasLength(1));
    expect(second.history.first.peer, '100');
  });

  test('dial, answer and hangup create a completed record in demo mode', () async {
    final controller = PhoneController(history: []);
    await controller.start();
    await controller.setDemoMode(true);

    controller.appendDigit('9');
    controller.appendDigit('1');
    controller.appendDigit('9');
    controller.appendDigit('6');
    expect(controller.canDial, isTrue);

    await controller.dial();
    expect(controller.call, isNotNull);
    expect(controller.number, isEmpty);

    controller.simulateConnected();
    expect(controller.call?.phase, CallPhase.active);

    await controller.hangup();
    expect(controller.call, isNull);
    expect(controller.history.first.peer, '9196');
    expect(controller.history.first.outcome, CallOutcome.completed);
  });

  test('offline line disables dialing', () async {
    final core = FakePhoneCore(
      initialAccounts: [
        _sampleAccount(
          username: '+15550001001',
          enabled: false,
          label: '停用测试号',
        ),
      ],
    );
    final controller = PhoneController(core: core, history: []);
    await controller.start();

    controller.appendDigit('1');
    expect(controller.demoMode, isFalse);
    expect(controller.needsBinding, isFalse);
    expect(controller.selectedLine.status, LineStatus.offline);
    expect(controller.canDial, isFalse);
  });

  test('unanswered incoming call distinguishes remote missed vs local rejected', () async {
    final core = FakePhoneCore();
    final controller = PhoneController(core: core, history: []);
    await controller.start();
    await controller.setDemoMode(true);

    controller.simulateIncoming();
    expect(controller.call?.phase, CallPhase.incoming);
    await controller.hangup();
    expect(controller.history.first.outcome, CallOutcome.rejected);
    expect(controller.history.first.direction, CallDirection.incoming);

    core.simulateIncoming(peer: '10086');
    core.simulateRemoteEnd(code: 487, reason: 'Request Terminated');
    expect(controller.history.first.outcome, CallOutcome.missed);
    expect(controller.history.first.direction, CallDirection.incoming);
  });

  test('importing provisioning accounts fulfills binding and keeps existing numbers online', () async {
    final controller = PhoneController(history: []);
    await controller.start();
    expect(controller.needsBinding, isTrue);

    await controller.importProvisioningText('''
{
  "sip_proxy": "<sip:sip.example.test:5061;transport=tls>;lr",
  "accounts": [
    {
      "sip_username": "c_phone_3001",
      "number": "+15550003001",
      "domain": "sip.example.test",
      "ha1": "0123456789abcdef0123456789abcdef",
      "label": "一号线",
      "group": "客服组"
    }
  ]
}
''');

    expect(controller.needsBinding, isFalse);
    expect(controller.demoMode, isFalse);
    expect(controller.accounts, hasLength(1));
    expect(controller.accounts.first.accountKey, 'c_phone_3001@sip.example.test');
    expect(controller.accounts.first.displayNumber, '+15550003001');
    expect(controller.selectedLine.number, '+15550003001');
    expect(controller.accounts.first.registration, CoreRegistration.registered);

    await controller.importProvisioningText('''
{
  "sip_proxy": "<sip:sip.example.test:5061;transport=tls>;lr",
  "sip_username": "+15550003002",
  "domain": "sip.example.test",
  "ha1": "fedcba9876543210fedcba9876543210",
  "label": "二号线",
  "group": "售后组"
}
''');

    expect(controller.accounts, hasLength(2));
    expect(controller.onlineCount, 2);

    await controller.removeAccount('c_phone_3001@sip.example.test');
    await controller.removeAccount('+15550003002@sip.example.test');
    expect(controller.needsBinding, isTrue);
  });

  test('updateAccountMeta, selectDefaultAccount, setAccountEnabled, toggleHold and AI transfer', () async {
    final core = FakePhoneCore(
      initialAccounts: [
        _sampleAccount(username: '+15550004001', label: 'A', group: '一组'),
        _sampleAccount(username: '+15550004002', label: 'B', group: '二组'),
      ],
    );
    final controller = PhoneController(core: core, history: []);
    await controller.start();

    await controller.updateAccountMeta(
      '+15550004002@sip.example.test',
      label: 'VIP 专线',
      group: '售后组',
    );
    await controller.selectDefaultAccount('+15550004002@sip.example.test');
    expect(controller.defaultAccountKey, '+15550004002@sip.example.test');
    expect(controller.selectedLine.label, 'VIP 专线');
    expect(controller.selectedLine.group, '售后组');

    controller.simulateIncoming(
      aiTransfer: true,
      riskLevel: 'high_risk',
      riskTag: 'fraud_suspected',
    );
    expect(controller.call?.ownNumber, '+15550004002');
    expect(controller.call?.transferSource, 'ai');
    expect(controller.call?.transferReason, '客户申请人工售后');
    expect(controller.call?.riskLevel, 'high_risk');
    expect(controller.call?.riskTag, 'fraud_suspected');

    await controller.answer();
    expect(controller.call?.phase, CallPhase.active);
    await controller.toggleHold();
    expect(controller.call?.held, isTrue);

    await controller.hangup();
    expect(controller.history.first.ownNumber, '+15550004002');
    expect(controller.history.first.transferSource, 'ai');
    expect(controller.history.first.transferReason, '客户申请人工售后');
    expect(controller.history.first.riskLevel, 'high_risk');
    expect(controller.history.first.riskTag, 'fraud_suspected');

    await controller.setAccountEnabled('+15550004002@sip.example.test', false);
    controller.appendDigit('9');
    expect(controller.canDial, isFalse);
  });

  test('hangup force-clears call state even if native core throws', () async {
    final core = _FailingHangupPhoneCore(
      initialAccounts: [_sampleAccount(username: '+15550004099')],
    );
    final controller = PhoneController(core: core, history: []);
    await controller.start();

    controller.setNumber('9191');
    await controller.dial();
    expect(controller.call, isNotNull);

    await controller.hangup();
    expect(controller.call, isNull);
    expect(controller.history, isNotEmpty);
    expect(controller.history.first.peer, '9191');
    expect(controller.history.first.outcome, CallOutcome.cancelled);
    expect(controller.callNotice, isNull);
  });

  test('remote 486 rejection records rejected outcome and exposes callNotice', () async {
    final core = FakePhoneCore(
      initialAccounts: [_sampleAccount(username: '+15550004099')],
    );
    final controller = PhoneController(core: core, history: []);
    await controller.start();

    controller.setNumber('9202');
    await controller.dial();
    core.simulateRemoteEnd(code: 486, reason: 'Busy Here');

    expect(controller.call, isNull);
    expect(controller.history.first.outcome, CallOutcome.rejected);
    expect(controller.history.first.endReason, '对方正在通话中或挂断了来电。');
    expect(controller.callNotice?.peer, '9202');
    expect(controller.callNotice?.title, '对方正忙或已拒接');
    expect(controller.callNotice?.isWarning, isTrue);
  });

  test('carrier credit limit Reason maps to failed outcome and friendly credit notice', () async {
    final core = FakePhoneCore(
      initialAccounts: [_sampleAccount(username: '+15550004099')],
    );
    final controller = PhoneController(core: core, history: []);
    await controller.start();

    controller.setNumber('9205');
    await controller.dial();
    core.simulateRemoteEnd(
      code: 403,
      sipReasons: const [
        'Q.850;cause=21',
        'SIP;cause=402;text="CARRIER_CREDIT_LIMIT"',
      ],
    );

    expect(controller.call, isNull);
    expect(controller.history.first.outcome, CallOutcome.failed);
    expect(
      controller.history.first.endReason,
      '运营商计费拦截：可能是本机线路余额/套餐不足，或对方号码欠费停机。',
    );
    expect(controller.callNotice?.title, '余额不足或计费受限');
    expect(controller.callNotice?.isWarning, isFalse);
  });

  test('mid-call ENGINE_MEDIA_FAILED, UPSTREAM_SIP_487, Q.850, and completed elsewhere are handled accurately', () async {
    final core = FakePhoneCore(
      initialAccounts: [_sampleAccount(username: '+15550004099')],
    );
    final controller = PhoneController(core: core, history: []);
    await controller.start();

    // Active call aborted mid-call by ENGINE_MEDIA_FAILED
    controller.setNumber('9201');
    await controller.dial();
    core.simulateConnected();
    core.simulateRemoteEnd(
      code: 200,
      sipReasons: const ['SIP;cause=500;text="ENGINE_MEDIA_FAILED"'],
    );
    expect(controller.history.first.outcome, CallOutcome.failed);
    expect(controller.callNotice?.title, '通话异常中断');

    // Active call aborted mid-call via FreeSWITCH-bridged Q.850 cause=41
    controller.setNumber('9204');
    await controller.dial();
    core.simulateConnected();
    core.simulateRemoteEnd(
      code: 200,
      sipReasons: const ['Q.850;cause=41;text="TEMPORARY_FAILURE"'],
    );
    expect(controller.history.first.outcome, CallOutcome.failed);
    expect(controller.callNotice?.title, '通话异常中断');
    expect(controller.history.first.endReason, contains('媒体连接中断'));

    // Normal mid-call hangup with Q.850 cause=16 must remain completed
    controller.setNumber('9201');
    await controller.dial();
    core.simulateConnected();
    core.simulateRemoteEnd(
      code: 200,
      sipReasons: const ['Q.850;cause=16;text="NORMAL_CLEARING"'],
    );
    expect(controller.history.first.outcome, CallOutcome.completed);
    expect(controller.callNotice, isNull);

    // Outgoing UPSTREAM_SIP_487 without local cancel must be failed, not cancelled
    controller.setNumber('9202');
    await controller.dial();
    core.simulateRemoteEnd(
      code: 487,
      sipReasons: const ['SIP;cause=487;text="UPSTREAM_SIP_487"'],
    );
    expect(controller.history.first.outcome, CallOutcome.failed);
    expect(controller.callNotice?.title, '呼叫被上游中止');

    // LINE_SUSPENDED and Q.850 fallback
    controller.setNumber('9203');
    await controller.dial();
    core.simulateRemoteEnd(
      code: 409,
      sipReasons: const ['SIP;cause=503;text="LINE_SUSPENDED"'],
    );
    expect(controller.history.first.outcome, CallOutcome.failed);
    expect(controller.callNotice?.title, '线路已停用');

    controller.setNumber('9204');
    await controller.dial();
    core.simulateRemoteEnd(
      code: 502,
      sipReasons: const ['Q.850;cause=1;text="UNALLOCATED_NUMBER"'],
    );
    expect(controller.history.first.outcome, CallOutcome.failed);
    expect(controller.callNotice?.title, '空号或号码无效');

    // Incoming call cancelled because answered on another device
    core.simulateIncoming(peer: '10086');
    core.simulateRemoteEnd(
      code: 487,
      sipReasons: const ['SIP;cause=200;text="Call completed elsewhere"'],
    );
    expect(controller.history.first.outcome, CallOutcome.cancelled);
    expect(controller.history.first.endReason, '已在其他设备接听');

    // Format registration errors & localized outcome label
    expect(formatRegistrationError('401 Unauthorized'), '账号认证失败（401），请重新扫码配网');
    expect(formatRegistrationError('408 Request Timeout'), '注册响应超时，正在重试');
    expect(
      formatRegistrationError(
        '503 SSL certificate verification error',
      ),
      'TLS 证书校验或握手失败',
    );
    expect(
      formatRegistrationError('503 Service Unavailable'),
      '网关暂不可用（503），正在重试',
    );
    expect(outcomeLabelFor(CallOutcome.rejected, CallDirection.incoming), '已拒接');
    expect(outcomeLabelFor(CallOutcome.rejected, CallDirection.outgoing), '对方拒接');
  });

  test('importProvisioningBatch tracks added, updated and partial failures', () async {
    final core = FakePhoneCore(
      initialAccounts: [_sampleAccount(username: '+15550005001')],
    );
    final controller = PhoneController(core: core, history: []);
    await controller.start();

    final summary = await controller.importProvisioningBatch(
      [
        'https://prov.example.invalid/t1',
        'https://10.20.30.40/t-tls',
        'https://prov.example.invalid/t1', // duplicate
      ],
      urlFetcher: (url, {bool allowSelfSignedLan = false}) async {
        if (url.contains('t-tls')) {
          throw const FormatException('TLS 证书校验失败；请重试');
        }
        return parseProvisioningPayload('''
{
  "sip_proxy": "<sip:sip.example.test:5061;transport=tls>;lr",
  "accounts": [
    {
      "sip_username": "+15550005001",
      "domain": "sip.example.test",
      "ha1": "0123456789abcdef0123456789abcdef"
    },
    {
      "sip_username": "c_new_5002",
      "number": "+15550005002",
      "domain": "sip.example.test",
      "ha1": "fedcba9876543210fedcba9876543210"
    }
  ]
}
''');
      },
    );

    expect(summary.totalAccounts, 2);
    expect(summary.updatedCount, 1);
    expect(summary.addedCount, 1);
    expect(summary.boundNumbers, ['+15550005001', '+15550005002']);
    expect(summary.tlsFailedUrls, ['https://10.20.30.40/t-tls']);
    expect(summary.failures, hasLength(1));
  });

  test('upsertSipAccounts imports 512 device accounts in one round-trip without re-calling loadAccounts', () async {
    final core = _LoadCountingFakePhoneCore();
    final controller = PhoneController(core: core, history: []);
    await controller.start();
    expect(core.loadAccountsCalls, 1);

    final batch = [
      for (var i = 0; i < 512; i++)
        SipAccountConfig(
          username: 'd_batch512',
          authUsername: 'd_batch512',
          phoneNumber: '+1555${(1000000 + i).toString()}',
          domain: 'sip.example.test',
          registrarUri: 'sip:sip.example.test:5061;transport=tls',
          ha1: '0123456789abcdef0123456789abcdef',
          multiplex: true,
        ),
    ];

    await controller.upsertSipAccounts(batch);

    expect(controller.accounts, hasLength(512));
    expect(core.loadAccountsCalls, 1);
  });

  test('per_number capacity overflow rejects atomically with 0 partial saves', () async {
    final initial = [
      for (var i = 0; i < maxLiveSipTransports - 3; i++) _sampleAccount(username: 'c_init_$i'),
    ];
    final core = FakePhoneCore(initialAccounts: initial);
    final controller = PhoneController(core: core, history: []);
    await controller.start();
    expect(controller.accounts, hasLength(maxLiveSipTransports - 3));

    // Adding four accounts exceeds the transport limit by one.
    // must reject all-or-nothing, bind 0 accounts, and return the explicit capacity error.
    final summary = await controller.importProvisioningBatch(
      ['https://prov.example.invalid/overflow-per-number'],
      urlFetcher: (url, {bool allowSelfSignedLan = false}) async {
        return parseProvisioningPayload('''
{
  "sip_proxy": "<sip:sip.example.test:5061;transport=tls>;lr",
  "accounts": [
    ${[
          for (var i = 0; i < 4; i++)
            '{"slot": $i, "sip_username": "c_extra_$i", "domain": "sip.example.test", "ha1": "0123456789abcdef0123456789abcdef"}'
        ].join(',')}
  ]
}
''');
      },
    );

    expect(summary.totalAccounts, 0);
    expect(summary.addedCount, 0);
    expect(summary.failures, hasLength(1));
    expect(summary.failures.single, contains('超过手机端上限（$maxLiveSipTransports 条）'));
    expect(controller.accounts, hasLength(maxLiveSipTransports - 3));

    // A disabled extra account can be stored but cannot be enabled at capacity.
    await controller.upsertSipAccounts([
      for (var i = maxLiveSipTransports - 3; i < maxLiveSipTransports; i++) _sampleAccount(username: 'c_init_$i'),
      _sampleAccount(username: 'c_disabled_extra', enabled: false),
    ]);
    expect(controller.accounts, hasLength(maxLiveSipTransports + 1));

    await expectLater(
      controller.setAccountEnabled('c_disabled_extra@sip.example.test', true),
      throwsA(
        isA<PhoneCoreException>()
            .having((e) => e.code, 'code', 'SIP_CAPACITY_EXCEEDED')
            .having((e) => e.message, 'message', contains('超过手机端上限')),
      ),
    );
    expect(
      controller.accounts.firstWhere((a) => a.username == 'c_disabled_extra').enabled,
      isFalse,
    );
  });

  test('controller loads background readiness and forwards setting open target', () async {
    final core = _ReadinessFakePhoneCore(
      readiness: const BackgroundReadiness(
        supported: true,
        notificationsEnabled: true,
        fullScreenIntentAllowed: false,
        ignoringBatteryOptimizations: false,
        incomingChannelReady: true,
        manufacturer: 'xiaomi',
      ),
    );
    final controller = PhoneController(core: core, history: []);
    await controller.start();

    expect(controller.backgroundReadiness?.supported, isTrue);
    expect(controller.backgroundReadiness?.allReady, isFalse);
    expect(controller.backgroundReadiness?.needsOemPermissionHint, isTrue);

    await controller.openBackgroundSetting('full_screen_intent');
    expect(core.openedTargets, ['full_screen_intent']);
  });

  test('BackgroundReadiness tracks microphone permission and system mute status', () async {
    final missingPerm = BackgroundReadiness.fromMap({
      'supported': true,
      'notifications_enabled': true,
      'full_screen_intent_allowed': true,
      'ignoring_battery_optimizations': true,
      'incoming_channel_ready': true,
      'microphone_granted': false,
      'microphone_muted': false,
    });
    expect(missingPerm.microphoneGranted, isFalse);
    expect(missingPerm.microphoneReady, isFalse);
    expect(missingPerm.allReady, isFalse);

    final mutedMic = BackgroundReadiness.fromMap({
      'supported': true,
      'notifications_enabled': true,
      'full_screen_intent_allowed': true,
      'ignoring_battery_optimizations': true,
      'incoming_channel_ready': true,
      'microphone_granted': true,
      'microphone_muted': true,
    });
    expect(mutedMic.microphoneMuted, isTrue);
    expect(mutedMic.microphoneReady, isFalse);
    expect(mutedMic.allReady, isFalse);

    final core = _ReadinessFakePhoneCore(readiness: mutedMic);
    final controller = PhoneController(core: core, history: []);
    addTearDown(controller.dispose);
    await controller.start();
    expect(controller.hasMicrophoneWarning, isTrue);
    expect(controller.systemMicrophoneMuted, isTrue);

    core.readiness = const BackgroundReadiness(
      supported: true,
      notificationsEnabled: true,
      fullScreenIntentAllowed: true,
      ignoringBatteryOptimizations: true,
      incomingChannelReady: true,
      microphoneGranted: true,
      microphoneMuted: false,
    );
    await controller.openBackgroundSetting('unmute_microphone');
    expect(core.openedTargets, ['unmute_microphone']);
    expect(controller.hasMicrophoneWarning, isFalse);
  });

  test('BackgroundReadiness dismissal suppresses enhancement-only auto-prompts but keeps critical prompts', () async {
    final suppressedEnhancementOnly = BackgroundReadiness.fromMap({
      'supported': true,
      'notifications_enabled': true,
      'full_screen_intent_allowed': false,
      'ignoring_battery_optimizations': true,
      'incoming_channel_ready': true,
      'microphone_granted': true,
      'microphone_muted': false,
      'prompt_suppressed': true,
    });
    expect(suppressedEnhancementOnly.allReady, isFalse);
    expect(suppressedEnhancementOnly.hasCriticalMissing, isFalse);
    expect(suppressedEnhancementOnly.shouldAutoPrompt, isFalse);

    final criticalMissingEvenWhenSuppressed = BackgroundReadiness.fromMap({
      'supported': true,
      'notifications_enabled': true,
      'full_screen_intent_allowed': false,
      'ignoring_battery_optimizations': true,
      'incoming_channel_ready': true,
      'microphone_granted': false,
      'microphone_muted': false,
      'prompt_suppressed': true,
    });
    expect(criticalMissingEvenWhenSuppressed.hasCriticalMissing, isTrue);
    expect(criticalMissingEvenWhenSuppressed.shouldAutoPrompt, isTrue);

    final core = _ReadinessFakePhoneCore(
      readiness: const BackgroundReadiness(
        supported: true,
        notificationsEnabled: true,
        fullScreenIntentAllowed: false,
        ignoringBatteryOptimizations: true,
        incomingChannelReady: true,
      ),
    );
    final controller = PhoneController(core: core, history: []);
    addTearDown(controller.dispose);
    await controller.start();
    expect(controller.backgroundReadiness?.shouldAutoPrompt, isTrue);

    await controller.dismissBackgroundReadinessPrompt();
    expect(core.dismissCalls, 1);
    expect(controller.backgroundReadiness?.promptSuppressed, isTrue);
    expect(controller.backgroundReadiness?.shouldAutoPrompt, isFalse);
  });

  test('re-scanning same phone numbers on a new domain replaces old entries without hitting the transport limit', () async {
    final initial = [
      for (var i = 0; i < maxLiveSipTransports; i++)
        SipAccountConfig(
          username: 'c_old_$i',
          authUsername: 'c_old_$i',
          phoneNumber: '+1555000800$i',
          domain: 'old.sip.example',
          registrarUri: 'sip:old.sip.example:5061;transport=tls',
          ha1: '0123456789abcdef0123456789abcdef',
          label: i == 2 ? '主客服线' : '',
          group: i == 2 ? 'VIP组' : '默认分组',
        ),
    ];
    final core = FakePhoneCore(initialAccounts: initial);
    final controller = PhoneController(core: core, history: []);
    addTearDown(controller.dispose);
    await controller.start();

    await controller.selectDefaultAccount('c_old_2@old.sip.example');
    expect(controller.accounts, hasLength(maxLiveSipTransports));
    expect(controller.defaultAccountKey, 'c_old_2@old.sip.example');

    final summary = await controller.importProvisioningBatch(
      ['https://prov.example.invalid/new-domain-device'],
      urlFetcher: (url, {bool allowSelfSignedLan = false}) async {
        final items = [
          for (var i = 0; i < maxLiveSipTransports; i++)
            '{"slot": $i, "sip_username": "d_new_01", "number": "+1555000800$i", "domain": "new.sip.example", "ha1": "fedcba9876543210fedcba9876543210", "multiplex": true}',
          '{"slot": $maxLiveSipTransports, "sip_username": "d_new_01", "number": "${initial.first.phoneNumber}99", "domain": "new.sip.example", "ha1": "${initial.first.ha1}", "multiplex": true}',
        ];
        return parseProvisioningPayload('''
{
  "mode": "device",
  "sip_proxy": "<sip:new.sip.example:5061;transport=tls>;lr",
  "accounts": [${items.join(',')}]
}
''');
      },
    );

    expect(summary.failures, isEmpty);
    expect(summary.totalAccounts, maxLiveSipTransports + 1);
    expect(summary.updatedCount, maxLiveSipTransports);
    expect(summary.addedCount, 1);
    expect(controller.accounts, hasLength(maxLiveSipTransports + 1));
    expect(
      controller.accounts.every((a) => a.domain == 'new.sip.example' && a.username == 'd_new_01'),
      isTrue,
    );
    expect(controller.defaultAccountKey, 'd_new_01@new.sip.example#+15550008002');
    expect(controller.selectedLine.number, '+15550008002');
    expect(controller.selectedLine.label, '主客服线');
    expect(controller.selectedLine.group, 'VIP组');
  });

  test('batch account cleanup removes failed, selected, and all accounts safely while keeping history', () async {
    final initial = [
      const SipAccountConfig(
        username: 'u_ok',
        phoneNumber: '+15550009001',
        domain: 'sip.example.test',
        registrarUri: 'sip:sip.example.test:5061;transport=tls',
        password: 'pw',
      ),
      const SipAccountConfig(
        username: 'u_connecting',
        phoneNumber: '+15550009002',
        domain: 'sip.example.test',
        registrarUri: 'sip:sip.example.test:5061;transport=tls',
        password: 'pw',
      ),
      const SipAccountConfig(
        username: 'u_disabled',
        phoneNumber: '+15550009003',
        domain: 'sip.example.test',
        registrarUri: 'sip:sip.example.test:5061;transport=tls',
        password: 'pw',
        enabled: false,
      ),
      const SipAccountConfig(
        username: 'u_failed',
        phoneNumber: '+15550009004',
        domain: 'old.example.test',
        registrarUri: 'sip:old.example.test:5061;transport=tls',
        password: 'pw',
      ),
      const SipAccountConfig(
        username: 'u_nocred',
        phoneNumber: '+15550009005',
        domain: 'old.example.test',
        registrarUri: 'sip:old.example.test:5061;transport=tls',
      ),
    ];
    final core = FakePhoneCore(initialAccounts: initial);
    final history = [
      CallRecord(
        id: 'hist-1',
        peer: '10086',
        direction: CallDirection.outgoing,
        outcome: CallOutcome.completed,
        startedAt: DateTime(2026, 12, 12, 10, 0),
        lineLabel: '+15550009001',
        duration: const Duration(seconds: 25),
      ),
    ];
    final controller = PhoneController(core: core, history: history);
    addTearDown(controller.dispose);
    await controller.start();

    core.setAccountRegistration('u_connecting@sip.example.test', CoreRegistration.registering);
    core.setAccountRegistration(
      'u_failed@old.example.test',
      CoreRegistration.failed,
      reason: '403 Forbidden',
    );
    core.setAccountRegistration(
      'u_nocred@old.example.test',
      CoreRegistration.unregistered,
      reason: '缺少凭据',
    );
    await Future<void>.delayed(Duration.zero);

    expect(controller.failedCount, 2);
    expect(
      controller.failedAccounts.map((a) => a.accountKey),
      unorderedEquals([
        'u_failed@old.example.test',
        'u_nocred@old.example.test',
      ]),
    );

    // 1. Active call must block cleanup.
    controller.setNumber('10086');
    await controller.dial();
    await expectLater(
      controller.removeFailedAccounts(),
      throwsA(isA<StateError>()),
    );
    await controller.hangup();

    // 2. Clear failed accounts only: keeps online, connecting, and disabled.
    final removedFailed = await controller.removeFailedAccounts();
    expect(removedFailed, 2);
    expect(
      controller.accounts.map((a) => a.accountKey),
      unorderedEquals([
        'u_ok@sip.example.test',
        'u_connecting@sip.example.test',
        'u_disabled@sip.example.test',
      ]),
    );
    expect(controller.failedCount, 0);

    // 3. Remove selected (including current default): re-elects remaining default.
    final removedSelected = await controller.removeAccounts([
      'u_ok@sip.example.test',
      'u_disabled@sip.example.test',
    ]);
    expect(removedSelected, 2);
    expect(controller.accounts.map((a) => a.accountKey), ['u_connecting@sip.example.test']);
    expect(controller.defaultAccountKey, 'u_connecting@sip.example.test');

    // 4. Clear all: resets registration while preserving local call history.
    final removedAll = await controller.removeAllAccounts();
    expect(removedAll, 1);
    expect(controller.accounts, isEmpty);
    expect(controller.registration, CoreRegistration.unregistered);
    expect(controller.history.length, greaterThanOrEqualTo(1));
    expect(controller.history.any((r) => r.id == 'hist-1'), isTrue);
  });

  test('speaker route resets to earpiece when a call ends and does not leak into the next call', () async {
    final core = FakePhoneCore(
      initialAccounts: [_sampleAccount(username: '+15550008001')],
    );
    final controller = PhoneController(core: core, history: []);
    await controller.start();

    // Call 1: enable speakerphone, then end the call.
    controller.setNumber('10086');
    await controller.dial();
    core.simulateConnected();
    await controller.toggleSpeaker();
    expect(controller.audioRoute, AudioRoute.speaker);
    expect(controller.call?.speakerOn, isTrue);

    await controller.hangup();
    expect(controller.call, isNull);
    expect(controller.audioRoute, AudioRoute.earpiece);

    // Call 2 (outgoing): must start on earpiece, never stale speaker UI.
    controller.setNumber('10010');
    await controller.dial();
    expect(controller.audioRoute, AudioRoute.earpiece);
    expect(controller.call?.speakerOn, isFalse);
    await controller.hangup();

    // Call 3 (incoming): must also start on earpiece, never stale speaker UI.
    core.simulateIncoming(peer: '10086');
    expect(controller.audioRoute, AudioRoute.earpiece);
    expect(controller.call?.speakerOn, isFalse);
    await controller.hangup();
  });
}

class _ReadinessFakePhoneCore extends FakePhoneCore {
  _ReadinessFakePhoneCore({required this.readiness});

  BackgroundReadiness? readiness;
  final List<String> openedTargets = [];
  int dismissCalls = 0;

  @override
  Future<BackgroundReadiness?> getBackgroundReadiness() async => readiness;

  @override
  Future<BackgroundReadiness?> dismissBackgroundReadinessPrompt() async {
    dismissCalls++;
    final cur = readiness;
    if (cur == null) return null;
    readiness = BackgroundReadiness(
      supported: cur.supported,
      notificationsEnabled: cur.notificationsEnabled,
      fullScreenIntentAllowed: cur.fullScreenIntentAllowed,
      ignoringBatteryOptimizations: cur.ignoringBatteryOptimizations,
      incomingChannelReady: cur.incomingChannelReady,
      microphoneGranted: cur.microphoneGranted,
      microphoneMuted: cur.microphoneMuted,
      promptSuppressed: true,
      manufacturer: cur.manufacturer,
    );
    return readiness;
  }

  @override
  Future<void> openBackgroundSetting(String target) async {
    openedTargets.add(target);
  }
}

class _LoadCountingFakePhoneCore extends FakePhoneCore {
  int loadAccountsCalls = 0;

  @override
  Future<List<CoreAccountState>> loadAccounts() {
    loadAccountsCalls += 1;
    return super.loadAccounts();
  }
}

class _FailingHangupPhoneCore extends FakePhoneCore {
  _FailingHangupPhoneCore({super.initialAccounts});

  @override
  Future<void> hangup(String callId) async {
    throw StateError('session terminated');
  }
}
