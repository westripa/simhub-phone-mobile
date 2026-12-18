import 'dart:async';

import 'package:flutter/services.dart';

import '../models/sound_settings.dart';
import 'phone_core.dart';

class PhoneCoreException implements Exception {
  const PhoneCoreException(this.code, this.message, {this.nativeStatus});

  final int? nativeStatus;

  final String code;
  final String message;

  @override
  String toString() => message;
}

/// Bridge to the Android/iOS native SIP core.
///
/// Channel contract:
/// - MethodChannel `simhub.phone/core`: loadAccounts, upsertAccounts,
///   updateAccountMeta, setAccountEnabled, removeAccount, removeAccounts,
///   selectDefaultAccount, dial, answer, hangup, setMute, setHold,
///   setAudioRoute, sendDtmf, scanQrCode, scanQrCodes, reportBatchScanStatus.
/// - EventChannel `simhub.phone/events`: accounts, registration, call,
///   audioRoute, qr_scan_item.
class NativePhoneCore implements PhoneCore {
  NativePhoneCore({
    MethodChannel? methodChannel,
    EventChannel? eventChannel,
  })  : _method = methodChannel ?? const MethodChannel('simhub.phone/core'),
        _events = eventChannel ?? const EventChannel('simhub.phone/events');

  final MethodChannel _method;
  final EventChannel _events;
  final _registration = StreamController<CoreRegistration>.broadcast();
  final _accounts = StreamController<List<CoreAccountState>>.broadcast();
  final _calls = StreamController<CoreCall?>.broadcast();
  final _callEnded = StreamController<CallEndInfo>.broadcast();
  final _audioRoute = StreamController<AudioRoute>.broadcast();
  final _availableAudioRoutes =
      StreamController<List<AudioRouteDevice>>.broadcast();
  final _batchQrScans = StreamController<String>.broadcast();
  final _ringSilenced = StreamController<bool>.broadcast();
  final _ringtonePreviewPlaying = StreamController<bool>.broadcast();
  final _recordingPlayback =
      StreamController<RecordingPlaybackState>.broadcast();
  StreamSubscription<dynamic>? _eventsSub;

  @override
  Stream<CoreRegistration> get registration => _registration.stream;

  @override
  Stream<List<CoreAccountState>> get accounts => _accounts.stream;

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
  Stream<String> get batchQrScans => _batchQrScans.stream;

  @override
  Stream<bool> get ringSilenced => _ringSilenced.stream;

  @override
  Stream<bool> get ringtonePreviewPlaying => _ringtonePreviewPlaying.stream;

  @override
  Stream<RecordingPlaybackState> get recordingPlayback =>
      _recordingPlayback.stream;

  void _ensureListening() {
    _eventsSub ??= _events.receiveBroadcastStream().listen(
          _handleEvent,
          onError: (Object error) {
            _registration.addError(error);
          },
        );
  }

  @override
  Future<void> initialize(SipConfig config) async {
    _ensureListening();
    await _invoke<void>('initialize', {
      'websocket_url': config.websocketUrl,
      'username': config.username,
      'password': config.password,
      'domain': config.domain,
      'registrar_uri': config.registrarUri,
      'null_audio': config.nullAudio,
      'ice_servers': config.iceServers,
    });
  }

  @override
  Future<void> register() => _invoke<void>('register');

  @override
  Future<void> unregister() => _invoke<void>('unregister');

  @override
  Future<List<CoreAccountState>> loadAccounts() async {
    _ensureListening();
    final raw = await _invoke<List<Object?>>('loadAccounts');
    return _decodeAndEmitAccounts(raw);
  }

  @override
  Future<List<CoreAccountState>> upsertAccounts(
    List<SipAccountConfig> configs, {
    bool registerNow = true,
  }) async {
    _ensureListening();
    final raw = await _invoke<List<Object?>>('upsertAccounts', {
      'accounts': [for (final cfg in configs) cfg.toMap()],
      'register_now': registerNow,
    });
    return _decodeAndEmitAccounts(raw);
  }

  List<CoreAccountState> _decodeAndEmitAccounts(List<Object?>? raw) {
    if (raw == null) return const [];
    final list = <CoreAccountState>[];
    for (final item in raw) {
      if (item is Map) list.add(CoreAccountState.fromMap(item));
    }
    _accounts.add(list);
    return list;
  }

