import '../models/phone_models.dart';
import '../models/sound_settings.dart';

/// Matches Android native libpjsua2.so compile-time PJSUA_MAX_ACC = 8.
/// `device` multiplex mode shares 1 SIP transport across 512+ numbers.
const int maxLiveSipTransports = 8;

final RegExp _phoneSeparatorPattern = RegExp(r'[\s\-\(\)]+');
final RegExp _phoneDigitsPattern = RegExp(r'^\+?(\d{7,15})$');

/// Normalizes a phone number into a digit-only identity (without leading `+`)
/// so re-provisioning the same number on a new domain or device SIP account
/// updates the existing entry instead of creating duplicates.
///
/// Returns an empty string for non-number usernames or short extensions (< 7 digits).
String canonicalPhoneIdentity(String phoneNumber, [String username = '']) {
  final primary = phoneNumber.trim();
  final raw = primary.isNotEmpty ? primary : username.trim();
  if (raw.isEmpty) return '';
  final compact = raw.replaceAll(_phoneSeparatorPattern, '');
  final match = _phoneDigitsPattern.firstMatch(compact);
  return match == null ? '' : match.group(1)!;
}

enum CoreRegistration { unregistered, registering, registered, failed }

enum AudioRoute { earpiece, speaker, wired, bluetooth }

class AudioRouteDevice {
  const AudioRouteDevice({
    required this.route,
    required this.label,
    this.deviceId,
  });

  final AudioRoute route;
  final String label;
  final int? deviceId;

  static String defaultLabel(AudioRoute route) => switch (route) {
        AudioRoute.earpiece => '听筒',
        AudioRoute.speaker => '扬声器',
        AudioRoute.wired => '有线耳机',
        AudioRoute.bluetooth => '蓝牙耳机',
      };

  static AudioRouteDevice fromMap(Map<Object?, Object?> map) {
    final route = AudioRoute.values.firstWhere(
      (value) => value.name == map['route'],
      orElse: () => AudioRoute.earpiece,
    );
    final rawLabel = '${map['label'] ?? ''}'.trim();
    final rawId = map['device_id'];
    final deviceId = rawId is int ? rawId : int.tryParse('${rawId ?? ''}');
    return AudioRouteDevice(
      route: route,
      label: rawLabel.isNotEmpty ? rawLabel : defaultLabel(route),
      deviceId: deviceId,
    );
  }
}

class SipConfig {
  const SipConfig({
    required this.websocketUrl,
    required this.username,
    required this.password,
    required this.domain,
    this.registrarUri,
    this.nullAudio = false,
    this.iceServers = const [],
  });

  final String websocketUrl;
  final String username;
  final String password;
  final String domain;

  /// Native SIP registrar, e.g. `sip:REGISTRAR_HOST:PORT;transport=tls`.
  final String? registrarUri;

  /// Emulator-only debug switch: use PJSIP's null audio device.
  final bool nullAudio;
  final List<String> iceServers;
}

class SipAccountConfig {
  const SipAccountConfig({
    required this.username,
    this.authUsername = '',
    this.phoneNumber = '',
    required this.domain,
    this.realm = '',
    required this.registrarUri,
    this.transport = 'tls',
    this.srtp = 'mandatory',
    this.ha1,
    this.password,
    this.registrationExpiresSec = 300,
    this.label = '',
    this.group = defaultAccountGroup,
    this.enabled = true,
    this.allowSelfSignedTls = false,
    this.nullAudio = false,
    this.multiplex = false,
    this.syncOrigin,
    this.syncToken,
    this.syncKey,
  });

  final String? syncOrigin;
  final String? syncToken;
  final String? syncKey;
  final String username;
  final String authUsername;
  final String phoneNumber;
  final String domain;
  final String realm;
  final String registrarUri;
  final String transport;
  final String srtp;
  final String? ha1;
  final String? password;
  final int registrationExpiresSec;
  final String label;
  final String group;
  final bool enabled;
  final bool allowSelfSignedTls;
  final bool nullAudio;
  final bool multiplex;

