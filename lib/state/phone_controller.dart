import 'dart:async';
import 'dart:math';

import 'package:flutter/foundation.dart';

import '../core/call_history_store.dart';
import '../core/debug_sip_config.dart';
import '../core/fake_phone_core.dart';
import '../core/native_phone_core.dart';
import '../core/phone_core.dart';
import '../core/provisioning.dart';
import '../models/phone_models.dart';
import '../models/sound_settings.dart';
import '../utils/format.dart';

class CallBannerNotice {
  const CallBannerNotice({
    required this.peer,
    required this.title,
    required this.message,
    this.isWarning = false,
    this.diagnostic,
  });

  final String peer;
  final String title;
  final String message;
  final bool isWarning;
  final String? diagnostic;
}

const _demoLine = PhoneLine(
  id: 'demo',
  label: '本地演示分机',
  number: '本地演示 · 不拨真实电话',
  status: LineStatus.ready,
  group: '演示',
);

const _unboundLine = PhoneLine(
  id: 'unbound',
  label: '尚未绑定号码',
  number: '请先扫码绑定通话号码',
  status: LineStatus.offline,
  group: '未绑定',
  enabled: false,
);

class PhoneController extends ChangeNotifier {
  PhoneController({
    PhoneCore? core,
    List<CallRecord>? history,
    this.historyStore,
  })  : _core = core ?? FakePhoneCore(),
        history = history ?? [] {
    _subscriptions = [
      _core.accounts.listen((next) {
        _applyAccounts(next);
        notifyListeners();
      }),
      _core.registration.listen((state) {
        if (!demoMode || _core is FakePhoneCore) {
          registration = state;
          notifyListeners();
        }
      }),
      _core.callEnded.listen((info) {
        if (!demoMode || _core is FakePhoneCore) {
          _pendingEndInfo = info;
        }
      }),
      _core.calls.listen((next) {
        if (!demoMode || _core is FakePhoneCore) {
          _onCallChanged(next);
        }
      }),
      _core.audioRoute.listen((route) {
        if (!demoMode || _core is FakePhoneCore) {
          audioRoute = route;
          final current = call;
          if (current != null) {
            call = current.copyWith(speakerOn: route == AudioRoute.speaker);
          }
          notifyListeners();
        }
      }),
      _core.availableAudioRoutes.listen((routes) {
        if ((!demoMode || _core is FakePhoneCore) && routes.isNotEmpty) {
          availableAudioRoutes = routes;
          notifyListeners();
        }
      }),
      _core.ringSilenced.listen((silenced) {
        ringSilenced = silenced;
        notifyListeners();
      }),
      _core.ringtonePreviewPlaying.listen((playing) {
        ringtonePreviewPlaying = playing;
        notifyListeners();
      }),
      _core.recordingPlayback.listen((state) {
        recordingPlayback = state;
        notifyListeners();
      }),
    ];
  }

  final PhoneCore _core;
  final CallHistoryStore? historyStore;
  late final List<StreamSubscription<dynamic>> _subscriptions;

  FakePhoneCore? _demoCore;
  List<StreamSubscription<dynamic>> _demoSubscriptions = const [];

  final List<CoreAccountState> accounts = [];
  final List<CallRecord> history;

  bool demoMode = false;
  String number = '';
  CoreCall? call;
  CoreRegistration registration = CoreRegistration.unregistered;
  AudioRoute audioRoute = AudioRoute.earpiece;
  List<AudioRouteDevice> availableAudioRoutes = const [
    AudioRouteDevice(route: AudioRoute.earpiece, label: '听筒'),
    AudioRouteDevice(route: AudioRoute.speaker, label: '扬声器'),
  ];
  CallBannerNotice? callNotice;
  BackgroundReadiness? backgroundReadiness;
  PhoneSoundSettings soundSettings = const PhoneSoundSettings();
  SoundEnvironment soundEnvironment = const SoundEnvironment();
  bool ringSilenced = false;
  bool ringtonePreviewPlaying = false;
  RecordingPlaybackState recordingPlayback = const RecordingPlaybackState();

  CoreCall? _pendingDial;
  String? _outgoingAttemptId;
  final _denied = <String, String>{};
  Timer? _dialTimer;
  bool get startingCall => _pendingDial != null;

  CallEndInfo? _pendingEndInfo;
  bool _started = false;
  bool _disposed = false;

  @override
  void notifyListeners() {
    if (!_disposed) {
      super.notifyListeners();
    }
  }

