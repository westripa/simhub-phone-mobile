import 'package:material_ui/material_ui.dart';

import '../models/phone_models.dart';
import '../screens/provisioning_sheet.dart';
import '../state/phone_controller.dart';
import '../utils/format.dart';

Future<void> showLinePicker(
  BuildContext context,
  PhoneController controller, {
  VoidCallback? onManageNumbers,
}) {
  return showModalBottomSheet<void>(
    context: context,
    isScrollControlled: true,
    useSafeArea: true,
    builder: (context) {
      final colors = Theme.of(context).colorScheme;
      var query = '';

      return StatefulBuilder(
        builder: (context, setModalState) {
          final q = query.trim().toLowerCase();
          final grouped = <String, List<PhoneLine>>{};
          for (final line in controller.lines) {
            if (q.isNotEmpty &&
                !line.number.toLowerCase().contains(q) &&
                !line.label.toLowerCase().contains(q) &&
                !line.group.toLowerCase().contains(q)) {
              continue;
            }
            grouped.putIfAbsent(normalizeAccountGroup(line.group), () => []).add(line);
          }

          final rows = <Object>[];
          for (final entry in grouped.entries) {
            rows.add('${entry.key} (${entry.value.length})');
            rows.addAll(entry.value);
          }

          return SafeArea(
            top: false,
            child: Padding(
              padding: EdgeInsets.fromLTRB(
                12,
                4,
                12,
                16 + MediaQuery.viewInsetsOf(context).bottom,
              ),
              child: Column(
                mainAxisSize: MainAxisSize.min,
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: [
                  Padding(
                    padding: const EdgeInsets.fromLTRB(12, 4, 12, 8),
                    child: Text(
                      '选择默认出局主叫',
                      style: Theme.of(context).textTheme.titleMedium,
                    ),
                  ),
                  if (controller.lines.length > 8)
                    Padding(
                      padding: const EdgeInsets.fromLTRB(8, 0, 8, 8),
                      child: TextField(
                        onChanged: (value) => setModalState(() => query = value),
                        decoration: InputDecoration(
                          isDense: true,
                          prefixIcon: const Icon(Icons.search, size: 18),
                          hintText: '搜索号码、备注或分组…',
                          border: OutlineInputBorder(
                            borderRadius: BorderRadius.circular(12),
                          ),
                        ),
                      ),
                    ),
                  ConstrainedBox(
                    constraints: const BoxConstraints(maxHeight: 360),
                    child: rows.isEmpty
                        ? Padding(
                            padding: const EdgeInsets.symmetric(vertical: 20),
                            child: Center(
                              child: Text(
                                '没有匹配的号码',
                                style: Theme.of(context).textTheme.bodySmall?.copyWith(
                                      color: colors.onSurfaceVariant,
                                    ),
                              ),
                            ),
                          )
                        : ListView.builder(
                            shrinkWrap: true,
                            itemCount: rows.length,
                            itemBuilder: (context, index) {
                              final row = rows[index];
                              if (row is String) {
                                return Padding(
                                  padding: const EdgeInsets.fromLTRB(12, 8, 12, 4),
                                  child: Text(
                                    row,
                                    style: Theme.of(context)
                                        .textTheme
                                        .labelMedium
                                        ?.copyWith(color: colors.onSurfaceVariant),
                                  ),
                                );
                              }
                              final line = row as PhoneLine;
                              return ListTile(
                                shape: RoundedRectangleBorder(
                                  borderRadius: BorderRadius.circular(12),
                                ),
                                leading: Icon(
                                  Icons.sim_card_outlined,
                                  color: line.canDial
                                      ? colors.primary
                                      : colors.onSurfaceVariant,
                                ),
                                title: Text(line.number),
                                subtitle: Text(
                                  '${line.label != line.number ? '${line.label} · ' : ''}${lineAccessMessages[line.access] ?? line.statusLabel}',
                                  style: const TextStyle(
                                    fontFeatures: [FontFeature.tabularFigures()],
                                  ),
                                ),
                                trailing: controller.selectedLine.id == line.id
                                    ? Icon(Icons.check_circle, color: colors.primary)
                                    : null,
                                enabled: !controller.demoMode && line.enabled,
                                onTap: () {
                                  controller.selectLine(line);
                                  Navigator.of(context).pop();
                                },
                              );
                            },
                          ),
                  ),
                  const SizedBox(height: 8),
                  Row(
                    children: [
                      Expanded(
                        child: FilledButton.tonalIcon(
                          onPressed: () {
                            Navigator.of(context).pop();
                            scanAndBindProvisioning(context, controller);
                          },
                          icon: const Icon(Icons.qr_code_scanner, size: 18),
                          label: const Text('扫码添加'),
                        ),
                      ),
                      const SizedBox(width: 8),
                      Expanded(
                        child: OutlinedButton.icon(
                          onPressed: () {
                            Navigator.of(context).pop();
                            scanAndBindBatchProvisioning(context, controller);
                          },
                          icon: const Icon(Icons.burst_mode_outlined, size: 18),
                          label: const Text('批量扫码'),
                        ),
                      ),
                      if (onManageNumbers != null) ...[
                        const SizedBox(width: 8),
                        Expanded(
                          child: OutlinedButton.icon(
                            onPressed: () {
                              Navigator.of(context).pop();
                              onManageNumbers();
                            },
                            icon: const Icon(Icons.layers_outlined, size: 18),
                            label: const Text('管理号码'),
                          ),
                        ),
                      ],
                    ],
                  ),
                ],
              ),
            ),
          );
        },
      );
    },
  );
}