  String get phoneIdentity => canonicalPhoneIdentity(phoneNumber, username);

  String get accountKey {
    final user = username.trim();
    final dom = domain.trim();
    final phone = phoneNumber.trim();
    if (multiplex && phone.isNotEmpty) {
      return '$user@$dom#$phone';
    }
    return '$user@$dom';
  }

  Map<String, Object?> toMap() => {
        'account_key': accountKey,
        'username': username.trim(),
        'auth_username': authUsername.trim(),
        'phone_number': phoneNumber.trim(),
        'domain': domain.trim(),
        'realm': realm.trim(),
        'registrar_uri': registrarUri.trim(),
        'transport': transport.trim().toLowerCase(),
        'srtp': srtp.trim().toLowerCase(),
        if (ha1 != null && ha1!.trim().isNotEmpty) 'ha1': ha1!.trim().toLowerCase(),
        if (password != null && password!.isNotEmpty) 'password': password,
        'registration_expires_sec': registrationExpiresSec,
        'label': label.trim(),
        'group': normalizeAccountGroup(group),
        'enabled': enabled,
        'allow_self_signed_tls': allowSelfSignedTls,
        'null_audio': nullAudio,
        'multiplex': multiplex,
        'sync_origin': ?syncOrigin,
        'sync_token': ?syncToken,
        'sync_key': ?syncKey,
      };
}

class CoreAccountState {
  const CoreAccountState({
    required this.accountKey,
    required this.username,
    this.authUsername = '',
    this.phoneNumber = '',
    required this.domain,
    this.realm = '',
    required this.registrarUri,
    this.transport = 'tls',
    this.srtp = 'mandatory',
    this.label = '',
    this.group = defaultAccountGroup,
    this.enabled = true,
    this.isDefault = false,
    this.hasCredential = false,
    this.multiplex = false,
    this.access,
    this.registration = CoreRegistration.unregistered,
    this.reason,
  });

  final String accountKey;
  final String username;
  final String authUsername;
  final String phoneNumber;
  final String domain;
  final String realm;
  final String registrarUri;
  final String transport;
  final String srtp;
  final String label;
  final String group;
  final bool enabled;
  final bool isDefault;
  final bool hasCredential;
  final bool multiplex;
  final String? access;
  final CoreRegistration registration;
  final String? reason;

  String get phoneIdentity => canonicalPhoneIdentity(phoneNumber, username);

  String get displayNumber =>
      phoneNumber.trim().isNotEmpty ? phoneNumber.trim() : username;

  /// True when an enabled account is in a registration-failed state or carries
  /// a blocking error (such as missing credentials) while unregistered.
  bool get isInvalidOrFailed =>
      enabled &&
      (registration == CoreRegistration.failed ||
          (registration == CoreRegistration.unregistered &&
              (!hasCredential || (reason != null && reason!.trim().isNotEmpty))));

  String get sipTransportKey => multiplex
      ? 'mux|$username|$authUsername|$domain|$realm|$registrarUri|$transport|$srtp'
      : accountKey;

  PhoneLine toPhoneLine() {
    final status = !enabled
        ? LineStatus.offline
        : access == 'LINE_BUSY'
        ? LineStatus.busy
        : access != null && access != 'READY'
            ? LineStatus.offline
            : switch (registration) {
      CoreRegistration.registered => LineStatus.ready,
      CoreRegistration.registering => LineStatus.connecting,
      CoreRegistration.unregistered || CoreRegistration.failed => LineStatus.offline,
    };
    final shownNumber = displayNumber;
    return PhoneLine(
      id: accountKey,
      label: label.trim().isNotEmpty ? label.trim() : shownNumber,
      number: shownNumber,
      status: status,
      group: normalizeAccountGroup(group),
      domain: domain,
      enabled: enabled,
      reason: reason,
      access: access,
    );
  }