  List<PhoneLine> get lines => demoMode
      ? const [_demoLine]
      : [for (final acc in accounts) acc.toPhoneLine()];

  bool get needsBinding => !demoMode && accounts.isEmpty;

  bool get microphoneMissing =>
      !demoMode &&
      backgroundReadiness?.supported == true &&
      !(backgroundReadiness?.microphoneGranted ?? true);

  bool get systemMicrophoneMuted =>
      !demoMode &&
      backgroundReadiness?.supported == true &&
      (backgroundReadiness?.microphoneMuted ?? false);

  bool get hasMicrophoneWarning => microphoneMissing || systemMicrophoneMuted;

  PhoneLine get selectedLine {
    if (demoMode) return _demoLine;
    if (accounts.isEmpty) return _unboundLine;
    final def = accounts.cast<CoreAccountState?>().firstWhere(
          (a) => a?.isDefault == true,
          orElse: () => accounts.first,
        );
    return def!.toPhoneLine();
  }

  String? get defaultAccountKey {
    if (accounts.isEmpty) return null;
    final def = accounts.cast<CoreAccountState?>().firstWhere(
          (a) => a?.isDefault == true,
          orElse: () => accounts.first,
        );
    return def?.accountKey;
  }

  int get onlineCount =>
      accounts.where((a) => a.registration == CoreRegistration.registered).length;

  List<CoreAccountState> get failedAccounts => [
        for (final acc in accounts)
          if (acc.isInvalidOrFailed) acc,
      ];

  int get failedCount => accounts.where((a) => a.isInvalidOrFailed).length;

  bool get canDial =>
      _started &&
      call == null &&
      !startingCall &&
      number.trim().isNotEmpty &&
      selectedLine.canDial &&
      registration == CoreRegistration.registered;

  PhoneCore get _activeCore =>
      (demoMode && _core is! FakePhoneCore) ? _ensureDemoCore() : _core;

  FakePhoneCore _ensureDemoCore() {
    final existing = _demoCore;
    if (existing != null) return existing;
    final demo = FakePhoneCore();
    _demoCore = demo;
    _demoSubscriptions = [
      demo.registration.listen((state) {
        if (demoMode) {
          registration = state;
          notifyListeners();
        }
      }),
      demo.callEnded.listen((info) {
        if (demoMode) _pendingEndInfo = info;
      }),
      demo.calls.listen((next) {
        if (demoMode) _onCallChanged(next);
      }),
      demo.audioRoute.listen((route) {
        if (demoMode) {
          audioRoute = route;
          final current = call;
          if (current != null) {
            call = current.copyWith(speakerOn: route == AudioRoute.speaker);
          }
          notifyListeners();
        }
      }),
      demo.availableAudioRoutes.listen((routes) {
        if (demoMode && routes.isNotEmpty) {
          availableAudioRoutes = routes;
          notifyListeners();
        }
      }),
    ];
    return demo;
  }

  Future<void> start() async {
    if (_started) return;
    _started = true;

    final store = historyStore;
    if (store != null) {
      final saved = await store.load();
      if (saved.isNotEmpty) {
        history
          ..clear()
          ..addAll(saved);
        notifyListeners();
      }
    }

    var loaded = await _core.loadAccounts();
    if (loaded.isEmpty) {
      final seed = buildSeedAccountFromEnv();
      if (seed != null) {
        loaded = await _core.upsertAccounts([seed], registerNow: true);
      }
    }

    _applyAccounts(loaded);
    if (accounts.isEmpty) {
      demoMode = false;
      registration = CoreRegistration.unregistered;
    } else {
      demoMode = false;
      await _core.register();
    }
    await refreshBackgroundReadiness();
    await refreshSoundSettings();
    notifyListeners();
  }

  Future<void> refreshSoundSettings() async {
    try {
      final result = await _core.loadSoundSettings();
      soundSettings = result.settings;
      soundEnvironment = result.environment;
      notifyListeners();
    } catch (_) {
      // Ignore on unsupported platforms or when native core is absent.
    }
  }

  Future<void> updateSoundSettings(PhoneSoundSettings next) async {
    soundSettings = next;
    notifyListeners();
    try {
      soundSettings = await _core.saveSoundSettings(next);
      notifyListeners();
    } catch (_) {
      // Keep local in-memory preference if persistence fails.
    }
  }

