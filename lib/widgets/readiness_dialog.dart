import 'package:material_ui/material_ui.dart';

import '../core/phone_core.dart';
import '../state/phone_controller.dart';

Future<void> showBackgroundReadinessDialog(
  BuildContext context, {
  required PhoneController controller,
}) {
  return showModalBottomSheet<void>(
    context: context,
    isScrollControlled: true,
    useSafeArea: true,
    builder: (context) => _BackgroundReadinessSheet(controller: controller),
  );
}

class _BackgroundReadinessSheet extends StatelessWidget {
  const _BackgroundReadinessSheet({required this.controller});

  final PhoneController controller;

  String? _nextMissingTarget(BackgroundReadiness r) {
    if (!r.microphoneGranted) return 'microphone';
    if (r.microphoneMuted) return 'unmute_microphone';
    if (!r.notificationsEnabled) return 'notifications';
    if (!r.ignoringBatteryOptimizations) return 'battery';
    if (!r.fullScreenIntentAllowed) return 'full_screen_intent';
    if (!r.incomingChannelReady) return 'incoming_channel';
    return null;
  }

  @override
  Widget build(BuildContext context) {
    final colors = Theme.of(context).colorScheme;
    return ListenableBuilder(
      listenable: controller,
      builder: (context, _) {
        final readiness = controller.backgroundReadiness;
        if (readiness == null || !readiness.supported) {
          return const SizedBox.shrink();
        }
        final allReady = readiness.allReady;
        final nextTarget = _nextMissingTarget(readiness);

        return SafeArea(
          top: false,
          child: SingleChildScrollView(
            child: Padding(
              padding: const EdgeInsets.fromLTRB(20, 12, 20, 20),
              child: Column(
                mainAxisSize: MainAxisSize.min,
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: [
                  Row(
                    children: [
                      Icon(
                        allReady
                            ? Icons.verified_user_outlined
                            : Icons.notifications_active_outlined,
                        color: allReady ? Colors.green.shade600 : colors.primary,
                      ),
                      const SizedBox(width: 10),
                      Expanded(
                        child: Text(
                          allReady
                              ? '后台与锁屏来电已就绪'
                              : (!readiness.microphoneReady
                                  ? '开启麦克风与通话权限'
                                  : '开启后台与锁屏来电提醒'),
                          style:
                              Theme.of(context).textTheme.titleMedium?.copyWith(
                                    fontWeight: FontWeight.w700,
                                  ),
                        ),
                      ),
                    ],
                  ),
                  const SizedBox(height: 8),
                  Text(
                    allReady
                        ? '全部关键权限已开启，麦克风采集、后台保活与锁屏全屏来电提醒均已就绪。'
                        : '通话需要麦克风权限且系统麦克风未静音；开启以下权限可防息屏断线，并在锁屏时自动亮屏弹出全屏来电。',
                    style: Theme.of(context).textTheme.bodySmall?.copyWith(
                          color: colors.onSurfaceVariant,
                          height: 1.4,
                        ),
                  ),
                  const SizedBox(height: 14),
                  _ReadinessRow(
                    ready: readiness.microphoneReady,
                    title: !readiness.microphoneGranted
                        ? '麦克风权限'
                        : (readiness.microphoneMuted ? '系统麦克风开关' : '麦克风已开启'),
                    subtitle: !readiness.microphoneGranted
                        ? '未开启将导致通话时对方听不到你说话'
                        : (readiness.microphoneMuted
                            ? '当前系统麦克风已静音，通话时对方将听不到声音'
                            : '已授权且未静音，通话语音采集正常'),
                    actionLabel: readiness.microphoneGranted && readiness.microphoneMuted
                        ? '解除静音'
                        : '去开启',
                    onOpen: () => controller.openBackgroundSetting(
                      !readiness.microphoneGranted
                          ? 'microphone'
                          : 'unmute_microphone',
                    ),
                  ),
                  const SizedBox(height: 8),
                  _ReadinessRow(
                    ready: readiness.notificationsEnabled,
                    title: '通知权限',
                    subtitle: '允许显示来电横幅与持续响铃',
                    onOpen: () =>
                        controller.openBackgroundSetting('notifications'),
                  ),
                  const SizedBox(height: 8),
                  _ReadinessRow(
                    ready: readiness.ignoringBatteryOptimizations,
                    title: '防后台掉线（电池优化）',
                    subtitle: '点击直接弹出系统确认框，防止息屏后断网漏接',
                    onOpen: () => controller.openBackgroundSetting('battery'),
                  ),
                  const SizedBox(height: 8),
                  _ReadinessRow(
                    ready: readiness.fullScreenIntentAllowed,
                    title: '锁屏亮屏全屏来电',
                    subtitle: 'Android 14+ 直接安装默认关闭，需在系统开关页开启一次',
                    onOpen: () =>
                        controller.openBackgroundSetting('full_screen_intent'),
                  ),
                  if (!readiness.incomingChannelReady) ...[
                    const SizedBox(height: 8),
                    _ReadinessRow(
                      ready: false,
                      title: '来电响铃通道',
                      subtitle: '需将“来电”通知通道保持为高优先级',
                      onOpen: () =>
                          controller.openBackgroundSetting('incoming_channel'),
                    ),
                  ],
                  const SizedBox(height: 18),
                  if (allReady || nextTarget == null)
                    FilledButton(
                      onPressed: () => Navigator.of(context).pop(),
                      child: const Text('完成'),
                    )
                  else
                    Row(
                      children: [
                        Expanded(
                          child: OutlinedButton(
                            onPressed: () {
                              controller.dismissBackgroundReadinessPrompt();
                              Navigator.of(context).pop();
                            },
                            child: const Text('稍后提醒'),
                          ),
                        ),
                        const SizedBox(width: 10),
                        Expanded(
                          child: FilledButton(
                            onPressed: () =>
                                controller.openBackgroundSetting(nextTarget),
                            child: const Text('开启下一项'),
                          ),
                        ),
                      ],
                    ),
                ],
              ),
            ),
          ),
        );
      },
    );
  }
}

