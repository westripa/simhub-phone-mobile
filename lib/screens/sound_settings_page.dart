import 'dart:async';

import 'package:material_ui/material_ui.dart';

import '../models/sound_settings.dart';
import '../state/phone_controller.dart';
import '../utils/format.dart';

class SoundSettingsPage extends StatefulWidget {
  const SoundSettingsPage({super.key, required this.controller});

  final PhoneController controller;

  @override
  State<SoundSettingsPage> createState() => _SoundSettingsPageState();
}

class _SoundSettingsPageState extends State<SoundSettingsPage>
    with WidgetsBindingObserver {
  int? _draggingVolume;
  bool _busyPicker = false;
  bool _poppingForCall = false;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    widget.controller.addListener(_onControllerChanged);
    unawaited(widget.controller.refreshSoundSettings());
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.inactive ||
        state == AppLifecycleState.paused) {
      unawaited(widget.controller.stopRingtonePreview());
    } else if (state == AppLifecycleState.resumed) {
      unawaited(widget.controller.refreshSoundSettings());
    }
  }

  void _onControllerChanged() {
    if (!mounted || _poppingForCall) return;
    if (widget.controller.call != null) {
      _poppingForCall = true;
      unawaited(widget.controller.stopRingtonePreview());
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (mounted && Navigator.of(context).canPop()) {
          Navigator.of(context).pop();
        }
      });
    }
  }

  @override
  void dispose() {
    widget.controller.removeListener(_onControllerChanged);
    WidgetsBinding.instance.removeObserver(this);
    unawaited(Future.microtask(widget.controller.stopRingtonePreview));
    super.dispose();
  }

  void _showSnack(String message) {
    if (!mounted) return;
    ScaffoldMessenger.of(context)
      ..hideCurrentSnackBar()
      ..showSnackBar(SnackBar(content: Text(message)));
  }

  Future<void> _selectMode(RingtoneMode mode) async {
    final ctrl = widget.controller;
    if (ctrl.ringtonePreviewPlaying) {
      await ctrl.stopRingtonePreview();
    }
    if (mode == RingtoneMode.systemUri && !ctrl.soundSettings.hasSystemUri) {
      await _pickSystemRingtone();
      return;
    }
    if (mode == RingtoneMode.customFile && !ctrl.soundSettings.hasCustomFile) {
      await _pickCustomRingtone();
      return;
    }
    await ctrl.updateSoundSettings(
      ctrl.soundSettings.copyWith(ringtoneMode: mode),
    );
  }

  Future<void> _pickSystemRingtone() async {
    if (_busyPicker) return;
    setState(() => _busyPicker = true);
    try {
      await widget.controller.stopRingtonePreview();
      final picked = await widget.controller.pickSystemRingtone();
      if (picked != null && mounted) {
        _showSnack('已选择系统铃声：${picked.title}');
      }
    } catch (error) {
      _showSnack('$error');
    } finally {
      if (mounted) setState(() => _busyPicker = false);
    }
  }

  Future<void> _pickCustomRingtone() async {
    if (_busyPicker) return;
    setState(() => _busyPicker = true);
    try {
      await widget.controller.stopRingtonePreview();
      final imported = await widget.controller.pickCustomRingtone();
      if (imported != null && mounted) {
        _showSnack('已设为来电铃声：${imported.fileName}');
      }
    } catch (error) {
      _showSnack('$error');
    } finally {
      if (mounted) setState(() => _busyPicker = false);
    }
  }

  Future<void> _togglePreview() async {
    final ctrl = widget.controller;
    if (ctrl.ringtonePreviewPlaying) {
      await ctrl.stopRingtonePreview();
      return;
    }
    final result = await ctrl.startRingtonePreview();
    if (!mounted) return;
    if (result.systemMuted) {
      _showSnack('当前手机处于静音或铃声音量为 0，请调大手机铃声音量');
    } else if (!result.started) {
      _showSnack('当前无法试听铃声');
    }
  }

  @override
  Widget build(BuildContext context) {
    final controller = widget.controller;
    return ListenableBuilder(
      listenable: controller,
      builder: (context, _) {
        final settings = controller.soundSettings;
        final env = controller.soundEnvironment;
        final colors = Theme.of(context).colorScheme;
        final displayVol = _draggingVolume ?? settings.ringtoneVolume;
        final customSubtitle = settings.hasCustomFile
            ? [
                settings.customFileName,
                if (settings.customDurationMs > 0)
                  formatDuration(
                    Duration(milliseconds: settings.customDurationMs),
                  ),
              ].join(' · ')
            : '支持导入本地 MP3 / M4A / FLAC / WAV / OGG 音频';

        return Scaffold(
          appBar: AppBar(
            title: const Text('铃声与触感'),
            bottom: PreferredSize(
              preferredSize: const Size.fromHeight(1),
              child: Divider(height: 1, color: colors.outlineVariant),
            ),
          ),
          body: SafeArea(
            top: false,
            child: ListView(
              padding: const EdgeInsets.fromLTRB(16, 12, 16, 28),
              children: [
              if (env.supported) ...[
                _EnvironmentCard(
                  environment: env,
                  onOpenSystemSound: () =>
                      controller.openBackgroundSetting('sound'),
                ),
                const SizedBox(height: 14),
              ],
              _SectionHeader(
                icon: Icons.notifications_active_outlined,
                title: '来电铃声',
                trailing: Text(
                  settings.activeRingtoneSummary(env),
                  style: Theme.of(context).textTheme.bodySmall?.copyWith(
                        color: colors.primary,
                        fontWeight: FontWeight.w600,
                      ),
                ),
              ),
              const SizedBox(height: 8),
              Card(
                child: Column(
                  children: [
                    _RingtoneOptionTile(
                      selected:
                          settings.ringtoneMode == RingtoneMode.systemDefault,
                      title: '跟随系统默认',
                      subtitle: '当前默认：${env.systemDefaultRingtoneTitle}',
                      onTap: () => _selectMode(RingtoneMode.systemDefault),
                    ),
                    const Divider(height: 1),
                    _RingtoneOptionTile(
                      selected: settings.ringtoneMode == RingtoneMode.systemUri,
                      title: '系统铃声库',
                      subtitle: settings.hasSystemUri
                          ? (settings.ringtoneTitle.isNotEmpty
                              ? settings.ringtoneTitle
                              : '已选系统铃声')
                          : '从手机内置系统铃声中选择',
                      trailing: TextButton(
                        onPressed: _busyPicker ? null : _pickSystemRingtone,
                        child: Text(settings.hasSystemUri ? '更换' : '选择'),
                      ),
                      onTap: () => _selectMode(RingtoneMode.systemUri),
                    ),
                    const Divider(height: 1),
                    _RingtoneOptionTile(
                      selected:
                          settings.ringtoneMode == RingtoneMode.customFile,
                      title: '本地自定义音频',
                      subtitle: customSubtitle,
                      trailing: Row(
                        mainAxisSize: MainAxisSize.min,
                        children: [
                          TextButton(
                            onPressed:
                                _busyPicker ? null : _pickCustomRingtone,
                            child: Text(settings.hasCustomFile ? '更换' : '导入'),
                          ),
                          if (settings.hasCustomFile)
                            IconButton(
                              tooltip: '删除自定义铃声',
                              icon: Icon(
                                Icons.delete_outline,
                                size: 20,
                                color: colors.error,
                              ),
                              onPressed: _busyPicker
                                  ? null
                                  : controller.removeCustomRingtone,
                            ),
                        ],
                      ),
                      onTap: () => _selectMode(RingtoneMode.customFile),
                    ),
                    const Divider(height: 1),
                    _RingtoneOptionTile(
                      selected:
                          settings.ringtoneMode == RingtoneMode.builtinSoft,
                      title: '轻柔和弦（内置）',
                      subtitle: '柔和递进的清脆提示音',
                      onTap: () => _selectMode(RingtoneMode.builtinSoft),
                    ),
                    const Divider(height: 1),
                    _RingtoneOptionTile(
                      selected:
                          settings.ringtoneMode == RingtoneMode.builtinClassic,
                      title: '经典双响（内置）',
                      subtitle: '清晰响亮的传统电话铃声',
                      onTap: () => _selectMode(RingtoneMode.builtinClassic),
                    ),
                    const Divider(height: 1),
                    _RingtoneOptionTile(
                      selected: settings.ringtoneMode == RingtoneMode.silent,
                      title: '静音',
                      subtitle: '来电时不响铃，仅保留界面与振动提醒',
                      onTap: () => _selectMode(RingtoneMode.silent),
                    ),
                    const Divider(height: 1),
                    Padding(
                      padding: const EdgeInsets.fromLTRB(16, 12, 16, 8),
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.stretch,
                        children: [
                          Row(
                            children: [
                              const Icon(Icons.volume_up_outlined, size: 18),
                              const SizedBox(width: 8),
                              const Expanded(
                                child: Text(
                                  '应用内铃声音量',
                                  style: TextStyle(fontWeight: FontWeight.w500),
                                ),
                              ),
                              Text(
                                '$displayVol%',
                                style: TextStyle(
                                  color: colors.primary,
                                  fontWeight: FontWeight.w600,
                                  fontFeatures: const [
                                    FontFeature.tabularFigures(),
                                  ],
                                ),
                              ),
                            ],
                          ),
                          Slider(
                            value: displayVol.toDouble(),
                            min: 0,
                            max: 100,
                            divisions: 20,
                            label: '$displayVol%',
                            onChanged:
                                settings.ringtoneMode == RingtoneMode.silent
                                    ? null
                                    : (val) {
                                        final rounded = val.round();
                                        setState(
                                            () => _draggingVolume = rounded);
                                        unawaited(
                                          controller
                                              .updateRingtonePreviewVolume(
                                                  rounded),
                                        );
                                      },
                            onChangeEnd:
                                settings.ringtoneMode == RingtoneMode.silent
                                    ? null
                                    : (val) {
                                        final rounded = val.round();
                                        setState(() => _draggingVolume = null);
                                        unawaited(
                                          controller.updateSoundSettings(
                                            settings.copyWith(
                                              ringtoneVolume: rounded,
                                            ),
                                          ),
                                        );
                                      },
                          ),
                          Align(
                            alignment: Alignment.centerLeft,
                            child: OutlinedButton.icon(
                              onPressed:
                                  settings.ringtoneMode == RingtoneMode.silent
                                      ? null
                                      : _togglePreview,
                              icon: Icon(
                                controller.ringtonePreviewPlaying
                                    ? Icons.stop_rounded
                                    : Icons.play_arrow_rounded,
                              ),
                              label: Text(
                                controller.ringtonePreviewPlaying
                                    ? '停止试听'
                                    : '试听当前铃声',
                              ),
                            ),
                          ),
                        ],
                      ),
                    ),
                    const Divider(height: 1),
                    SwitchListTile(
                      title: const Text('渐强铃声'),
                      subtitle: const Text('前 6 秒由轻渐强，避免来电突然刺耳'),
                      value: settings.ascendingRingtone,
                      onChanged: (value) => controller.updateSoundSettings(
                        settings.copyWith(ascendingRingtone: value),
                      ),
                    ),
                    const Divider(height: 1),
                    SwitchListTile(
                      title: const Text('音量键或息屏静音'),
                      subtitle: const Text('来电响铃时按音量键或电源键立即静音，不挂断来电'),
                      value: settings.volumeKeySilencesRing,
                      onChanged: (value) => controller.updateSoundSettings(
                        settings.copyWith(volumeKeySilencesRing: value),
                      ),
                    ),
                  ],
                ),
              ),
              const SizedBox(height: 18),
              const _SectionHeader(
                icon: Icons.vibration_outlined,
                title: '来电振动',
              ),
              const SizedBox(height: 8),
              Card(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.stretch,
                  children: [
                    SwitchListTile(
                      title: const Text('来电时振动'),
                      subtitle: Text(
                        env.hasVibrator
                            ? '随系统响铃/振动模式自动触发'
                            : '当前设备未检测到振动马达',
                      ),
                      value: settings.vibrateOnIncoming,
                      onChanged: (value) => controller.updateSoundSettings(
                        settings.copyWith(vibrateOnIncoming: value),
                      ),
                    ),
                    if (settings.vibrateOnIncoming) ...[
                      const Divider(height: 1),
                      Padding(
                        padding: const EdgeInsets.fromLTRB(16, 12, 16, 14),
                        child: Column(
                          crossAxisAlignment: CrossAxisAlignment.start,
                          children: [
                            const Text(
                              '振动节奏（点击即时试振）',
                              style: TextStyle(
                                fontSize: 13,
                                fontWeight: FontWeight.w500,
                              ),
                            ),
                            const SizedBox(height: 10),
                            Wrap(
                              spacing: 8,
                              runSpacing: 8,
                              children: [
                                for (final p in VibrationPattern.values)
                                  ChoiceChip(
                                    label: Text(p.label),
                                    selected: settings.vibrationPattern == p,
                                    onSelected: (_) {
                                      unawaited(
                                        controller.updateSoundSettings(
                                          settings.copyWith(
                                              vibrationPattern: p),
                                        ),
                                      );
                                      unawaited(
                                        controller.previewVibrationPattern(p),
                                      );
                                    },
                                  ),
                              ],
                            ),
                            const SizedBox(height: 6),
                            Text(
                              settings.vibrationPattern.description,
                              style: Theme.of(context)
                                  .textTheme
                                  .bodySmall
                                  ?.copyWith(color: colors.onSurfaceVariant),
                            ),
                          ],
                        ),
                      ),
                    ],
                  ],
                ),
              ),
              const SizedBox(height: 18),
              const _SectionHeader(
                icon: Icons.touch_app_outlined,
                title: '拨号键盘与通话触感',
              ),
              const SizedBox(height: 8),
              Card(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.stretch,
                  children: [
                    SwitchListTile(
                      title: const Text('按键振动'),
                      subtitle: const Text('拨号键盘与通话控制按钮提供触觉反馈'),
                      value: settings.dialpadHapticEnabled,
                      onChanged: (value) => controller.updateSoundSettings(
                        settings.copyWith(dialpadHapticEnabled: value),
                      ),
                    ),
                    if (settings.dialpadHapticEnabled) ...[
                      const Divider(height: 1),
                      Padding(
                        padding: const EdgeInsets.fromLTRB(16, 12, 16, 14),
                        child: Column(
                          crossAxisAlignment: CrossAxisAlignment.start,
                          children: [
                            const Text(
                              '按键振动强度（点击即时体验）',
                              style: TextStyle(
                                fontSize: 13,
                                fontWeight: FontWeight.w500,
                              ),
                            ),
                            const SizedBox(height: 10),
                            SegmentedButton<HapticStrength>(
                              showSelectedIcon: false,
                              segments: [
                                for (final s in HapticStrength.values)
                                  ButtonSegment(
                                    value: s,
                                    label: Text(s.label),
                                  ),
                              ],
                              selected: {settings.dialpadHapticStrength},
                              onSelectionChanged: (sel) {
                                final strength = sel.first;
                                unawaited(
                                  controller.updateSoundSettings(
                                    settings.copyWith(
                                      dialpadHapticStrength: strength,
                                    ),
                                  ),
                                );
                                unawaited(
                                  controller.previewHapticStrength(strength),
                                );
                              },
                            ),
                          ],
                        ),
                      ),
                    ],
                    const Divider(height: 1),
                    SwitchListTile(
                      title: const Text('拨号按键音'),
                      subtitle: const Text('使用系统原生 DTMF 按键音，静音或振动模式下自动静默'),
                      value: settings.dialpadToneEnabled,
                      onChanged: (value) => controller.updateSoundSettings(
                        settings.copyWith(dialpadToneEnabled: value),
                      ),
                    ),
                    const Divider(height: 1),
                    SwitchListTile(
                      title: const Text('接通与挂断轻振'),
                      subtitle: const Text('外呼对方接通或通话结束时轻振提示'),
                      value: settings.callStateVibrate,
                      onChanged: (value) => controller.updateSoundSettings(
                        settings.copyWith(callStateVibrate: value),
                      ),
                    ),
                  ],
                ),
              ),
              if (env.aiNoiseSuppressionSupported ||
                  env.callRecordingSupported) ...[
                const SizedBox(height: 18),
                const _SectionHeader(
                  icon: Icons.graphic_eq_outlined,
                  title: '通话语音与录音',
                ),
                const SizedBox(height: 8),
                Card(
                  child: Column(
                    children: [
                      if (env.aiNoiseSuppressionSupported)
                        SwitchListTile(
                          title: const Text('AI 语音降噪（RNNoise）'),
                          subtitle: const Text(
                            '实时滤除环境风噪、键盘声与底噪（通话中可随时切换；关闭后仍保留防喷麦高通滤波）',
                          ),
                          value: settings.aiNoiseSuppression,
                          onChanged: (value) => controller.updateSoundSettings(
                            settings.copyWith(aiNoiseSuppression: value),
                          ),
                        ),
                      if (env.aiNoiseSuppressionSupported &&
                          env.callRecordingSupported)
                        const Divider(height: 1),
                      if (env.callRecordingSupported)
                        SwitchListTile(
                          title: const Text('通话自动录音'),
                          subtitle: const Text(
                            '通话接通后自动录下双向高清立体声（左自己 / 右对方，.m4a），仅存于本机通话记录，可随时回放或导出',
                          ),
                          value: settings.autoRecordCalls,
                          onChanged: (value) => controller.updateSoundSettings(
                            settings.copyWith(autoRecordCalls: value),
                          ),
                        ),
                    ],
                  ),
                ),
              ],
            ],
            ),
          ),
        );
      },
    );
  }
}

