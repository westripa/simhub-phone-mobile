import 'dart:async';

import '../models/phone_models.dart';
import '../models/sound_settings.dart';
import 'native_phone_core.dart';
import 'phone_core.dart';

/// In-memory core used in unit/widget tests and local demo mode.
/// It never opens a socket and never touches a real phone line.
class FakePhoneCore implements PhoneCore {
  FakePhoneCore({List<SipAccountConfig>? initialAccounts}) {
    if (initialAccounts != null && initialAccounts.isNotEmpty) {
      for (var i = 0; i < initialAccounts.length; i++) {
        final cfg = initialAccounts[i];
        _accounts.add(
          CoreAccountState(
            accountKey: cfg.accountKey,
            username: cfg.username.trim(),
            authUsername: cfg.authUsername.trim(),
            phoneNumber: cfg.phoneNumber.trim(),
            domain: cfg.domain.trim(),
            realm: cfg.realm.trim(),
            registrarUri: cfg.registrarUri.trim(),
            transport: cfg.transport.trim().toLowerCase(),
            srtp: cfg.srtp.trim().toLowerCase(),
            label: cfg.label.trim(),
            group: normalizeAccountGroup(cfg.group),
            enabled: cfg.enabled,
            isDefault: i == 0,
            hasCredential: _hasSecret(cfg),
            multiplex: cfg.multiplex,
            registration: cfg.enabled
                ? CoreRegistration.registered
                : CoreRegistration.unregistered,
          ),
        );
      }
      _defaultAccountKey = _accounts.first.accountKey;
    }
  }

  final _registration = StreamController<CoreRegistration>.broadcast(sync: true);
  final _accountsController =
      StreamController<List<CoreAccountState>>.broadcast(sync: true);
  final _calls = StreamController<CoreCall?>.broadcast(sync: true);
  final _callEnded = StreamController<CallEndInfo>.broadcast(sync: true);
  final _audioRoute = StreamController<AudioRoute>.broadcast(sync: true);
  final _availableAudioRoutes =
      StreamController<List<AudioRouteDevice>>.broadcast(sync: true);
  final _batchQrScans = StreamController<String>.broadcast(sync: true);
  final _ringSilenced = StreamController<bool>.broadcast(sync: true);
  final _ringtonePreviewPlaying = StreamController<bool>.broadcast(sync: true);

  final List<CoreAccountState> _accounts = [];
  String? _defaultAccountKey;
  CoreCall? _call;
  bool _disposed = false;
  List<AudioRouteDevice> _availableRoutes = const [
    AudioRouteDevice(route: AudioRoute.earpiece, label: '听筒'),
    AudioRouteDevice(route: AudioRoute.speaker, label: '扬声器'),
  ];
  List<String> queuedBatchQrCodes = const [];
  final List<({String raw, bool ok, String message})> reportedBatchStatuses = [];

  PhoneSoundSettings soundSettings = const PhoneSoundSettings();
  SoundEnvironment soundEnvironment = const SoundEnvironment(supported: true);
  bool previewPlaying = false;
  bool lastPreviewWithVibration = false;
  bool ringSilencedState = false;
  int? lastPreviewVolume;
  final List<String> recordedDialKeys = [];
  final List<String> recordedHaptics = [];
  final List<HapticStrength> previewedStrengths = [];
  final List<VibrationPattern> previewedPatterns = [];
  PickedSystemRingtone? fakeSystemPickerResult;
  ImportedCustomRingtone? fakeCustomPickerResult;
  int deleteCustomRingtoneCalls = 0;

  @override
  Stream<CoreRegistration> get registration => _registration.stream;

  @override
  Stream<List<CoreAccountState>> get accounts => _accountsController.stream;

  @override
  Stream<CoreCall?> get calls => _calls.stream;

  @override
  Stream<CallEndInfo> get callEnded => _callEnded.stream;

  @override
  Stream<AudioRoute> get audioRoute => _audioRoute.stream;

  @override
  Stream<List<AudioRouteDevice>> get availableAudioRoutes =>
      _availableAudioRoutes.stream;

  @override
  Future<void> initialize(SipConfig config) async {
    // Keep the fake deterministic; only verify that initialization happened.
  }

