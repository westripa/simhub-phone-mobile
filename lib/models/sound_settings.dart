enum RingtoneMode {
  systemDefault('system_default', '跟随系统默认'),
  systemUri('system_uri', '系统铃声库'),
  customFile('custom_file', '本地自定义音频'),
  builtinSoft('builtin_soft', '轻柔和弦（内置）'),
  builtinClassic('builtin_classic', '经典双响（内置）'),
  silent('silent', '静音（仅界面与振动）');

  const RingtoneMode(this.wireName, this.label);

  final String wireName;
  final String label;

  static RingtoneMode fromWire(Object? raw) {
    final clean = '${raw ?? ''}'.trim().toLowerCase();
    for (final value in values) {
      if (value.wireName == clean) return value;
    }
    return RingtoneMode.systemDefault;
  }
}

enum VibrationPattern {
  standard('standard', '标准双振', '贴近原生电话的双脉冲节奏'),
  heartbeat('heartbeat', '心跳节拍', '轻重交替的短促脉冲'),
  gentle('gentle', '柔和短振', '间隔较长的轻量提醒'),
  intense('intense', '强力持续', '高强度长振，适合嘈杂环境');

  const VibrationPattern(this.wireName, this.label, this.description);

  final String wireName;
  final String label;
  final String description;

  static VibrationPattern fromWire(Object? raw) {
    final clean = '${raw ?? ''}'.trim().toLowerCase();
    for (final value in values) {
      if (value.wireName == clean) return value;
    }
    return VibrationPattern.standard;
  }
}

enum HapticStrength {
  light('light', '轻触'),
  medium('medium', '适中'),
  strong('strong', '干脆');

  const HapticStrength(this.wireName, this.label);

  final String wireName;
  final String label;

  static HapticStrength fromWire(Object? raw) {
    final clean = '${raw ?? ''}'.trim().toLowerCase();
    for (final value in values) {
      if (value.wireName == clean) return value;
    }
    return HapticStrength.medium;
  }
}

enum SystemRingerMode {
  normal('normal'),
  vibrate('vibrate'),
  silent('silent');

  const SystemRingerMode(this.wireName);

  final String wireName;

  static SystemRingerMode fromWire(Object? raw) {
    final clean = '${raw ?? ''}'.trim().toLowerCase();
    for (final value in values) {
      if (value.wireName == clean) return value;
    }
    return SystemRingerMode.normal;
  }
}

class SoundEnvironment {
  const SoundEnvironment({
    this.supported = false,
    this.systemDefaultRingtoneTitle = '系统默认铃声',
    this.systemRingerMode = SystemRingerMode.normal,
    this.systemRingVolumePct = 100,
    this.hasVibrator = true,
    this.aiNoiseSuppressionSupported = false,
    this.callRecordingSupported = false,
  });

  final bool supported;
  final String systemDefaultRingtoneTitle;
  final SystemRingerMode systemRingerMode;
  final int systemRingVolumePct;
  final bool hasVibrator;
  final bool aiNoiseSuppressionSupported;
  final bool callRecordingSupported;

  bool get isSystemMuted =>
      supported &&
      (systemRingerMode != SystemRingerMode.normal || systemRingVolumePct <= 0);

  factory SoundEnvironment.fromMap(Map<Object?, Object?> map) {
    final title = '${map['system_default_ringtone_title'] ?? ''}'.trim();
    final rawVol = map['system_ring_volume_pct'];
    final vol = rawVol is num ? rawVol.toInt().clamp(0, 100) : 100;
    return SoundEnvironment(
      supported: map['supported'] == true,
      systemDefaultRingtoneTitle: title.isNotEmpty ? title : '系统默认铃声',
      systemRingerMode: SystemRingerMode.fromWire(map['system_ringer_mode']),
      systemRingVolumePct: vol,
      hasVibrator: map['has_vibrator'] != false,
      aiNoiseSuppressionSupported:
          map['ai_noise_suppression_supported'] == true,
      callRecordingSupported: map['call_recording_supported'] == true,
    );
  }
}