  @override
  Future<void> updateAccountMeta(
    String accountKey, {
    String? label,
    String? group,
  }) =>
      _invoke<void>('updateAccountMeta', {
        'account_key': accountKey,
        'label': ?label,
        'group': ?group,
      });

  @override
  Future<void> setAccountEnabled(String accountKey, bool enabled) =>
      _invoke<void>('setAccountEnabled', {
        'account_key': accountKey,
        'enabled': enabled,
      });

  @override
  Future<void> removeAccount(String accountKey) =>
      _invoke<void>('removeAccount', {'account_key': accountKey});

  @override
  Future<List<CoreAccountState>> removeAccounts(List<String> accountKeys) async {
    _ensureListening();
    final raw = await _invoke<List<Object?>>('removeAccounts', {
      'account_keys': accountKeys,
    });
    return _decodeAndEmitAccounts(raw);
  }

  @override
  Future<void> selectDefaultAccount(String accountKey) =>
      _invoke<void>('selectDefaultAccount', {'account_key': accountKey});

  @override
  Future<void> dial(String number, {String? accountKey, String? attemptId}) =>
      _invoke<void>('dial', {
        'attempt_id': ?attemptId,
        'number': number,
        if (accountKey != null && accountKey.isNotEmpty) 'account_key': accountKey,
      });

  @override
  Future<void> answer(String callId) =>
      _invoke<void>('answer', {'call_id': callId});

  @override
  Future<void> hangup(String callId) =>
      _invoke<void>('hangup', {'call_id': callId});

  @override
  Future<void> setMute(bool muted) =>
      _invoke<void>('setMute', {'muted': muted});

  @override
  Future<void> setHold(bool held) => _invoke<void>('setHold', {'held': held});

  @override
  Future<bool> setRecording(bool enabled) async =>
      (await _invoke<bool>('setRecording', {'enabled': enabled})) == true;

  @override
  Future<bool> playRecording(String path) async {
    _ensureListening();
    return (await _invoke<bool>('playRecording', {'path': path})) == true;
  }

  @override
  Future<void> stopRecordingPlayback() => _invokeQuiet('stopRecordingPlayback');

  @override
  Future<bool> shareRecording(String path) async =>
      (await _invoke<bool>('shareRecording', {'path': path})) == true;

  @override
  Future<bool> deleteRecording(String path) async =>
      (await _invoke<bool>('deleteRecording', {'path': path})) == true;

  @override
  Future<void> clearRecordings() => _invokeQuiet('clearRecordings');

  @override
  Future<void> setAudioRoute(AudioRoute route, {int? deviceId}) =>
      _invoke<void>('setAudioRoute', {
        'route': route.name,
        'device_id': ?deviceId,
      });

  @override
  Future<List<AudioRouteDevice>> getAvailableAudioRoutes() async {
    _ensureListening();
    final raw = await _invoke<List<Object?>>('getAudioRoutes');
    final parsed = _parseAudioRoutes(raw);
    _availableAudioRoutes.add(parsed);
    return parsed;
  }

  List<AudioRouteDevice> _parseAudioRoutes(List<Object?>? raw) {
    if (raw == null || raw.isEmpty) {
      return const [
        AudioRouteDevice(route: AudioRoute.earpiece, label: '听筒'),
        AudioRouteDevice(route: AudioRoute.speaker, label: '扬声器'),
      ];
    }
    return [
      for (final item in raw)
        if (item is Map) AudioRouteDevice.fromMap(item),
    ];
  }

  @override
  Future<void> sendDtmf(String digit) =>
      _invoke<void>('sendDtmf', {'digit': digit});

  @override
  Future<String?> scanQrCode() => _invoke<String>('scanQrCode');

  @override
  Future<List<String>> scanQrCodes() async {
    _ensureListening();
    final raw = await _invoke<List<Object?>>('scanQrCodes');
    if (raw == null) return const [];
    return [
      for (final item in raw)
        if ('${item ?? ''}'.trim().isNotEmpty) '${item ?? ''}'.trim(),
    ];
  }