  @override
  Future<void> register() async {
    _emitRegistration(CoreRegistration.registering);
    if (_accounts.isNotEmpty) {
      for (var i = 0; i < _accounts.length; i++) {
        if (_accounts[i].enabled) {
          _accounts[i] = _accounts[i].copyWith(
            registration: CoreRegistration.registered,
            clearReason: true,
          );
        }
      }
      _emitAccounts();
    }
    _emitRegistration(CoreRegistration.registered);
  }

  @override
  Future<void> unregister() async {
    for (var i = 0; i < _accounts.length; i++) {
      _accounts[i] = _accounts[i].copyWith(
        registration: CoreRegistration.unregistered,
      );
    }
    _emitAccounts();
    _emitRegistration(CoreRegistration.unregistered);
  }

  @override
  Future<List<CoreAccountState>> loadAccounts() async => List.unmodifiable(_accounts);

  @override
  Future<List<CoreAccountState>> upsertAccounts(
    List<SipAccountConfig> configs, {
    bool registerNow = true,
  }) async {
    final slots = List<CoreAccountState?>.from(_accounts);
    final indexByKey = <String, int>{};
    final indicesByPhone = <String, List<int>>{};
    for (var i = 0; i < slots.length; i++) {
      final acc = slots[i]!;
      indexByKey[acc.accountKey] = i;
      final phoneId = acc.phoneIdentity;
      if (phoneId.isNotEmpty) {
        indicesByPhone.putIfAbsent(phoneId, () => <int>[]).add(i);
      }
    }
    var activeCount = slots.length;
    var nextDefaultKey = _defaultAccountKey;

    for (final cfg in configs) {
      final key = cfg.accountKey;
      final phoneId = cfg.phoneIdentity;
      final matched = <int>[];
      final exactIdx = indexByKey[key];
      if (exactIdx != null && slots[exactIdx] != null) {
        matched.add(exactIdx);
      }
      if (phoneId.isNotEmpty) {
        final phoneMatches = indicesByPhone[phoneId];
        if (phoneMatches != null) {
          for (final idx in phoneMatches) {
            if (slots[idx] != null && !matched.contains(idx)) {
              matched.add(idx);
            }
          }
        }
      }

      if (matched.isNotEmpty) {
        final primaryIdx = matched.first;
        final existing = slots[primaryIdx]!;
        var wasDefault = false;
        String fallbackLabel = '';
        String fallbackGroup = defaultAccountGroup;
        for (final idx in matched) {
          final item = slots[idx]!;
          if (item.isDefault || item.accountKey == nextDefaultKey) {
            wasDefault = true;
          }
          if (fallbackLabel.isEmpty && item.label.trim().isNotEmpty) {
            fallbackLabel = item.label.trim();
          }
          final normItemGroup = normalizeAccountGroup(item.group);
          if (fallbackGroup == defaultAccountGroup &&
              normItemGroup != defaultAccountGroup) {
            fallbackGroup = normItemGroup;
          }
          indexByKey.remove(item.accountKey);
          if (idx != primaryIdx) {
            slots[idx] = null;
            activeCount--;
          }
        }

        final incomingGroup = normalizeAccountGroup(cfg.group);
        final resolvedGroup =
            (incomingGroup == defaultAccountGroup &&
                    fallbackGroup != defaultAccountGroup)
                ? fallbackGroup
                : incomingGroup;
        final unchangedTransport = existing.accountKey == key &&
            existing.username == cfg.username.trim() &&
            existing.domain == cfg.domain.trim() &&
            existing.registrarUri == cfg.registrarUri.trim() &&
            existing.transport == cfg.transport.trim().toLowerCase() &&
            existing.srtp == cfg.srtp.trim().toLowerCase() &&
            existing.multiplex == cfg.multiplex &&
            existing.enabled == cfg.enabled;
        final nextReg = !cfg.enabled
            ? CoreRegistration.unregistered
            : (unchangedTransport &&
                    existing.registration == CoreRegistration.registered)
                ? CoreRegistration.registered
                : (registerNow
                    ? CoreRegistration.registered
                    : existing.registration);
        final updated = existing.copyWith(
          accountKey: key,
          username: cfg.username.trim(),
          authUsername: cfg.authUsername.trim(),
          phoneNumber: cfg.phoneNumber.trim().isNotEmpty
              ? cfg.phoneNumber.trim()
              : existing.phoneNumber,
          domain: cfg.domain.trim(),
          realm: cfg.realm.trim(),
          registrarUri: cfg.registrarUri.trim(),
          transport: cfg.transport.trim().toLowerCase(),
          srtp: cfg.srtp.trim().toLowerCase(),
          label: cfg.label.trim().isNotEmpty ? cfg.label.trim() : fallbackLabel,
          group: resolvedGroup,
          enabled: cfg.enabled,
          isDefault: wasDefault,
          hasCredential:
              _hasSecret(cfg) || (existing.accountKey == key && existing.hasCredential),
          multiplex: cfg.multiplex,
          registration: nextReg,
          clearReason: true,
        );
        slots[primaryIdx] = updated;
        indexByKey[key] = primaryIdx;
        final mergedPhoneId = updated.phoneIdentity;
        if (mergedPhoneId.isNotEmpty) {
          indicesByPhone[mergedPhoneId] = <int>[primaryIdx];
        }
        if (wasDefault) {
          nextDefaultKey = key;
        }
      } else {
        final added = CoreAccountState(
          accountKey: key,
          username: cfg.username.trim(),
          authUsername: cfg.authUsername.trim(),
          phoneNumber: cfg.phoneNumber.trim(),
          domain: cfg.domain.trim(),
          realm: cfg.realm.trim(),
          registrarUri: cfg.registrarUri.trim(),
          transport: cfg.transport.trim().toLowerCase(),
          srtp: cfg.srtp.trim().toLowerCase(),
          label: cfg.label.trim(),
          group: normalizeAccountGroup(cfg.group),
          enabled: cfg.enabled,
          isDefault: activeCount == 0,
          hasCredential: _hasSecret(cfg),
          multiplex: cfg.multiplex,
          registration: (registerNow && cfg.enabled)
              ? CoreRegistration.registered
              : CoreRegistration.unregistered,
        );
        final newIdx = slots.length;
        slots.add(added);
        activeCount++;
        indexByKey[key] = newIdx;
        if (phoneId.isNotEmpty) {
          indicesByPhone.putIfAbsent(phoneId, () => <int>[]).add(newIdx);
        }
        if (added.isDefault) {
          nextDefaultKey = key;
        }
      }
    }

    final candidate = slots.nonNulls.toList();
    _ensureLiveTransportCapacity(candidate);
    _accounts
      ..clear()
      ..addAll(candidate);
    _defaultAccountKey = nextDefaultKey;
    _normalizeDefault();
    _emitAccounts();
    _emitAggregateRegistration();
    return List.unmodifiable(_accounts);
  }