class PhoneSoundSettings {
  const PhoneSoundSettings({
    this.ringtoneMode = RingtoneMode.systemDefault,
    this.ringtoneUri = '',
    this.ringtoneTitle = '',
    this.customFilePath = '',
    this.customFileName = '',
    this.customDurationMs = 0,
    this.ringtoneVolume = 100,
    this.ascendingRingtone = false,
    this.vibrateOnIncoming = true,
    this.vibrationPattern = VibrationPattern.standard,
    this.volumeKeySilencesRing = true,
    this.dialpadHapticEnabled = true,
    this.dialpadHapticStrength = HapticStrength.medium,
    this.dialpadToneEnabled = true,
    this.callStateVibrate = true,
    this.aiNoiseSuppression = true,
    this.autoRecordCalls = false,
  });

  final RingtoneMode ringtoneMode;
  final String ringtoneUri;
  final String ringtoneTitle;
  final String customFilePath;
  final String customFileName;
  final int customDurationMs;
  final int ringtoneVolume;
  final bool ascendingRingtone;
  final bool vibrateOnIncoming;
  final VibrationPattern vibrationPattern;
  final bool volumeKeySilencesRing;
  final bool dialpadHapticEnabled;
  final HapticStrength dialpadHapticStrength;
  final bool dialpadToneEnabled;
  final bool callStateVibrate;
  final bool aiNoiseSuppression;
  final bool autoRecordCalls;

  bool get hasCustomFile => customFilePath.trim().isNotEmpty;
  bool get hasSystemUri => ringtoneUri.trim().isNotEmpty;

  String activeRingtoneSummary(SoundEnvironment env) => switch (ringtoneMode) {
        RingtoneMode.systemDefault =>
          '跟随系统（${env.systemDefaultRingtoneTitle}）',
        RingtoneMode.systemUri =>
          ringtoneTitle.trim().isNotEmpty ? ringtoneTitle.trim() : '系统铃声',
        RingtoneMode.customFile =>
          customFileName.trim().isNotEmpty ? customFileName.trim() : '自定义音频',
        RingtoneMode.builtinSoft => '轻柔和弦（内置）',
        RingtoneMode.builtinClassic => '经典双响（内置）',
        RingtoneMode.silent => '静音',
      };

  PhoneSoundSettings copyWith({
    RingtoneMode? ringtoneMode,
    String? ringtoneUri,
    String? ringtoneTitle,
    String? customFilePath,
    String? customFileName,
    int? customDurationMs,
    int? ringtoneVolume,
    bool? ascendingRingtone,
    bool? vibrateOnIncoming,
    VibrationPattern? vibrationPattern,
    bool? volumeKeySilencesRing,
    bool? dialpadHapticEnabled,
    HapticStrength? dialpadHapticStrength,
    bool? dialpadToneEnabled,
    bool? callStateVibrate,
    bool? aiNoiseSuppression,
    bool? autoRecordCalls,
  }) {
    return PhoneSoundSettings(
      ringtoneMode: ringtoneMode ?? this.ringtoneMode,
      ringtoneUri: ringtoneUri ?? this.ringtoneUri,
      ringtoneTitle: ringtoneTitle ?? this.ringtoneTitle,
      customFilePath: customFilePath ?? this.customFilePath,
      customFileName: customFileName ?? this.customFileName,
      customDurationMs: customDurationMs ?? this.customDurationMs,
      ringtoneVolume: (ringtoneVolume ?? this.ringtoneVolume).clamp(0, 100),
      ascendingRingtone: ascendingRingtone ?? this.ascendingRingtone,
      vibrateOnIncoming: vibrateOnIncoming ?? this.vibrateOnIncoming,
      vibrationPattern: vibrationPattern ?? this.vibrationPattern,
      volumeKeySilencesRing:
          volumeKeySilencesRing ?? this.volumeKeySilencesRing,
      dialpadHapticEnabled: dialpadHapticEnabled ?? this.dialpadHapticEnabled,
      dialpadHapticStrength:
          dialpadHapticStrength ?? this.dialpadHapticStrength,
      dialpadToneEnabled: dialpadToneEnabled ?? this.dialpadToneEnabled,
      callStateVibrate: callStateVibrate ?? this.callStateVibrate,
      aiNoiseSuppression: aiNoiseSuppression ?? this.aiNoiseSuppression,
      autoRecordCalls: autoRecordCalls ?? this.autoRecordCalls,
    );
  }