  Future<PickedSystemRingtone?> pickSystemRingtone() async {
    final picked = await _core.pickSystemRingtone();
    if (picked == null) return null;
    final next = soundSettings.copyWith(
      ringtoneMode: picked.mode,
      ringtoneUri: picked.uri,
      ringtoneTitle: picked.title,
    );
    await updateSoundSettings(next);
    return picked;
  }

  Future<ImportedCustomRingtone?> pickCustomRingtone() async {
    final imported = await _core.pickCustomRingtone();
    if (imported == null) return null;
    final next = soundSettings.copyWith(
      ringtoneMode: RingtoneMode.customFile,
      customFilePath: imported.filePath,
      customFileName: imported.fileName,
      customDurationMs: imported.durationMs,
    );
    await updateSoundSettings(next);
    return imported;
  }

  Future<void> removeCustomRingtone() async {
    await stopRingtonePreview();
    await _core.deleteCustomRingtone();
    final nextMode = soundSettings.ringtoneMode == RingtoneMode.customFile
        ? RingtoneMode.systemDefault
        : soundSettings.ringtoneMode;
    await updateSoundSettings(
      soundSettings.copyWith(
        ringtoneMode: nextMode,
        customFilePath: '',
        customFileName: '',
        customDurationMs: 0,
      ),
    );
  }

  Future<RingtonePreviewResult> startRingtonePreview() async {
    final result = await _core.startRingtonePreview();
    if (result.started) {
      ringtonePreviewPlaying = true;
      notifyListeners();
    }
    return result;
  }

  Future<void> updateRingtonePreviewVolume(int volume) =>
      _core.updateRingtonePreviewVolume(volume);

  Future<void> stopRingtonePreview() async {
    await _core.stopRingtonePreview();
    if (ringtonePreviewPlaying) {
      ringtonePreviewPlaying = false;
      notifyListeners();
    }
  }

  Future<void> previewHapticStrength(HapticStrength strength) =>
      _core.previewHapticStrength(strength);

  Future<void> previewVibrationPattern(VibrationPattern pattern) =>
      _core.previewVibrationPattern(pattern);

  Future<void> silenceIncomingRing() async {
    if (!ringSilenced) {
      ringSilenced = true;
      notifyListeners();
    }
    if (demoMode) {
      await _core.stopRingtonePreview();
    } else {
      await _core.silenceIncomingRing();
    }
  }

  Future<void> refreshBackgroundReadiness() async {
    try {
      final status = await _core.getBackgroundReadiness();
      backgroundReadiness = status;
      notifyListeners();
    } catch (_) {
      // Ignore on unsupported platforms or when native core is absent.
    }
  }

  Future<void> openBackgroundSetting(String target) async {
    try {
      await _core.openBackgroundSetting(target);
      await refreshBackgroundReadiness();
    } catch (_) {
      // Ignore if setting screen is unavailable on this device.
    }
  }