  @override
  Future<void> reportBatchScanStatus(
    String raw, {
    required bool ok,
    required String message,
  }) {
    return _invoke<void>('reportBatchScanStatus', {
      'value': raw,
      'ok': ok,
      'message': message,
    });
  }

  @override
  Future<BackgroundReadiness?> getBackgroundReadiness() async {
    final raw = await _invoke<Map<Object?, Object?>>('getBackgroundReadiness');
    if (raw == null) return null;
    return BackgroundReadiness.fromMap(raw);
  }

  @override
  Future<BackgroundReadiness?> dismissBackgroundReadinessPrompt() async {
    final raw = await _invoke<Map<Object?, Object?>>(
      'dismissBackgroundReadinessPrompt',
    );
    if (raw == null) return null;
    return BackgroundReadiness.fromMap(raw);
  }

  @override
  Future<void> openBackgroundSetting(String target) =>
      _invoke<void>('openBackgroundSetting', {'target': target});

  @override
  Future<({PhoneSoundSettings settings, SoundEnvironment environment})>
      loadSoundSettings() async {
    _ensureListening();
    final raw = await _invoke<Map<Object?, Object?>>('loadSoundSettings');
    if (raw == null) {
      return (
        settings: const PhoneSoundSettings(),
        environment: const SoundEnvironment(),
      );
    }
    final rawSettings = raw['settings'];
    final rawEnv = raw['environment'];
    return (
      settings: rawSettings is Map
          ? PhoneSoundSettings.fromMap(rawSettings)
          : const PhoneSoundSettings(),
      environment: rawEnv is Map
          ? SoundEnvironment.fromMap(rawEnv)
          : const SoundEnvironment(),
    );
  }

  @override
  Future<PhoneSoundSettings> saveSoundSettings(
    PhoneSoundSettings settings,
  ) async {
    final raw = await _invoke<Map<Object?, Object?>>(
      'saveSoundSettings',
      settings.toMap(),
    );
    if (raw == null) return settings;
    return PhoneSoundSettings.fromMap(raw);
  }

  @override
  Future<PickedSystemRingtone?> pickSystemRingtone() async {
    final raw = await _invoke<Map<Object?, Object?>>('pickSystemRingtone');
    if (raw == null) return null;
    return PickedSystemRingtone.fromMap(raw);
  }

  @override
  Future<ImportedCustomRingtone?> pickCustomRingtone() async {
    final raw = await _invoke<Map<Object?, Object?>>('pickCustomRingtone');
    if (raw == null) return null;
    return ImportedCustomRingtone.fromMap(raw);
  }

  @override
  Future<void> deleteCustomRingtone() => _invoke<void>('deleteCustomRingtone');

  @override
  Future<RingtonePreviewResult> startRingtonePreview({
    bool loop = false,
    bool withVibration = false,
  }) async {
    _ensureListening();
    final raw = await _invoke<Map<Object?, Object?>>('startRingtonePreview', {
      'loop': loop,
      'with_vibration': withVibration,
    });
    if (raw == null) {
      return const RingtonePreviewResult(started: false, systemMuted: false);
    }
    return RingtonePreviewResult.fromMap(raw);
  }

  @override
  Future<void> updateRingtonePreviewVolume(int volume) =>
      _invoke<void>('updateRingtonePreviewVolume', {'volume': volume});

  @override
  Future<void> stopRingtonePreview() => _invoke<void>('stopRingtonePreview');

  @override
  Future<void> silenceIncomingRing() => _invoke<void>('silenceIncomingRing');

  @override
  Future<void> triggerDialKeyFeedback(String digit) =>
      _invokeQuiet('dialKeyFeedback', {'digit': digit});

  @override
  Future<void> triggerHaptic(String kind) =>
      _invokeQuiet('hapticFeedback', {'kind': kind});

  @override
  Future<void> previewHapticStrength(HapticStrength strength) =>
      _invokeQuiet('previewHapticStrength', {'strength': strength.wireName});

  @override
  Future<void> previewVibrationPattern(VibrationPattern pattern) =>
      _invokeQuiet('previewVibrationPattern', {'pattern': pattern.wireName});

  Future<void> reportDialFailure(
    String key, String attempt, String? reason, int? status, int elapsed,
  ) => _invokeQuiet('reportDialFailure', {
    'account_key': key,
    'attempt': attempt,
    'reason': ?reason,
    'status': ?status,
    'elapsed': elapsed,
  });