  @override
  Future<void> updateAccountMeta(
    String accountKey, {
    String? label,
    String? group,
  }) async {
    final idx = _accounts.indexWhere((a) => a.accountKey == accountKey);
    if (idx < 0) return;
    _accounts[idx] = _accounts[idx].copyWith(
      label: label?.trim() ?? _accounts[idx].label,
      group: group != null ? normalizeAccountGroup(group) : _accounts[idx].group,
    );
    _emitAccounts();
  }

  @override
  Future<void> setAccountEnabled(String accountKey, bool enabled) async {
    final idx = _accounts.indexWhere((a) => a.accountKey == accountKey);
    if (idx < 0) return;
    final next = _accounts[idx].copyWith(
      enabled: enabled,
      registration:
          enabled ? CoreRegistration.registered : CoreRegistration.unregistered,
      clearReason: true,
    );
    if (enabled) {
      final candidate = List<CoreAccountState>.from(_accounts);
      candidate[idx] = next;
      _ensureLiveTransportCapacity(candidate);
    }
    _accounts[idx] = next;
    _emitAccounts();
    _emitAggregateRegistration();
  }

  void _ensureLiveTransportCapacity(List<CoreAccountState> candidate) {
    final keys = <String>{
      for (final acc in candidate)
        if (acc.enabled && acc.hasCredential) acc.sipTransportKey,
    };
    if (keys.length > maxLiveSipTransports) {
      throw PhoneCoreException(
        'SIP_CAPACITY_EXCEEDED',
        '无法绑定：本次操作需要同时维持 ${keys.length} 条底层 SIP 通道，超过手机端上限（$maxLiveSipTransports 条），已拒绝本次绑定且未保存任何号码。请改用设备复用模式（device）或先移除部分旧账号。',
      );
    }
  }