  Future<void> dismissBackgroundReadinessPrompt() async {
    final cur = backgroundReadiness;
    if (cur != null) {
      backgroundReadiness = BackgroundReadiness(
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
      notifyListeners();
    }
    try {
      final status = await _core.dismissBackgroundReadinessPrompt();
      if (status != null) {
        backgroundReadiness = status;
        notifyListeners();
      }
    } catch (_) {
      // Ignore on unsupported platforms or when native core is absent.
    }
  }

  Future<void> setDemoMode(bool enabled) async {
    if (call != null) {
      throw StateError('通话进行中无法切换模式');
    }
    if (!enabled && accounts.isEmpty) {
      throw StateError('请先导入或添加至少一个 SIP 号码');
    }
    demoMode = enabled;
    if (enabled) {
      final core = _activeCore;
      if (_core is! FakePhoneCore) {
        await _core.unregister();
      }
      await core.register();
    } else {
      await _core.register();
      _syncAggregateRegistration();
    }
    notifyListeners();
  }

  Future<ProvisioningImportResult> importProvisioningUrl(
    String rawUrl, {
    String? groupOverride,
    String? labelPrefix,
    String? registrarOverride,
    bool allowSelfSignedLan = false,
  }) async {
    final result = await fetchProvisioningUrl(
      rawUrl,
      allowSelfSignedLan: allowSelfSignedLan,
    );
    final configs = result.toSipAccountConfigs(
      groupOverride: groupOverride,
      labelPrefix: labelPrefix,
      registrarOverride: registrarOverride,
      allowSelfSignedTls: allowSelfSignedLan,
    );
    await upsertSipAccounts(configs);
    return result;
  }

  Future<ProvisioningImportResult> importProvisioningText(
    String rawText, {
    String? groupOverride,
    String? labelPrefix,
    String? registrarOverride,
    bool allowSelfSignedTls = false,
  }) async {
    final result = parseProvisioningPayload(rawText);
    final configs = result.toSipAccountConfigs(
      groupOverride: groupOverride,
      labelPrefix: labelPrefix,
      registrarOverride: registrarOverride,
      allowSelfSignedTls: allowSelfSignedTls,
    );
    await upsertSipAccounts(configs);
    return result;
  }

  Future<BatchProvisioningSummary> importProvisioningBatch(
    List<String> items, {
    String? groupOverride,
    String? labelPrefix,
    String? registrarOverride,
    bool allowSelfSignedLan = false,
    Future<ProvisioningImportResult> Function(
      String url, {
      bool allowSelfSignedLan,
    })?
        urlFetcher,
  }) async {
    final existingKeys = {for (final acc in accounts) acc.accountKey};
    final existingPhoneIds = {
      for (final acc in accounts)
        if (acc.phoneIdentity.isNotEmpty) acc.phoneIdentity,
    };
    final collected = <String, SipAccountConfig>{};
    final failures = <String>[];
    final tlsFailedUrls = <String>[];
    final failedInputs = <String>[];
    final fetch = urlFetcher ?? fetchProvisioningUrl;

    final seenInputs = <String>{};
    for (var i = 0; i < items.length; i++) {
      final rawItem = items[i].trim();
      if (rawItem.isEmpty || !seenInputs.add(rawItem)) continue;

      final normalizedUrl = unwrapProvisioningUrl(rawItem);
      final isUrl = !normalizedUrl.contains('\n') &&
          !normalizedUrl.contains('\r') &&
          (normalizedUrl.toLowerCase().startsWith('https://') ||
              normalizedUrl.toLowerCase().startsWith('http://'));
      try {
        final result = isUrl
            ? await fetch(
                normalizedUrl,
                allowSelfSignedLan: allowSelfSignedLan,
              )
            : parseProvisioningPayload(rawItem);
        final configs = result.toSipAccountConfigs(
          groupOverride: groupOverride,
          labelPrefix: labelPrefix,
          registrarOverride: registrarOverride,
          allowSelfSignedTls: allowSelfSignedLan,
        );
        for (final cfg in configs) {
          final dedupKey = cfg.phoneIdentity.isNotEmpty
              ? 'phone:${cfg.phoneIdentity}'
              : 'key:${cfg.accountKey}';
          collected[dedupKey] = cfg;
        }
      } on FormatException catch (err) {
        final label = isUrl ? _shortUrlLabel(normalizedUrl, i + 1) : '第 ${i + 1} 项';
        failures.add('$label：${err.message}');
        failedInputs.add(isUrl ? normalizedUrl : rawItem);
        if (isUrl) {
          final uri = Uri.tryParse(normalizedUrl);
          if (uri != null &&
              uri.scheme.toLowerCase() == 'https' &&
              isPrivateLanHost(uri.host) &&
              err.message.contains('TLS')) {
            tlsFailedUrls.add(normalizedUrl);
          }
        }
      } catch (err) {
        final label = isUrl ? _shortUrlLabel(normalizedUrl, i + 1) : '第 ${i + 1} 项';
        failures.add('$label：$err');
        failedInputs.add(isUrl ? normalizedUrl : rawItem);
      }
    }

    final configs = collected.values.toList();
    if (configs.isNotEmpty) {
      try {
        await upsertSipAccounts(configs);
      } catch (err) {
        failures.add('$err');
        final existingFailed = failedInputs.toSet();
        for (final rawItem in seenInputs) {
          if (existingFailed.add(rawItem)) {
            failedInputs.add(rawItem);
          }
        }
        return BatchProvisioningSummary(
          addedCount: 0,
          updatedCount: 0,
          totalAccounts: 0,
          boundNumbers: const [],
          failures: failures,
          tlsFailedUrls: tlsFailedUrls,
          failedInputs: failedInputs,
        );
      }
    }

    var addedCount = 0;
    var updatedCount = 0;
    final boundNumbers = <String>[];
    for (final cfg in configs) {
      final isExisting = existingKeys.contains(cfg.accountKey) ||
          (cfg.phoneIdentity.isNotEmpty &&
              existingPhoneIds.contains(cfg.phoneIdentity));
      if (isExisting) {
        updatedCount++;
      } else {
        addedCount++;
      }
      final display = cfg.phoneNumber.trim().isNotEmpty
          ? cfg.phoneNumber.trim()
          : cfg.username.trim();
      if (display.isNotEmpty) boundNumbers.add(display);
    }

    return BatchProvisioningSummary(
      addedCount: addedCount,
      updatedCount: updatedCount,
      totalAccounts: configs.length,
      boundNumbers: boundNumbers,
      failures: failures,
      tlsFailedUrls: tlsFailedUrls,
      failedInputs: failedInputs,
    );
  }

  static String _shortUrlLabel(String rawUrl, int index) {
    final uri = Uri.tryParse(rawUrl);
    if (uri == null || uri.host.isEmpty) return '链接 #$index';
    return '${uri.host} (#$index)';
  }

  Future<void> addOrUpdateAccount(SipAccountConfig config) =>
      upsertSipAccounts([config]);

  Future<void> upsertSipAccounts(List<SipAccountConfig> configs) async {
    if (configs.isEmpty) return;
    final refreshed = await _core.upsertAccounts(configs, registerNow: true);
    for (final cfg in configs) {
      _denied.remove(cfg.accountKey);
    }
    _applyAccounts(refreshed);
    demoMode = false;
    _syncAggregateRegistration();
    notifyListeners();
  }

  Future<void> updateAccountMeta(
    String accountKey, {
    String? label,
    String? group,
  }) async {
    await _core.updateAccountMeta(accountKey, label: label, group: group);
    final refreshed = await _core.loadAccounts();
    _applyAccounts(refreshed);
    notifyListeners();
  }

  Future<void> setAccountEnabled(String accountKey, bool enabled) async {
    await _core.setAccountEnabled(accountKey, enabled);
    final refreshed = await _core.loadAccounts();
    _applyAccounts(refreshed);
    _syncAggregateRegistration();
    notifyListeners();
  }

  Future<void> removeAccount(String accountKey) async {
    await removeAccounts([accountKey]);
  }

  Future<int> removeAccounts(Iterable<String> accountKeys) async {
    if (call != null) {
      throw StateError('通话进行中无法清除号码');
    }
    final existingKeys = {for (final acc in accounts) acc.accountKey};
    final targets = <String>[];
    final seen = <String>{};
    for (final raw in accountKeys) {
      final key = raw.trim();
      if (key.isEmpty || !existingKeys.contains(key) || !seen.add(key)) {
        continue;
      }
      targets.add(key);
    }
    if (targets.isEmpty) return 0;

    final refreshed = await _core.removeAccounts(targets);
    _applyAccounts(refreshed);
    if (accounts.isEmpty) {
      registration = CoreRegistration.unregistered;
    } else {
      _syncAggregateRegistration();
    }
    notifyListeners();
    return targets.length;
  }

  Future<int> removeFailedAccounts() =>
      removeAccounts([for (final acc in failedAccounts) acc.accountKey]);

  Future<int> removeAllAccounts() =>
      removeAccounts([for (final acc in accounts) acc.accountKey]);

  Future<void> selectDefaultAccount(String accountKey) async {
    await _core.selectDefaultAccount(accountKey);
    final refreshed = await _core.loadAccounts();
    _applyAccounts(refreshed);
    if (demoMode && accounts.isNotEmpty) {
      demoMode = false;
    }
    notifyListeners();
  }

  Future<void> reconnectAll() async {
    if (demoMode || accounts.isEmpty) return;
    await _core.register();
    notifyListeners();
  }

  void selectLine(PhoneLine line) {
    if (demoMode || line.id == 'demo') return;
    unawaited(selectDefaultAccount(line.id));
  }

  Future<String?> scanQrCode() => _core.scanQrCode();

  Future<List<String>> scanQrCodes() => _core.scanQrCodes();

  Stream<String> get batchQrScans => _core.batchQrScans;

  Future<void> reportBatchScanStatus(
    String raw, {
    required bool ok,
    required String message,
  }) =>
      _core.reportBatchScanStatus(raw, ok: ok, message: message);

  void dismissCallNotice() {
    if (callNotice == null) return;
    callNotice = null;
    notifyListeners();
  }

  void appendDigit(String digit) {
    if (startingCall) return;
    if (call != null || number.length >= 20) return;
    if (callNotice != null) callNotice = null;
    number += digit;
    unawaited(_core.triggerDialKeyFeedback(digit).catchError((_) {}));
    notifyListeners();
  }

  void backspace() {
    if (startingCall) return;
    if (number.isEmpty) return;
    number = number.substring(0, number.length - 1);
    unawaited(_core.triggerHaptic('key').catchError((_) {}));
    notifyListeners();
  }

  void clearNumber() {
    if (startingCall) return;
    if (number.isEmpty) return;
    number = '';
    unawaited(_core.triggerHaptic('action').catchError((_) {}));
    notifyListeners();
  }

  void setNumber(String value) {
    if (startingCall) return;
    number = value;
    notifyListeners();
  }

  Future<void> dial() async {
    if (!canDial) return;
    unawaited(refreshBackgroundReadiness());
    final random = Random.secure();
    final attempt = CoreCall(
      id: List.generate(
        8,
        (_) => random.nextInt(256).toRadixString(16).padLeft(2, '0'),
      ).join(),
      peer: number.trim(),
      direction: CallDirection.outgoing,
      phase: CallPhase.dialing,
      lineLabel: selectedLine.label,
      ownNumber: selectedLine.number,
      accountKey: defaultAccountKey ?? '',
      startedAt: DateTime.now(),
    );
    _pendingDial = attempt;
    _pendingEndInfo = null;
    callNotice = null;
    // This covers a lost method reply or event, never ringing or connected calls.
    _dialTimer = Timer(const Duration(seconds: 15), () {
      _failDial(attempt, 'DIAL_TIMEOUT');
    });
    unawaited(_core.triggerHaptic('action').catchError((_) {}));
    notifyListeners();
    try {
      await _activeCore.dial(
        attempt.peer,
        accountKey: demoMode ? null : defaultAccountKey,
        attemptId: attempt.id,
      );
    } catch (error) {
      if (error is PhoneCoreException) {
        _failDial(attempt, error.code, nativeStatus: error.nativeStatus);
      } else {
        _failDial(attempt, 'DIAL_FAILED');
      }
      rethrow;
    }
  }

  void _finishDial() {
    _dialTimer?.cancel();
    _dialTimer = null;
    _pendingDial = null;
  }

  void _failDial(CoreCall attempt, String code, {int? nativeStatus}) {
    if (!identical(_pendingDial, attempt)) return;
    _finishDial();
    _record(
      attempt,
      CallEndInfo(failureCode: code, nativeStatus: nativeStatus),
      attemptId: attempt.id,
    );
    notifyListeners();
  }

  void simulateIncoming({
    bool aiTransfer = false,
    String? riskLevel,
    String? riskTag,
  }) {
    final core = _activeCore;
    if (core is FakePhoneCore) {
      core.simulateIncoming(
        peer: aiTransfer ? '13800138000' : '10086',
        ownNumber: demoMode ? '本地演示分机' : selectedLine.number,
        transferSource: aiTransfer ? 'ai' : null,
        transferReason: aiTransfer ? '客户申请人工售后' : null,
        riskLevel: riskLevel,
        riskTag: riskTag,
      );
    }
  }

  void simulateConnected() {
    final core = _activeCore;
    if (core is FakePhoneCore) core.simulateConnected();
  }

  Future<void> answer() async {
    final current = call;
    if (current == null || !current.isIncoming) return;
    unawaited(refreshBackgroundReadiness());
    unawaited(_core.triggerHaptic('action').catchError((_) {}));
    await _activeCore.answer(current.id);
  }

  Future<void> hangup() async {
    final current = call;
    if (current == null) return;
    unawaited(_core.triggerHaptic('action').catchError((_) {}));
    try {
      await _activeCore.hangup(current.id);
    } catch (_) {
      if (call?.id == current.id) {
        _pendingEndInfo = const CallEndInfo(localHangup: true);
        _onCallChanged(null);
      }
    }
  }

  Future<void> toggleMute() async {
    final current = call;
    if (current == null) return;
    unawaited(_core.triggerHaptic('action').catchError((_) {}));
    await _activeCore.setMute(!current.muted);
  }

  bool get callRecordingSupported =>
      soundEnvironment.callRecordingSupported || demoMode;

  Future<void> toggleHold() async {
    final current = call;
    if (current == null || !current.isActive) return;
    unawaited(_core.triggerHaptic('action').catchError((_) {}));
    await _activeCore.setHold(!current.held);
  }

  Future<void> toggleRecording() async {
    final current = call;
    if (current == null || !current.isActive || !callRecordingSupported) return;
    unawaited(_core.triggerHaptic('action').catchError((_) {}));
    await _activeCore.setRecording(!current.recording);
  }

  Future<void> toggleRecordingPlayback(String path) async {
    if (recordingPlayback.playing && recordingPlayback.path == path) {
      await _core.stopRecordingPlayback();
      return;
    }
    await _core.playRecording(path);
  }

  Future<void> stopRecordingPlayback() => _core.stopRecordingPlayback();

  Future<bool> shareRecording(String path) => _core.shareRecording(path);

  Future<void> deleteCallRecording(CallRecord target) async {
    final path = target.recordingPath;
    if (path == null || path.isEmpty) return;
    await _core.deleteRecording(path);
    final index = history.indexWhere(
      (item) => item.id == target.id && item.recordingPath == path,
    );
    if (index >= 0) {
      history[index] = history[index].copyWithoutRecording();
      notifyListeners();
      unawaited(historyStore?.save(history));
    }
  }

  bool get hasExternalAudioDevice => availableAudioRoutes.any(
        (d) => d.route == AudioRoute.bluetooth || d.route == AudioRoute.wired,
      );

  Future<void> refreshAudioRoutes() async {
    try {
      final routes = await _activeCore.getAvailableAudioRoutes();
      if (routes.isNotEmpty) {
        availableAudioRoutes = routes;
        notifyListeners();
      }
    } catch (_) {
      // Ignore if audio route enumeration is unavailable.
    }
  }

  Future<void> toggleSpeaker() async {
    final current = call;
    if (current == null) return;
    final next = current.speakerOn ? AudioRoute.earpiece : AudioRoute.speaker;
    await selectAudioRoute(next);
  }

  Future<void> selectAudioRoute(AudioRoute route, {int? deviceId}) async {
    if (call == null) return;
    unawaited(_core.triggerHaptic('action').catchError((_) {}));
    audioRoute = route;
    final current = call;
    if (current != null) {
      call = current.copyWith(speakerOn: route == AudioRoute.speaker);
    }
    notifyListeners();
    await _activeCore.setAudioRoute(route, deviceId: deviceId);
  }

  Future<void> sendDtmf(String digit) async {
    if (call == null) return;
    unawaited(_core.triggerDialKeyFeedback(digit).catchError((_) {}));
    await _activeCore.sendDtmf(digit);
  }

  void clearHistory() {
    if (history.isEmpty) return;
    history.clear();
    notifyListeners();
    unawaited(_core.clearRecordings().catchError((_) {}));
    unawaited(historyStore?.save(history));
  }

  void _applyAccounts(List<CoreAccountState> next) {
    accounts
      ..clear()
      ..addAll(next.map((a) {
        if (a.access != null) _denied.remove(a.accountKey);
        return a.copyWith(access: _denied[a.accountKey]);
      }));
    if (!demoMode) {
      _syncAggregateRegistration();
    }
  }

  void _syncAggregateRegistration() {
    if (accounts.isEmpty) {
      registration = CoreRegistration.unregistered;
      return;
    }
    if (accounts.any((a) => a.registration == CoreRegistration.registered)) {
      registration = CoreRegistration.registered;
    } else if (accounts.any((a) => a.registration == CoreRegistration.registering)) {
      registration = CoreRegistration.registering;
    } else if (accounts.any((a) => a.registration == CoreRegistration.failed)) {
      registration = CoreRegistration.failed;
    } else {
      registration = CoreRegistration.unregistered;
    }
  }

  void _onCallChanged(CoreCall? next) {
    final previous = call;
    final attempt = _pendingDial;
    if (next == null) {
      final info = _pendingEndInfo;
      _pendingEndInfo = null;
      if (previous != null) {
        _record(previous, info, attemptId: _outgoingAttemptId);
        _outgoingAttemptId = null;
      } else if (attempt != null && info != null) {
        _finishDial();
        _record(attempt, info, attemptId: attempt.id);
      }
    } else if (attempt != null && !next.isIncoming) {
      _outgoingAttemptId = attempt.id;
      _finishDial();
      number = '';
    }
    call = next;
    final enteringIncoming =
        next?.phase == CallPhase.incoming && previous?.phase != CallPhase.incoming;
    final leavingIncoming =
        previous?.phase == CallPhase.incoming && next?.phase != CallPhase.incoming;

    if (enteringIncoming || next == null) {
      ringSilenced = false;
    }
    if (demoMode) {
      if (enteringIncoming) {
        unawaited(
          _core
              .startRingtonePreview(loop: true, withVibration: true)
              .catchError((_) => const RingtonePreviewResult(
                    started: false,
                    systemMuted: false,
                  )),
        );
      } else if (leavingIncoming) {
        unawaited(_core.stopRingtonePreview().catchError((_) {}));
    unawaited(_core.stopRecordingPlayback().catchError((_) {}));
      }
    }
    if (previous != null &&
        !previous.isIncoming &&
        previous.phase != CallPhase.active &&
        next?.phase == CallPhase.active) {
      unawaited(_core.triggerHaptic('call_connected').catchError((_) {}));
    }
    if (previous == null && next != null) {
      if (!next.speakerOn && audioRoute == AudioRoute.speaker) {
        audioRoute = AudioRoute.earpiece;
      }
      unawaited(refreshAudioRoutes());
      unawaited(refreshBackgroundReadiness());
    }
    if (previous != null && next == null) {
      audioRoute = AudioRoute.earpiece;
      unawaited(_core.triggerHaptic('call_ended').catchError((_) {}));
    }
    notifyListeners();
  }

  void _record(CoreCall finished, CallEndInfo? endInfo, {String? attemptId}) {
    final summary = describeCallEnd(finished: finished, info: endInfo);
    final failed = summary.outcome == CallOutcome.failed ||
        summary.outcome == CallOutcome.rejected;
    if (failed && !finished.isIncoming && finished.answeredAt == null && !demoMode) {
      final key = finished.accountKey;
      final reason = sipReasonToken(endInfo?.sipReasons ?? const []) ?? endInfo?.failureCode;
      if (const {'OUTBOUND_NUMBER_NOT_BOUND', 'OUTBOUND_NOT_ALLOWED',
          'BINDING_EXPIRED', 'ACCOUNT_DISABLED'}.contains(reason)) {
        final index = accounts.indexWhere((a) => a.accountKey == key);
        if (index >= 0) {
          _denied[key] = reason!;
          accounts[index] = accounts[index].copyWith(access: reason);
        }
      }
      final core = _core;
      if (core is NativePhoneCore && attemptId != null) {
        unawaited(core.reportDialFailure(
          key, attemptId, reason, endInfo?.code,
          DateTime.now().difference(finished.startedAt).inMilliseconds,
        ));
      }
    }
    final diagnostic = failed && attemptId != null && !finished.isIncoming
        ? dialDiagnostic(attemptId, endInfo)
        : null;
    if (!finished.isIncoming && finished.answeredAt == null && failed) {
      number = finished.peer;
    }
    if (summary.noticeTitle != null && summary.noticeMessage != null) {
      callNotice = CallBannerNotice(
        peer: finished.peer,
        title: summary.noticeTitle!,
        message: summary.noticeMessage!,
        isWarning: summary.isWarning,
        diagnostic: diagnostic,
      );
    }

    final answeredAt = finished.answeredAt;
    final duration =
        answeredAt == null ? null : DateTime.now().difference(answeredAt);

    history.insert(
      0,
      CallRecord(
        id: finished.id,
        peer: finished.peer,
        direction: finished.direction,
        outcome: summary.outcome,
        startedAt: finished.startedAt,
        lineLabel: finished.lineLabel,
        duration: duration,
        ownNumber: finished.ownNumber.trim().isEmpty ? null : finished.ownNumber,
        transferSource: finished.transferSource,
        transferReason: finished.transferReason,
        riskLevel: finished.riskLevel,
        riskTag: finished.riskTag,
        endReason: summary.recordReason ?? summary.noticeMessage,
        diagnostic: diagnostic,
        recordingPath: endInfo?.recordingPath,
        recordingDurationMs: endInfo?.recordingDurationMs,
      ),
    );
    if (history.length > 200) history.removeRange(200, history.length);
    unawaited(historyStore?.save(history));
  }

  @override
  void dispose() {
    _disposed = true;
    _finishDial();
    unawaited(_core.stopRingtonePreview().catchError((_) {}));
    unawaited(_core.stopRecordingPlayback().catchError((_) {}));
    for (final subscription in _subscriptions) {
      unawaited(subscription.cancel());
    }
    for (final subscription in _demoSubscriptions) {
      unawaited(subscription.cancel());
    }
    unawaited(_demoCore?.dispose());
    unawaited(_core.dispose());
    super.dispose();
  }
}