  CoreAccountState copyWith({
    String? accountKey,
    String? username,
    String? authUsername,
    String? phoneNumber,
    String? domain,
    String? realm,
    String? registrarUri,
    String? transport,
    String? srtp,
    String? label,
    String? group,
    bool? enabled,
    bool? isDefault,
    bool? hasCredential,
    bool? multiplex,
    String? access,
    CoreRegistration? registration,
    String? reason,
    bool clearReason = false,
  }) {
    return CoreAccountState(
      accountKey: accountKey ?? this.accountKey,
      username: username ?? this.username,
      authUsername: authUsername ?? this.authUsername,
      phoneNumber: phoneNumber ?? this.phoneNumber,
      domain: domain ?? this.domain,
      realm: realm ?? this.realm,
      registrarUri: registrarUri ?? this.registrarUri,
      transport: transport ?? this.transport,
      srtp: srtp ?? this.srtp,
      label: label ?? this.label,
      group: group ?? this.group,
      enabled: enabled ?? this.enabled,
      isDefault: isDefault ?? this.isDefault,
      hasCredential: hasCredential ?? this.hasCredential,
      multiplex: multiplex ?? this.multiplex,
      access: access ?? this.access,
      registration: registration ?? this.registration,
      reason: clearReason ? null : (reason ?? this.reason),
    );
  }

  factory CoreAccountState.fromMap(Map<Object?, Object?> map) {
    final reg = CoreRegistration.values.firstWhere(
      (value) => value.name == map['registration'],
      orElse: () => CoreRegistration.unregistered,
    );
    final username = '${map['username'] ?? ''}'.trim();
    final domain = '${map['domain'] ?? ''}'.trim();
    final rawKey = '${map['account_key'] ?? ''}'.trim();
    final rawReason = '${map['reason'] ?? ''}'.trim();
    return CoreAccountState(
      accountKey: rawKey.isNotEmpty ? rawKey : '$username@$domain',
      username: username,
      authUsername: '${map['auth_username'] ?? ''}'.trim(),
      phoneNumber: '${map['phone_number'] ?? ''}'.trim(),
      domain: domain,
      realm: '${map['realm'] ?? ''}'.trim(),
      registrarUri: '${map['registrar_uri'] ?? ''}'.trim(),
      transport: '${map['transport'] ?? 'tls'}'.trim().toLowerCase(),
      srtp: '${map['srtp'] ?? 'mandatory'}'.trim().toLowerCase(),
      label: '${map['label'] ?? ''}'.trim(),
      group: normalizeAccountGroup(map['group']?.toString()),
      enabled: map['enabled'] != false,
      isDefault: map['is_default'] == true,
      hasCredential: map['has_credential'] == true,
      multiplex: map['multiplex'] == true,
      access: map['access'] as String?,
      registration: reg,
      reason: rawReason.isEmpty ? null : rawReason,
    );
  }
}

class CoreCall {
  const CoreCall({
    required this.id,
    required this.peer,
    required this.direction,
    required this.phase,
    required this.lineLabel,
    required this.startedAt,
    this.answeredAt,
    this.muted = false,
    this.speakerOn = false,
    this.accountKey = '',
    this.ownNumber = '',
    this.held = false,
    this.recording = false,
    this.recordingStartedAt,
    this.lineId,
    this.transferSource,
    this.transferReason,
    this.riskLevel,
    this.riskTag,
    this.gatewayCallId,
  });

  final String id;
  final String peer;
  final CallDirection direction;
  final CallPhase phase;
  final String lineLabel;
  final DateTime startedAt;
  final DateTime? answeredAt;
  final bool muted;
  final bool speakerOn;
  final String accountKey;
  final String ownNumber;
  final bool held;
  final bool recording;
  final DateTime? recordingStartedAt;
  final String? lineId;
  final String? transferSource;
  final String? transferReason;
  final String? riskLevel;
  final String? riskTag;
  final String? gatewayCallId;

  bool get isIncoming => direction == CallDirection.incoming;
  bool get isActive => phase == CallPhase.active;