  @override
  Future<void> removeAccount(String accountKey) async {
    await removeAccounts([accountKey]);
  }

  @override
  Future<List<CoreAccountState>> removeAccounts(List<String> accountKeys) async {
    if (accountKeys.isEmpty) {
      return List.unmodifiable(_accounts);
    }
    final keySet = accountKeys.toSet();
    _accounts.removeWhere((a) => keySet.contains(a.accountKey));
    if (_defaultAccountKey != null && keySet.contains(_defaultAccountKey)) {
      _defaultAccountKey = null;
    }
    _normalizeDefault();
    _emitAccounts();
    _emitAggregateRegistration();
    return List.unmodifiable(_accounts);
  }

  /// Test helper: overwrite the registration status and optional reason of a
  /// stored fake account and notify listeners.
  void setAccountRegistration(
    String accountKey,
    CoreRegistration state, {
    String? reason,
  }) {
    final idx = _accounts.indexWhere((a) => a.accountKey == accountKey);
    if (idx < 0) return;
    _accounts[idx] = _accounts[idx].copyWith(
      registration: state,
      reason: reason,
      clearReason: reason == null,
    );
    _emitAccounts();
    _emitAggregateRegistration();
  }

  @override
  Future<void> selectDefaultAccount(String accountKey) async {
    if (_accounts.every((a) => a.accountKey != accountKey)) return;
    _defaultAccountKey = accountKey;
    _normalizeDefault();
    _emitAccounts();
  }

  @override
  Future<void> dial(String number, {String? accountKey, String? attemptId}) async {
    if (_call != null) throw StateError('a call is already active');
    final targetKey = accountKey ?? _defaultAccountKey;
    final slot = _accounts.cast<CoreAccountState?>().firstWhere(
          (a) => a?.accountKey == targetKey,
          orElse: () => _accounts.isNotEmpty ? _accounts.first : null,
        );
    final ownNumber = slot?.displayNumber ?? '';
    final lineLabel = slot == null
        ? '本地演示分机'
        : (slot.label.isNotEmpty ? slot.label : slot.displayNumber);

    _call = CoreCall(
      id: 'fake-${DateTime.now().microsecondsSinceEpoch}',
      peer: number,
      direction: CallDirection.outgoing,
      phase: CallPhase.dialing,
      lineLabel: lineLabel,
      startedAt: DateTime.now(),
      accountKey: slot?.accountKey ?? '',
      ownNumber: ownNumber,
    );
    _calls.add(_call);
  }

  @override
  Future<void> answer(String callId) async {
    final call = _call;
    if (call == null || call.id != callId || !call.isIncoming) return;
    _call = call.copyWith(phase: CallPhase.active, answeredAt: DateTime.now());
    _calls.add(_call);
  }

  @override
  Future<void> hangup(String callId) async {
    if (_call?.id != callId) return;
    _call = null;
    if (!_disposed) {
      _callEnded.add(const CallEndInfo(localHangup: true));
      _audioRoute.add(AudioRoute.earpiece);
    }
    _calls.add(null);
  }

  void simulateRemoteEnd({
    int code = 486,
    String? reason,
    List<String> sipReasons = const [],
  }) {
    if (_call == null) return;
    _call = null;
    if (!_disposed) {
      _callEnded.add(
        CallEndInfo(
          code: code,
          reason: reason,
          sipReasons: sipReasons,
          localHangup: false,
        ),
      );
      _audioRoute.add(AudioRoute.earpiece);
    }
    _calls.add(null);
  }

  @override
  Future<void> setMute(bool muted) async {
    final call = _call;
    if (call == null) return;
    _call = call.copyWith(muted: muted);
    _calls.add(_call);
  }