  Map<String, Object?> toMap() => {
        'ringtone_mode': ringtoneMode.wireName,
        'ringtone_uri': ringtoneUri,
        'ringtone_title': ringtoneTitle,
        'custom_file_path': customFilePath,
        'custom_file_name': customFileName,
        'custom_duration_ms': customDurationMs,
        'ringtone_volume': ringtoneVolume.clamp(0, 100),
        'ascending_ringtone': ascendingRingtone,
        'vibrate_on_incoming': vibrateOnIncoming,
        'vibration_pattern': vibrationPattern.wireName,
        'volume_key_silences_ring': volumeKeySilencesRing,
        'dialpad_haptic_enabled': dialpadHapticEnabled,
        'dialpad_haptic_strength': dialpadHapticStrength.wireName,
        'dialpad_tone_enabled': dialpadToneEnabled,
        'call_state_vibrate': callStateVibrate,
        'ai_noise_suppression': aiNoiseSuppression,
        'auto_record_calls': autoRecordCalls,
      };

  factory PhoneSoundSettings.fromMap(Map<Object?, Object?> map) {
    final rawVol = map['ringtone_volume'];
    final vol = rawVol is num ? rawVol.toInt().clamp(0, 100) : 100;
    final rawDur = map['custom_duration_ms'];
    final dur = rawDur is num ? rawDur.toInt().clamp(0, 1 << 30) : 0;
    return PhoneSoundSettings(
      ringtoneMode: RingtoneMode.fromWire(map['ringtone_mode']),
      ringtoneUri: '${map['ringtone_uri'] ?? ''}'.trim(),
      ringtoneTitle: '${map['ringtone_title'] ?? ''}'.trim(),
      customFilePath: '${map['custom_file_path'] ?? ''}'.trim(),
      customFileName: '${map['custom_file_name'] ?? ''}'.trim(),
      customDurationMs: dur,
      ringtoneVolume: vol,
      ascendingRingtone: map['ascending_ringtone'] == true,
      vibrateOnIncoming: map['vibrate_on_incoming'] != false,
      vibrationPattern: VibrationPattern.fromWire(map['vibration_pattern']),
      volumeKeySilencesRing: map['volume_key_silences_ring'] != false,
      dialpadHapticEnabled: map['dialpad_haptic_enabled'] != false,
      dialpadHapticStrength:
          HapticStrength.fromWire(map['dialpad_haptic_strength']),
      dialpadToneEnabled: map['dialpad_tone_enabled'] != false,
      callStateVibrate: map['call_state_vibrate'] != false,
      aiNoiseSuppression: map['ai_noise_suppression'] != false,
      autoRecordCalls: map['auto_record_calls'] == true,
    );
  }
}

class PickedSystemRingtone {
  const PickedSystemRingtone({
    required this.mode,
    required this.uri,
    required this.title,
  });

  final RingtoneMode mode;
  final String uri;
  final String title;

  factory PickedSystemRingtone.fromMap(Map<Object?, Object?> map) =>
      PickedSystemRingtone(
        mode: RingtoneMode.fromWire(map['mode']),
        uri: '${map['uri'] ?? ''}'.trim(),
        title: '${map['title'] ?? ''}'.trim(),
      );
}

class ImportedCustomRingtone {
  const ImportedCustomRingtone({
    required this.filePath,
    required this.fileName,
    required this.durationMs,
  });

  final String filePath;
  final String fileName;
  final int durationMs;

  factory ImportedCustomRingtone.fromMap(Map<Object?, Object?> map) {
    final rawDur = map['duration_ms'];
    return ImportedCustomRingtone(
      filePath: '${map['file_path'] ?? ''}'.trim(),
      fileName: '${map['file_name'] ?? ''}'.trim(),
      durationMs: rawDur is num ? rawDur.toInt().clamp(0, 1 << 30) : 0,
    );
  }
}

class RingtonePreviewResult {
  const RingtonePreviewResult({
    required this.started,
    required this.systemMuted,
  });

  final bool started;
  final bool systemMuted;

  factory RingtonePreviewResult.fromMap(Map<Object?, Object?> map) =>
      RingtonePreviewResult(
        started: map['started'] == true,
        systemMuted: map['system_muted'] == true,
      );
}