  CoreCall copyWith({
    String? id,
    String? peer,
    CallDirection? direction,
    CallPhase? phase,
    String? lineLabel,
    DateTime? startedAt,
    DateTime? answeredAt,
    bool? muted,
    bool? speakerOn,
    String? accountKey,
    String? ownNumber,
    bool? held,
    bool? recording,
    DateTime? recordingStartedAt,
    bool clearRecordingStartedAt = false,
    String? lineId,
    String? transferSource,
    String? transferReason,
    String? riskLevel,
    String? riskTag,
    String? gatewayCallId,
  }) {
    return CoreCall(
      id: id ?? this.id,
      peer: peer ?? this.peer,
      direction: direction ?? this.direction,
      phase: phase ?? this.phase,
      lineLabel: lineLabel ?? this.lineLabel,
      startedAt: startedAt ?? this.startedAt,
      answeredAt: answeredAt ?? this.answeredAt,
      muted: muted ?? this.muted,
      speakerOn: speakerOn ?? this.speakerOn,
      accountKey: accountKey ?? this.accountKey,
      ownNumber: ownNumber ?? this.ownNumber,
      held: held ?? this.held,
      recording: recording ?? this.recording,
      recordingStartedAt: clearRecordingStartedAt
          ? null
          : (recordingStartedAt ?? this.recordingStartedAt),
      lineId: lineId ?? this.lineId,
      transferSource: transferSource ?? this.transferSource,
      transferReason: transferReason ?? this.transferReason,
      riskLevel: riskLevel ?? this.riskLevel,
      riskTag: riskTag ?? this.riskTag,
      gatewayCallId: gatewayCallId ?? this.gatewayCallId,
    );
  }

  Map<String, Object?> toMap() => {
        'id': id,
        'peer': peer,
        'direction': direction.name,
        'phase': phase.name,
        'line_label': lineLabel,
        'started_at': startedAt.toIso8601String(),
        'answered_at': answeredAt?.toIso8601String(),
        'muted': muted,
        'speaker_on': speakerOn,
        'account_key': accountKey,
        'own_number': ownNumber,
        'held': held,
        'recording': recording,
        if (recordingStartedAt != null)
          'recording_started_at': recordingStartedAt!.toIso8601String(),
        if (lineId != null && lineId!.isNotEmpty) 'line_id': lineId,
        if (transferSource != null && transferSource!.isNotEmpty)
          'transfer_source': transferSource,
        if (transferReason != null && transferReason!.isNotEmpty)
          'transfer_reason': transferReason,
        if (riskLevel != null && riskLevel!.isNotEmpty) 'risk_level': riskLevel,
        if (riskTag != null && riskTag!.isNotEmpty) 'risk_tag': riskTag,
        if (gatewayCallId != null && gatewayCallId!.isNotEmpty)
          'gateway_call_id': gatewayCallId,
      };

  static CoreCall fromMap(Map<Object?, Object?> map) {
    final direction = CallDirection.values.firstWhere(
      (value) => value.name == map['direction'],
      orElse: () => CallDirection.outgoing,
    );
    final phase = CallPhase.values.firstWhere(
      (value) => value.name == map['phase'],
      orElse: () => CallPhase.dialing,
    );
    final startedAt =
        DateTime.tryParse('${map['started_at'] ?? ''}')?.toLocal() ?? DateTime.now();
    final answeredAt =
        DateTime.tryParse('${map['answered_at'] ?? ''}')?.toLocal();
    return CoreCall(
      id: '${map['id'] ?? ''}',
      peer: '${map['peer'] ?? ''}',
      direction: direction,
      phase: phase,
      lineLabel: '${map['line_label'] ?? ''}',
      startedAt: startedAt,
      answeredAt: answeredAt,
      muted: map['muted'] == true,
      speakerOn: map['speaker_on'] == true,
      accountKey: '${map['account_key'] ?? ''}',
      ownNumber: '${map['own_number'] ?? ''}',
      held: map['held'] == true,
      recording: map['recording'] == true,
      recordingStartedAt:
          DateTime.tryParse('${map['recording_started_at'] ?? ''}')?.toLocal(),
      lineId: _optString(map['line_id']),
      transferSource: _optString(map['transfer_source']),
      transferReason: _optString(map['transfer_reason']),
      riskLevel: _optString(map['risk_level']),
      riskTag: _optString(map['risk_tag']),
      gatewayCallId: _optString(map['gateway_call_id']),
    );
  }