  @override
  Future<void> setHold(bool held) async {
    final call = _call;
    if (call == null) return;
    _call = call.copyWith(held: held);
    _calls.add(_call);
  }

  @override
  Future<bool> setRecording(bool enabled) async {
    final call = _call;
    if (call == null || !call.isActive) return false;
    _call = call.copyWith(
      recording: enabled,
      recordingStartedAt: enabled ? DateTime.now() : null,
      clearRecordingStartedAt: !enabled,
    );
    _calls.add(_call);
    return true;
  }

  @override
  Future<bool> playRecording(String path) async => true;

  @override
  Future<void> stopRecordingPlayback() async {}

  @override
  Future<bool> shareRecording(String path) async => true;

  @override
  Future<bool> deleteRecording(String path) async => true;

  @override
  Future<void> clearRecordings() async {}

  @override
  Future<List<AudioRouteDevice>> getAvailableAudioRoutes() async =>
      List.unmodifiable(_availableRoutes);

  void setAvailableAudioRoutes(List<AudioRouteDevice> routes) {
    _availableRoutes = List.unmodifiable(routes);
    if (!_disposed) {
      _availableAudioRoutes.add(_availableRoutes);
    }
  }

  @override
  Future<void> setAudioRoute(AudioRoute route, {int? deviceId}) async {
    _audioRoute.add(route);
    final call = _call;
    if (call == null) return;
    _call = call.copyWith(speakerOn: route == AudioRoute.speaker);
    _calls.add(_call);
  }

  @override
  Future<void> sendDtmf(String digit) async {
    // UI-only prototype: DTMF is accepted but not transmitted.
  }

  @override
  Future<String?> scanQrCode() async => null;

  @override
  Stream<String> get batchQrScans => _batchQrScans.stream;

  @override
  Stream<bool> get ringSilenced => _ringSilenced.stream;

  @override
  Stream<bool> get ringtonePreviewPlaying => _ringtonePreviewPlaying.stream;

  @override
  Stream<RecordingPlaybackState> get recordingPlayback => const Stream.empty();

  void emitBatchQrScan(String raw) {
    if (!_disposed && raw.trim().isNotEmpty) {
      _batchQrScans.add(raw.trim());
    }
  }

  @override
  Future<void> reportBatchScanStatus(
    String raw, {
    required bool ok,
    required String message,
  }) async {
    reportedBatchStatuses.add((raw: raw, ok: ok, message: message));
  }

  @override
  Future<List<String>> scanQrCodes() async => List.unmodifiable(queuedBatchQrCodes);

  @override
  Future<BackgroundReadiness?> getBackgroundReadiness() async => null;

  @override
  Future<BackgroundReadiness?> dismissBackgroundReadinessPrompt() async =>
      null;

  @override
  Future<void> openBackgroundSetting(String target) async {}

  @override
  Future<({PhoneSoundSettings settings, SoundEnvironment environment})>
      loadSoundSettings() async => (
            settings: soundSettings,
            environment: soundEnvironment,
          );

  @override
  Future<PhoneSoundSettings> saveSoundSettings(
    PhoneSoundSettings settings,
  ) async {
    soundSettings = settings;
    return settings;
  }

  @override
  Future<PickedSystemRingtone?> pickSystemRingtone() async =>
      fakeSystemPickerResult;

  @override
  Future<ImportedCustomRingtone?> pickCustomRingtone() async =>
      fakeCustomPickerResult;

  @override
  Future<void> deleteCustomRingtone() async {
    deleteCustomRingtoneCalls += 1;
  }

  @override
  Future<RingtonePreviewResult> startRingtonePreview({
    bool loop = false,
    bool withVibration = false,
  }) async {
    previewPlaying = true;
    lastPreviewWithVibration = withVibration;
    if (!_disposed) {
      _ringtonePreviewPlaying.add(true);
    }
    return RingtonePreviewResult(
      started: true,
      systemMuted: soundEnvironment.isSystemMuted,
    );
  }

  @override
  Future<void> updateRingtonePreviewVolume(int volume) async {
    lastPreviewVolume = volume;
  }