class _ReadinessRow extends StatelessWidget {
  const _ReadinessRow({
    required this.ready,
    required this.title,
    required this.subtitle,
    this.actionLabel = '去开启',
    required this.onOpen,
  });

  final bool ready;
  final String title;
  final String subtitle;
  final String actionLabel;
  final VoidCallback onOpen;

  @override
  Widget build(BuildContext context) {
    final colors = Theme.of(context).colorScheme;
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 10),
      decoration: BoxDecoration(
        color: ready
            ? Colors.green.withValues(alpha: 0.08)
            : colors.surfaceContainerHighest.withValues(alpha: 0.5),
        borderRadius: BorderRadius.circular(12),
        border: Border.all(
          color: ready
              ? Colors.green.withValues(alpha: 0.35)
              : colors.outlineVariant,
        ),
      ),
      child: Row(
        children: [
          Icon(
            ready ? Icons.check_circle : Icons.warning_amber_rounded,
            size: 20,
            color: ready ? Colors.green.shade600 : Colors.amber.shade700,
          ),
          const SizedBox(width: 10),
          Expanded(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(
                  title,
                  style: const TextStyle(fontSize: 13, fontWeight: FontWeight.w600),
                ),
                Text(
                  subtitle,
                  style: Theme.of(context).textTheme.bodySmall?.copyWith(
                        fontSize: 12,
                        color: colors.onSurfaceVariant,
                      ),
                ),
              ],
            ),
          ),
          if (!ready) ...[
            const SizedBox(width: 8),
            FilledButton.tonal(
              onPressed: onOpen,
              style: FilledButton.styleFrom(
                visualDensity: VisualDensity.compact,
                padding: const EdgeInsets.symmetric(horizontal: 10),
              ),
              child: Text(actionLabel),
            ),
          ],
        ],
      ),
    );
  }
}