  Future<void> _invokeQuiet(
    String method, [
    Map<String, Object?>? arguments,
  ]) async {
    try {
      await _method.invokeMethod<void>(method, arguments);
    } on MissingPluginException {
      // Ignore on unsupported platforms / headless runs.
    } on PlatformException {
      // Feedback helpers must never disrupt call/dialer flow.
    }
  }

  Future<T?> _invoke<T>(String method, [Map<String, Object?>? arguments]) async {
    try {
      return await _method.invokeMethod<T>(method, arguments);
    } on PlatformException catch (error) {
      throw PhoneCoreException(
        error.code,
        error.message ?? 'native core error',
        nativeStatus: error.details is int ? error.details as int : null,
      );
    } on MissingPluginException {
      throw const PhoneCoreException(
        'NOT_IMPLEMENTED',
        'native phone core is not available',
      );
    }
  }

  void _handleEvent(dynamic event) {
    if (event is! Map) return;
    switch (event['type']) {
      case 'accounts':
        final raw = event['accounts'];
        if (raw is List) {
          final parsed = <CoreAccountState>[];
          for (final item in raw) {
            if (item is Map) parsed.add(CoreAccountState.fromMap(item));
          }
          _accounts.add(parsed);
        }
      case 'registration':
        final state = CoreRegistration.values.firstWhere(
          (value) => value.name == event['state'],
          orElse: () => CoreRegistration.failed,
        );
        _registration.add(state);
      case 'call':
        final value = event['call'];
        if (value is Map) {
          _calls.add(CoreCall.fromMap(value));
        } else {
          final rawCode = event['code'];
          final code = rawCode is int ? rawCode : int.tryParse('${rawCode ?? ''}');
          final rawReasons = event['sip_reasons'];
          final sipReasons = rawReasons is List
              ? [for (final item in rawReasons) '$item']
              : const <String>[];
          final rawRecDur = event['recording_duration_ms'];
          final recDurMs =
              rawRecDur is num ? rawRecDur.toInt() : null;
          final rawRecPath = event['recording_path']?.toString().trim();
          _callEnded.add(
            CallEndInfo(
              code: code,
              reason: event['reason']?.toString(),
              sipReasons: sipReasons,
              localHangup: event['local_hangup'] == true,
              recordingPath:
                  (rawRecPath != null && rawRecPath.isNotEmpty) ? rawRecPath : null,
              recordingDurationMs: recDurMs,
            ),
          );
          _calls.add(null);
        }
      case 'audioRoute':
        final route = AudioRoute.values.firstWhere(
          (value) => value.name == event['route'],
          orElse: () => AudioRoute.earpiece,
        );
        _audioRoute.add(route);
      case 'audioRoutes':
        final raw = event['routes'];
        if (raw is List) {
          _availableAudioRoutes.add(_parseAudioRoutes(raw));
        }
      case 'qr_scan_item':
        final value = event['value']?.toString().trim() ?? '';
        if (value.isNotEmpty) _batchQrScans.add(value);
      case 'ringSilenced':
        _ringSilenced.add(event['silenced'] == true);
      case 'ringtonePreview':
        _ringtonePreviewPlaying.add(event['playing'] == true);
      case 'recordingPlayback':
        final rawPath = event['path']?.toString().trim();
        final pos = event['position_ms'] is num
            ? (event['position_ms'] as num).toInt()
            : 0;
        final dur = event['duration_ms'] is num
            ? (event['duration_ms'] as num).toInt()
            : 0;
        _recordingPlayback.add(
          RecordingPlaybackState(
            path: (rawPath != null && rawPath.isNotEmpty) ? rawPath : null,
            playing: event['playing'] == true,
            positionMs: pos,
            durationMs: dur,
          ),
        );
    }
  }

  @override
  Future<void> dispose() async {
    await _eventsSub?.cancel();
    await _registration.close();
    await _accounts.close();
    await _calls.close();
    await _callEnded.close();
    await _audioRoute.close();
    await _availableAudioRoutes.close();
    await _batchQrScans.close();
    await _ringSilenced.close();
    await _ringtonePreviewPlaying.close();
    await _recordingPlayback.close();
  }
}