  @override
  Future<void> stopRingtonePreview() async {
    if (previewPlaying) {
      previewPlaying = false;
      if (!_disposed) {
        _ringtonePreviewPlaying.add(false);
      }
    }
  }

  @override
  Future<void> silenceIncomingRing() async {
    ringSilencedState = true;
    if (!_disposed) {
      _ringSilenced.add(true);
    }
  }

  @override
  Future<void> triggerDialKeyFeedback(String digit) async {
    recordedDialKeys.add(digit);
  }

  @override
  Future<void> triggerHaptic(String kind) async {
    recordedHaptics.add(kind);
  }

  @override
  Future<void> previewHapticStrength(HapticStrength strength) async {
    previewedStrengths.add(strength);
  }

  @override
  Future<void> previewVibrationPattern(VibrationPattern pattern) async {
    previewedPatterns.add(pattern);
  }

  void simulateIncoming({
    String peer = '10086',
    String? ownNumber,
    String? lineId,
    String? transferSource,
    String? transferReason,
    String? riskLevel,
    String? riskTag,
  }) {
    if (_call != null) return;
    final slot = _accounts.cast<CoreAccountState?>().firstWhere(
          (a) => a?.isDefault == true,
          orElse: () => _accounts.isNotEmpty ? _accounts.first : null,
        );
    final resolvedOwn = ownNumber ?? slot?.displayNumber ?? '';
    final lineLabel = slot == null
        ? '本地演示分机'
        : (slot.label.isNotEmpty ? slot.label : slot.displayNumber);

    _call = CoreCall(
      id: 'fake-${DateTime.now().microsecondsSinceEpoch}',
      peer: peer,
      direction: CallDirection.incoming,
      phase: CallPhase.incoming,
      lineLabel: lineLabel,
      startedAt: DateTime.now(),
      accountKey: slot?.accountKey ?? '',
      ownNumber: resolvedOwn,
      lineId: lineId,
      transferSource: transferSource,
      transferReason: transferReason,
      riskLevel: riskLevel,
      riskTag: riskTag,
    );
    _calls.add(_call);
  }

  void simulateConnected() {
    final call = _call;
    if (call == null || call.phase == CallPhase.active) return;
    _call = call.copyWith(phase: CallPhase.active, answeredAt: DateTime.now());
    _calls.add(_call);
  }

  void _normalizeDefault() {
    if (_accounts.isEmpty) {
      _defaultAccountKey = null;
      return;
    }
    if (_defaultAccountKey == null ||
        _accounts.every((a) => a.accountKey != _defaultAccountKey)) {
      _defaultAccountKey = _accounts.first.accountKey;
    }
    for (var i = 0; i < _accounts.length; i++) {
      final isDef = _accounts[i].accountKey == _defaultAccountKey;
      if (_accounts[i].isDefault != isDef) {
        _accounts[i] = _accounts[i].copyWith(isDefault: isDef);
      }
    }
  }

  void _emitAggregateRegistration() {
    if (_accounts.isEmpty) return;
    if (_accounts.any((a) => a.registration == CoreRegistration.registered)) {
      _emitRegistration(CoreRegistration.registered);
    } else if (_accounts.any((a) => a.registration == CoreRegistration.registering)) {
      _emitRegistration(CoreRegistration.registering);
    } else if (_accounts.any((a) => a.registration == CoreRegistration.failed)) {
      _emitRegistration(CoreRegistration.failed);
    } else {
      _emitRegistration(CoreRegistration.unregistered);
    }
  }

  void _emitAccounts() {
    if (!_disposed) _accountsController.add(List.unmodifiable(_accounts));
  }

  void _emitRegistration(CoreRegistration state) {
    if (!_disposed) _registration.add(state);
  }

  bool _hasSecret(SipAccountConfig cfg) =>
      (cfg.ha1?.trim().isNotEmpty == true) || (cfg.password?.isNotEmpty == true);

  @override
  Future<void> dispose() async {
    _disposed = true;
    await _registration.close();
    await _accountsController.close();
    await _calls.close();
    await _callEnded.close();
    await _audioRoute.close();
    await _availableAudioRoutes.close();
    await _batchQrScans.close();
    await _ringSilenced.close();
    await _ringtonePreviewPlaying.close();
  }
}