class _SectionHeader extends StatelessWidget {
  const _SectionHeader({
    required this.icon,
    required this.title,
    this.trailing,
  });

  final IconData icon;
  final String title;
  final Widget? trailing;

  @override
  Widget build(BuildContext context) {
    final colors = Theme.of(context).colorScheme;
    return Row(
      children: [
        Icon(icon, size: 18, color: colors.primary),
        const SizedBox(width: 6),
        Text(
          title,
          style: Theme.of(context)
              .textTheme
              .titleSmall
              ?.copyWith(fontWeight: FontWeight.w700),
        ),
        if (trailing != null) ...[
          const SizedBox(width: 8),
          Expanded(
            child: Align(
              alignment: Alignment.centerRight,
              child: trailing,
            ),
          ),
        ],
      ],
    );
  }
}

class _EnvironmentCard extends StatelessWidget {
  const _EnvironmentCard({
    required this.environment,
    required this.onOpenSystemSound,
  });

  final SoundEnvironment environment;
  final VoidCallback onOpenSystemSound;

  @override
  Widget build(BuildContext context) {
    final colors = Theme.of(context).colorScheme;
    final muted = environment.isSystemMuted;
    final statusText = switch (environment.systemRingerMode) {
      SystemRingerMode.silent => '手机当前处于静音模式（不响铃也不振动）',
      SystemRingerMode.vibrate => '手机当前处于仅振动模式（来电只振动不响铃）',
      SystemRingerMode.normal => environment.systemRingVolumePct <= 0
          ? '系统铃声音量为 0%，来电和试听将无声'
          : '系统响铃正常 · 系统铃声音量 ${environment.systemRingVolumePct}%',
    };

    return Card(
      color: muted
          ? colors.tertiaryContainer.withValues(alpha: 0.45)
          : colors.secondaryContainer.withValues(alpha: 0.32),
      child: Padding(
        padding: const EdgeInsets.fromLTRB(14, 10, 10, 10),
        child: Row(
          children: [
            Icon(
              muted
                  ? Icons.notifications_off_outlined
                  : Icons.volume_up_outlined,
              size: 20,
              color: muted ? colors.tertiary : colors.primary,
            ),
            const SizedBox(width: 10),
            Expanded(
              child: Text(
                statusText,
                style: Theme.of(context).textTheme.bodySmall?.copyWith(
                      color: colors.onSurface,
                      fontWeight: FontWeight.w500,
                    ),
              ),
            ),
            TextButton(
              onPressed: onOpenSystemSound,
              child: const Text('系统声音设置'),
            ),
          ],
        ),
      ),
    );
  }
}

class _RingtoneOptionTile extends StatelessWidget {
  const _RingtoneOptionTile({
    required this.selected,
    required this.title,
    required this.subtitle,
    required this.onTap,
    this.trailing,
  });

  final bool selected;
  final String title;
  final String subtitle;
  final VoidCallback onTap;
  final Widget? trailing;

  @override
  Widget build(BuildContext context) {
    final colors = Theme.of(context).colorScheme;
    return ListTile(
      onTap: onTap,
      leading: Icon(
        selected
            ? Icons.radio_button_checked
            : Icons.radio_button_unchecked,
        color: selected ? colors.primary : colors.onSurfaceVariant,
      ),
      title: Text(
        title,
        style: TextStyle(
          fontWeight: selected ? FontWeight.w600 : FontWeight.w500,
        ),
      ),
      subtitle: Text(
        subtitle,
        maxLines: 2,
        overflow: TextOverflow.ellipsis,
        style: TextStyle(color: colors.onSurfaceVariant),
      ),
      trailing: trailing,
    );
  }
}