  static String? _optString(Object? value) {
    final text = value?.toString().trim() ?? '';
    return text.isEmpty ? null : text;
  }
}

class CallEndInfo {
  const CallEndInfo({
    this.failureCode,
    this.nativeStatus,
    this.code,
    this.reason,
    this.sipReasons = const [],
    this.localHangup = false,
    this.recordingPath,
    this.recordingDurationMs,
  });

  final String? failureCode;
  final int? nativeStatus;
  final int? code;
  final String? reason;
  final List<String> sipReasons;
  final bool localHangup;
  final String? recordingPath;
  final int? recordingDurationMs;
}

class RecordingPlaybackState {
  const RecordingPlaybackState({
    this.path,
    this.playing = false,
    this.positionMs = 0,
    this.durationMs = 0,
  });

  final String? path;
  final bool playing;
  final int positionMs;
  final int durationMs;
}

class BackgroundReadiness {
  const BackgroundReadiness({
    required this.supported,
    required this.notificationsEnabled,
    required this.fullScreenIntentAllowed,
    required this.ignoringBatteryOptimizations,
    required this.incomingChannelReady,
    this.microphoneGranted = true,
    this.microphoneMuted = false,
    this.promptSuppressed = false,
    this.manufacturer = '',
  });

  final bool supported;
  final bool notificationsEnabled;
  final bool fullScreenIntentAllowed;
  final bool ignoringBatteryOptimizations;
  final bool incomingChannelReady;
  final bool microphoneGranted;
  final bool microphoneMuted;
  final bool promptSuppressed;
  final String manufacturer;

  bool get microphoneReady =>
      !supported || (microphoneGranted && !microphoneMuted);

  bool get allReady =>
      !supported ||
      (notificationsEnabled &&
          fullScreenIntentAllowed &&
          ignoringBatteryOptimizations &&
          incomingChannelReady &&
          microphoneGranted &&
          !microphoneMuted);

  bool get hasCriticalMissing =>
      supported && (!microphoneReady || !notificationsEnabled);

  bool get shouldAutoPrompt =>
      supported && !allReady && (hasCriticalMissing || !promptSuppressed);

  bool get needsOemPermissionHint {
    final m = manufacturer.trim().toLowerCase();
    return const {
      'xiaomi',
      'redmi',
      'poco',
      'oppo',
      'realme',
      'oneplus',
      'vivo',
      'iqoo',
      'huawei',
      'honor',
    }.contains(m);
  }

  static BackgroundReadiness fromMap(Map<Object?, Object?> map) =>
      BackgroundReadiness(
        supported: map['supported'] == true,
        notificationsEnabled: map['notifications_enabled'] != false,
        fullScreenIntentAllowed: map['full_screen_intent_allowed'] != false,
        ignoringBatteryOptimizations:
            map['ignoring_battery_optimizations'] != false,
        incomingChannelReady: map['incoming_channel_ready'] != false,
        microphoneGranted: map['microphone_granted'] != false,
        microphoneMuted: map['microphone_muted'] == true,
        promptSuppressed: map['prompt_suppressed'] == true,
        manufacturer: '${map['manufacturer'] ?? ''}'.trim().toLowerCase(),
      );
}

/// The native side owns SIP, media and call state. Flutter only consumes this
/// interface so the PJSIP/WebRTC implementation can be replaced later without
/// touching the UI.
abstract class PhoneCore {
  Stream<CoreRegistration> get registration;
  Stream<List<CoreAccountState>> get accounts;
  Stream<CoreCall?> get calls;
  Stream<CallEndInfo> get callEnded;
  Stream<AudioRoute> get audioRoute;
  Stream<List<AudioRouteDevice>> get availableAudioRoutes =>
      const Stream.empty();
  Stream<String> get batchQrScans => const Stream.empty();
  Stream<bool> get ringSilenced => const Stream.empty();
  Stream<bool> get ringtonePreviewPlaying => const Stream.empty();
  Stream<RecordingPlaybackState> get recordingPlayback => const Stream.empty();

  Future<void> initialize(SipConfig config);
  Future<void> register();
  Future<void> unregister();

  Future<List<CoreAccountState>> loadAccounts();
  Future<List<CoreAccountState>> upsertAccounts(
    List<SipAccountConfig> configs, {
    bool registerNow = true,
  });
  Future<void> updateAccountMeta(
    String accountKey, {
    String? label,
    String? group,
  });
  Future<void> setAccountEnabled(String accountKey, bool enabled);
  Future<void> removeAccount(String accountKey);
  Future<List<CoreAccountState>> removeAccounts(List<String> accountKeys) async {
    for (final key in accountKeys) {
      await removeAccount(key);
    }
    return loadAccounts();
  }
  Future<void> selectDefaultAccount(String accountKey);

  Future<void> dial(String number, {String? accountKey, String? attemptId});
  Future<void> answer(String callId);
  Future<void> hangup(String callId);
  Future<void> setMute(bool muted);
  Future<void> setHold(bool held);
  Future<bool> setRecording(bool enabled) async => false;
  Future<bool> playRecording(String path) async => false;
  Future<void> stopRecordingPlayback() async {}
  Future<bool> shareRecording(String path) async => false;
  Future<bool> deleteRecording(String path) async => false;
  Future<void> clearRecordings() async {}
  Future<void> setAudioRoute(AudioRoute route, {int? deviceId});
  Future<List<AudioRouteDevice>> getAvailableAudioRoutes() async => const [
        AudioRouteDevice(route: AudioRoute.earpiece, label: '听筒'),
        AudioRouteDevice(route: AudioRoute.speaker, label: '扬声器'),
      ];
  Future<void> sendDtmf(String digit);
  Future<String?> scanQrCode();
  Future<List<String>> scanQrCodes();
  Future<void> reportBatchScanStatus(
    String raw, {
    required bool ok,
    required String message,
  }) async {}
  Future<BackgroundReadiness?> getBackgroundReadiness() async => null;
  Future<BackgroundReadiness?> dismissBackgroundReadinessPrompt() async => null;
  Future<void> openBackgroundSetting(String target) async {}

  Future<({PhoneSoundSettings settings, SoundEnvironment environment})>
      loadSoundSettings() async => (
            settings: const PhoneSoundSettings(),
            environment: const SoundEnvironment(),
          );
  Future<PhoneSoundSettings> saveSoundSettings(
    PhoneSoundSettings settings,
  ) async =>
      settings;
  Future<PickedSystemRingtone?> pickSystemRingtone() async => null;
  Future<ImportedCustomRingtone?> pickCustomRingtone() async => null;
  Future<void> deleteCustomRingtone() async {}
  Future<RingtonePreviewResult> startRingtonePreview({
    bool loop = false,
    bool withVibration = false,
  }) async =>
      const RingtonePreviewResult(started: false, systemMuted: false);
  Future<void> updateRingtonePreviewVolume(int volume) async {}
  Future<void> stopRingtonePreview() async {}
  Future<void> silenceIncomingRing() async {}
  Future<void> triggerDialKeyFeedback(String digit) async {}
  Future<void> triggerHaptic(String kind) async {}
  Future<void> previewHapticStrength(HapticStrength strength) async {}
  Future<void> previewVibrationPattern(VibrationPattern pattern) async {}

  Future<void> dispose();
}
