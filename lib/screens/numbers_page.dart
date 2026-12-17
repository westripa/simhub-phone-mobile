import 'package:material_ui/material_ui.dart';

import '../core/phone_core.dart';
import '../models/phone_models.dart';
import '../state/phone_controller.dart';
import '../utils/format.dart';
import 'provisioning_sheet.dart';

const _allGroupsKey = '__all__';

class NumbersPage extends StatefulWidget {
  const NumbersPage({
    super.key,
    required this.controller,
    required this.onDialWithNumber,
  });

  final PhoneController controller;
  final VoidCallback onDialWithNumber;

  @override
  State<NumbersPage> createState() => _NumbersPageState();
}

class _NumbersPageState extends State<NumbersPage> {
  String _selectedGroup = _allGroupsKey;
  final TextEditingController _searchCtl = TextEditingController();
  String _query = '';
  bool _selectionMode = false;
  final Set<String> _selectedKeys = <String>{};
  bool _removing = false;

  @override
  void dispose() {
    _searchCtl.dispose();
    super.dispose();
  }

  void _enterSelectionMode([String? initialKey]) {
    if (widget.controller.call != null || widget.controller.accounts.isEmpty) {
      return;
    }
    setState(() {
      _selectionMode = true;
      _selectedKeys.clear();
      if (initialKey != null && initialKey.isNotEmpty) {
        _selectedKeys.add(initialKey);
      }
    });
  }

  void _exitSelectionMode() {
    if (!_selectionMode && _selectedKeys.isEmpty) return;
    setState(() {
      _selectionMode = false;
      _selectedKeys.clear();
    });
  }

  void _toggleSelection(String accountKey) {
    setState(() {
      if (!_selectedKeys.remove(accountKey)) {
        _selectedKeys.add(accountKey);
      }
    });
  }

  void _toggleSelectVisible(List<CoreAccountState> visibleAccounts) {
    final visibleKeys = [for (final acc in visibleAccounts) acc.accountKey];
    final allVisibleSelected =
        visibleKeys.isNotEmpty && visibleKeys.every(_selectedKeys.contains);
    setState(() {
      if (allVisibleSelected) {
        _selectedKeys.removeAll(visibleKeys);
      } else {
        _selectedKeys.addAll(visibleKeys);
      }
    });
  }

  void _invertVisibleSelection(List<CoreAccountState> visibleAccounts) {
    setState(() {
      for (final acc in visibleAccounts) {
        if (!_selectedKeys.remove(acc.accountKey)) {
          _selectedKeys.add(acc.accountKey);
        }
      }
    });
  }

  Future<void> _confirmAndRemove({
    required String title,
    required String description,
    required String confirmLabel,
    required List<CoreAccountState> targets,
    bool showReasons = false,
  }) async {
    if (targets.isEmpty || _removing) return;
    if (widget.controller.call != null) {
      ScaffoldMessenger.of(context).showSnackBar(
        const SnackBar(content: Text('通话进行中无法清除号码')),
      );
      return;
    }
    final colors = Theme.of(context).colorScheme;
    final preview = targets.take(5).toList();
    final remaining = targets.length - preview.length;

    final confirmed = await showDialog<bool>(
      context: context,
      builder: (context) => AlertDialog(
        title: Text(title),
        content: SingleChildScrollView(
          child: Column(
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text(description),
              const SizedBox(height: 12),
              for (final acc in preview)
                Padding(
                  padding: const EdgeInsets.only(bottom: 4),
                  child: Text(
                    _formatPreviewLine(acc, showReason: showReasons),
                    style: Theme.of(context).textTheme.bodySmall?.copyWith(
                          color: showReasons
                              ? colors.error
                              : colors.onSurfaceVariant,
                          fontFeatures: const [FontFeature.tabularFigures()],
                        ),
                  ),
                ),
              if (remaining > 0)
                Padding(
                  padding: const EdgeInsets.only(top: 2),
                  child: Text(
                    '…等共 ${targets.length} 个号码',
                    style: Theme.of(context).textTheme.bodySmall?.copyWith(
                          color: colors.onSurfaceVariant,
                          fontWeight: FontWeight.w600,
                        ),
                  ),
                ),
            ],
          ),
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.of(context).pop(false),
            child: const Text('取消'),
          ),
          FilledButton(
            style: FilledButton.styleFrom(
              backgroundColor: colors.error,
              foregroundColor: colors.onError,
            ),
            onPressed: () => Navigator.of(context).pop(true),
            child: Text(confirmLabel),
          ),
        ],
      ),
    );
    if (confirmed != true || !mounted) return;

    setState(() => _removing = true);
    try {
      final removed = await widget.controller.removeAccounts([
        for (final acc in targets) acc.accountKey,
      ]);
      if (!mounted) return;
      setState(() {
        _selectionMode = false;
        _selectedKeys.clear();
      });
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(content: Text('已清除 $removed 个号码')),
      );
    } catch (error) {
      if (!mounted) return;
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(content: Text('清除失败：$error')),
      );
    } finally {
      if (mounted) {
        setState(() => _removing = false);
      }
    }
  }

  String _formatPreviewLine(
    CoreAccountState acc, {
    required bool showReason,
  }) {
    final base = acc.label.trim().isNotEmpty
        ? '• ${acc.displayNumber}（${acc.label.trim()}）'
        : '• ${acc.displayNumber}';
    if (!showReason) return base;
    final formatted = formatRegistrationError(acc.reason);
    final reasonText = (formatted != null && formatted.isNotEmpty)
        ? formatted
        : (!acc.hasCredential ? '缺少凭据' : '注册异常');
    return '$base · $reasonText';
  }

  Future<void> _handleCleanupMenu(String action) async {
    final ctrl = widget.controller;
    switch (action) {
      case 'multi':
        _enterSelectionMode();
      case 'failed':
        final failed = ctrl.failedAccounts;
        if (failed.isEmpty) {
          ScaffoldMessenger.of(context).showSnackBar(
            const SnackBar(content: Text('当前没有报错或失效的号码')),
          );
          return;
        }
        await _confirmAndRemove(
          title: '清除失效号码',
          description:
              '检测到 ${failed.length} 个报错/失效号码（不会影响在线、连接中或已停用的号码，也不会删除本地通话记录）：',
          confirmLabel: '清除失效号码',
          targets: failed,
          showReasons: true,
        );
      case 'all':
        final all = List<CoreAccountState>.from(ctrl.accounts);
        if (all.isEmpty) return;
        await _confirmAndRemove(
          title: '清除全部号码',
          description:
              '确定要一键清除本机全部 ${all.length} 个已绑定号码吗？清除后需要重新扫码或导入配网才能接打电话。\n\n本地通话记录会保留，不会被删除。',
          confirmLabel: '确认全部清除',
          targets: all,
        );
    }
  }

  Future<void> _editMeta(CoreAccountState acc) async {
    final labelCtl = TextEditingController(text: acc.label);
    final groupCtl = TextEditingController(text: acc.group);
    final saved = await showDialog<bool>(
      context: context,
      builder: (context) => AlertDialog(
        title: Text('编辑 ${acc.displayNumber}'),
        content: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            TextField(
              controller: groupCtl,
              decoration: const InputDecoration(
                labelText: '所属号码组',
                hintText: '例如：客服组 / 售后组',
              ),
            ),
            const SizedBox(height: 12),
            TextField(
              controller: labelCtl,
              decoration: const InputDecoration(
                labelText: '号码备注',
                hintText: '例如：美区主线',
              ),
            ),
          ],
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.of(context).pop(false),
            child: const Text('取消'),
          ),
          FilledButton(
            onPressed: () => Navigator.of(context).pop(true),
            child: const Text('保存'),
          ),
        ],
      ),
    );
    if (saved == true && mounted) {
      await widget.controller.updateAccountMeta(
        acc.accountKey,
        label: labelCtl.text.trim(),
        group: normalizeAccountGroup(groupCtl.text),
      );
    }
    labelCtl.dispose();
    groupCtl.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final colors = Theme.of(context).colorScheme;
    final ctrl = widget.controller;
    final accounts = ctrl.accounts;
    final busy = ctrl.call != null || _removing;
    final failedAccounts = ctrl.failedAccounts;
    final existingKeySet = {for (final acc in accounts) acc.accountKey};
    final activeSelectionMode = _selectionMode && accounts.isNotEmpty && !busy;
    final validSelectedKeys = activeSelectionMode
        ? _selectedKeys.where(existingKeySet.contains).toSet()
        : const <String>{};

    final groupCounts = <String, int>{};
    for (final acc in accounts) {
      final g = normalizeAccountGroup(acc.group);
      groupCounts[g] = (groupCounts[g] ?? 0) + 1;
    }
    final activeFilter =
        (_selectedGroup == _allGroupsKey || groupCounts.containsKey(_selectedGroup))
            ? _selectedGroup
            : _allGroupsKey;
    final groupFiltered = activeFilter == _allGroupsKey
        ? accounts
        : accounts
            .where((a) => normalizeAccountGroup(a.group) == activeFilter)
            .toList();
    final q = _query.trim().toLowerCase();
    final visibleAccounts = q.isEmpty
        ? groupFiltered
        : groupFiltered.where((a) {
            return a.displayNumber.toLowerCase().contains(q) ||
                a.label.toLowerCase().contains(q) ||
                a.group.toLowerCase().contains(q) ||
                a.username.toLowerCase().contains(q);
          }).toList();

    return CustomScrollView(
      slivers: [
        SliverPadding(
          padding: const EdgeInsets.fromLTRB(16, 12, 16, 0),
          sliver: SliverToBoxAdapter(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: [
                Card(
                  color: colors.primaryContainer.withValues(alpha: 0.35),
                  shape: RoundedRectangleBorder(
                    borderRadius: BorderRadius.circular(18),
                    side: BorderSide(color: colors.primary.withValues(alpha: 0.32)),
                  ),
                  child: Padding(
                    padding: const EdgeInsets.all(16),
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.stretch,
                      children: [
                        Text(
                          accounts.isEmpty ? '扫码绑定第一个号码' : '扫码添加或更新号码',
                          style: const TextStyle(
                            fontSize: 16,
                            fontWeight: FontWeight.w700,
                          ),
                        ),
                        const SizedBox(height: 4),
                        Text(
                          '对准网关配网二维码自动识别绑定，支持多号单码、连续批量扫码叠加，内置防误触防抖。',
                          style: Theme.of(context).textTheme.bodySmall?.copyWith(
                                color: colors.onSurfaceVariant,
                              ),
                        ),
                        const SizedBox(height: 14),
                        Row(
                          children: [
                            Expanded(
                              child: SizedBox(
                                height: 46,
                                child: FilledButton.icon(
                                  style: FilledButton.styleFrom(
                                    padding: const EdgeInsets.symmetric(horizontal: 10),
                                  ),
                                  onPressed: () => scanAndBindProvisioning(context, ctrl),
                                  icon: const Icon(Icons.qr_code_scanner, size: 18),
                                  label: const Text(
                                    '扫码配置号码',
                                    maxLines: 1,
                                    overflow: TextOverflow.ellipsis,
                                  ),
                                ),
                              ),
                            ),
                            const SizedBox(width: 8),
                            Expanded(
                              child: SizedBox(
                                height: 46,
                                child: FilledButton.tonalIcon(
                                  style: FilledButton.styleFrom(
                                    padding: const EdgeInsets.symmetric(horizontal: 10),
                                  ),
                                  onPressed: () =>
                                      scanAndBindBatchProvisioning(context, ctrl),
                                  icon: const Icon(Icons.burst_mode_outlined, size: 18),
                                  label: const Text(
                                    '连续批量扫码',
                                    maxLines: 1,
                                    overflow: TextOverflow.ellipsis,
                                  ),
                                ),
                              ),
                            ),
                          ],
                        ),
                        const SizedBox(height: 6),
                        Row(
                          mainAxisAlignment: MainAxisAlignment.center,
                          children: [
                            TextButton.icon(
                              onPressed: () => showProvisioningSheet(
                                context,
                                ctrl,
                                initialTab: 0,
                              ),
                              icon: const Icon(Icons.link, size: 17),
                              label: const Text('粘贴配网链接'),
                            ),
                            const SizedBox(width: 8),
                            TextButton.icon(
                              onPressed: () => showProvisioningSheet(
                                context,
                                ctrl,
                                initialTab: 1,
                              ),
                              icon: const Icon(Icons.edit_outlined, size: 17),
                              label: const Text('手动配置'),
                            ),
                          ],
                        ),
                      ],
                    ),
                  ),
                ),
                if (ctrl.demoMode) ...[
                  const SizedBox(height: 10),
                  Card(
                    color: colors.tertiaryContainer.withValues(alpha: 0.35),
                    child: ListTile(
                      dense: true,
                      leading: Icon(Icons.science_outlined, color: colors.tertiary),
                      title: const Text('演示模式已开启'),
                      subtitle: const Text('不会发起真实 SIP 注册，导入配网后将自动退出演示。'),
                      trailing: TextButton(
                        onPressed: ctrl.call != null || ctrl.accounts.isEmpty
                            ? null
                            : () => ctrl.setDemoMode(false),
                        child: const Text('退出演示'),
                      ),
                    ),
                  ),
                ],
                if (ctrl.backgroundReadiness?.supported == true) ...[
                  const SizedBox(height: 10),
                  _BackgroundReadinessCard(
                    readiness: ctrl.backgroundReadiness!,
                    onOpenSetting: ctrl.openBackgroundSetting,
                  ),
                ],
                const SizedBox(height: 18),
                Wrap(
                  spacing: 8,
                  runSpacing: 6,
                  crossAxisAlignment: WrapCrossAlignment.center,
                  alignment: WrapAlignment.spaceBetween,
                  children: [
                    Row(
                      mainAxisSize: MainAxisSize.min,
                      children: [
                        Text(
                          '已绑定号码（${accounts.length}）',
                          style: Theme.of(context).textTheme.titleSmall?.copyWith(
                                fontWeight: FontWeight.w600,
                              ),
                        ),
                        if (accounts.isNotEmpty && !ctrl.demoMode) ...[
                          const SizedBox(width: 8),
                          Text(
                            '${ctrl.onlineCount}/${accounts.where((a) => a.enabled).length} SIP 已注册',
                            style: Theme.of(context).textTheme.bodySmall?.copyWith(
                                  color: colors.primary,
                                  fontWeight: FontWeight.w600,
                                ),
                          ),
                        ],
                      ],
                    ),
                    if (accounts.isNotEmpty)
                      Row(
                        mainAxisSize: MainAxisSize.min,
                        children: [
                          if (!activeSelectionMode &&
                              !ctrl.demoMode &&
                              accounts.any(
                                (a) =>
                                    a.enabled &&
                                    a.registration != CoreRegistration.registered,
                              ))
                            TextButton.icon(
                              onPressed: busy ? null : () => ctrl.reconnectAll(),
                              icon: const Icon(Icons.refresh, size: 16),
                              label: const Text('重新连接'),
                              style: TextButton.styleFrom(
                                visualDensity: VisualDensity.compact,
                                padding: const EdgeInsets.symmetric(horizontal: 8),
                              ),
                            ),
                          if (activeSelectionMode)
                            TextButton(
                              onPressed: _exitSelectionMode,
                              style: TextButton.styleFrom(
                                visualDensity: VisualDensity.compact,
                                padding: const EdgeInsets.symmetric(horizontal: 8),
                              ),
                              child: const Text('完成'),
                            )
                          else
                            PopupMenuButton<String>(
                              key: const ValueKey('numbers_cleanup_menu'),
                              enabled: !busy,
                              tooltip: '清理号码',
                              onSelected: _handleCleanupMenu,
                              itemBuilder: (context) => [
                                const PopupMenuItem(
                                  value: 'multi',
                                  child: Row(
                                    children: [
                                      Icon(Icons.checklist_rtl, size: 18),
                                      SizedBox(width: 10),
                                      Text('多选清除'),
                                    ],
                                  ),
                                ),
                                PopupMenuItem(
                                  value: 'failed',
                                  enabled: failedAccounts.isNotEmpty,
                                  child: Row(
                                    children: [
                                      Icon(
                                        Icons.error_outline,
                                        size: 18,
                                        color: failedAccounts.isNotEmpty
                                            ? colors.error
                                            : colors.onSurfaceVariant,
                                      ),
                                      const SizedBox(width: 10),
                                      Text(
                                        '清除失效号码（${failedAccounts.length}）',
                                        style: TextStyle(
                                          color: failedAccounts.isNotEmpty
                                              ? colors.error
                                              : null,
                                        ),
                                      ),
                                    ],
                                  ),
                                ),
                                PopupMenuItem(
                                  value: 'all',
                                  child: Row(
                                    children: [
                                      Icon(
                                        Icons.delete_forever_outlined,
                                        size: 18,
                                        color: colors.error,
                                      ),
                                      const SizedBox(width: 10),
                                      Text(
                                        '清除全部号码（${accounts.length}）',
                                        style: TextStyle(color: colors.error),
                                      ),
                                    ],
                                  ),
                                ),
                              ],
                              child: Padding(
                                padding: const EdgeInsets.symmetric(
                                  horizontal: 8,
                                  vertical: 6,
                                ),
                                child: Row(
                                  mainAxisSize: MainAxisSize.min,
                                  children: [
                                    Icon(
                                      Icons.delete_sweep_outlined,
                                      size: 17,
                                      color: busy
                                          ? colors.onSurface.withValues(alpha: 0.38)
                                          : colors.error,
                                    ),
                                    const SizedBox(width: 4),
                                    Text(
                                      '清理',
                                      style: TextStyle(
                                        fontSize: 13,
                                        fontWeight: FontWeight.w600,
                                        color: busy
                                            ? colors.onSurface.withValues(alpha: 0.38)
                                            : colors.error,
                                      ),
                                    ),
                                  ],
                                ),
                              ),
                            ),
                        ],
                      ),
                  ],
                ),
                const SizedBox(height: 8),
                if (activeSelectionMode) ...[
                  _SelectionActionBar(
                    selectedCount: validSelectedKeys.length,
                    totalCount: accounts.length,
                    visibleCount: visibleAccounts.length,
                    allVisibleSelected: visibleAccounts.isNotEmpty &&
                        visibleAccounts.every(
                          (a) => validSelectedKeys.contains(a.accountKey),
                        ),
                    isFiltered: activeFilter != _allGroupsKey || q.isNotEmpty,
                    removing: _removing,
                    onToggleSelectVisible: () =>
                        _toggleSelectVisible(visibleAccounts),
                    onInvertVisible: () => _invertVisibleSelection(visibleAccounts),
                    onCancel: _exitSelectionMode,
                    onDeleteSelected: () {
                      final targets = [
                        for (final acc in accounts)
                          if (validSelectedKeys.contains(acc.accountKey)) acc,
                      ];
                      _confirmAndRemove(
                        title: '清除已选号码',
                        description:
                            '确定要移除已选中的 ${targets.length} 个号码吗？仅清除本机已绑定号码，不会删除本地通话记录。',
                        confirmLabel: '确认清除',
                        targets: targets,
                      );
                    },
                  ),
                  const SizedBox(height: 10),
                ],
                if (accounts.isEmpty)
                  Padding(
                    padding: const EdgeInsets.symmetric(vertical: 28),
                    child: Center(
                      child: Text(
                        '暂无已绑定号码，请先点击上方“扫码配置号码”。',
                        style: Theme.of(context).textTheme.bodySmall?.copyWith(
                              color: colors.onSurfaceVariant,
                            ),
                      ),
                    ),
                  )
                else ...[
                  if (groupCounts.length > 1) ...[
                    Wrap(
                      spacing: 8,
                      runSpacing: 6,
                      children: [
                        ChoiceChip(
                          label: Text('全部 (${accounts.length})'),
                          selected: activeFilter == _allGroupsKey,
                          onSelected: (_) =>
                              setState(() => _selectedGroup = _allGroupsKey),
                        ),
                        for (final entry in groupCounts.entries)
                          ChoiceChip(
                            label: Text('${entry.key} (${entry.value})'),
                            selected: activeFilter == entry.key,
                            onSelected: (_) =>
                                setState(() => _selectedGroup = entry.key),
                          ),
                      ],
                    ),
                    const SizedBox(height: 8),
                  ],
                  if (accounts.length > 8) ...[
                    TextField(
                      controller: _searchCtl,
                      onChanged: (value) => setState(() => _query = value),
                      decoration: InputDecoration(
                        isDense: true,
                        prefixIcon: const Icon(Icons.search, size: 18),
                        suffixIcon: _query.isNotEmpty
                            ? IconButton(
                                icon: const Icon(Icons.clear, size: 18),
                                onPressed: () {
                                  _searchCtl.clear();
                                  setState(() => _query = '');
                                },
                              )
                            : null,
                        hintText: '搜索号码、备注或分组…',
                        border: OutlineInputBorder(
                          borderRadius: BorderRadius.circular(12),
                        ),
                      ),
                    ),
                    const SizedBox(height: 10),
                  ],
                  if (visibleAccounts.isEmpty)
                    Padding(
                      padding: const EdgeInsets.symmetric(vertical: 20),
                      child: Center(
                        child: Text(
                          '没有匹配的号码',
                          style: Theme.of(context).textTheme.bodySmall?.copyWith(
                                color: colors.onSurfaceVariant,
                              ),
                        ),
                      ),
                    ),
                ],
              ],
            ),
          ),
        ),
        if (visibleAccounts.isNotEmpty)
          SliverPadding(
            padding: const EdgeInsets.fromLTRB(16, 0, 16, 28),
            sliver: SliverList.builder(
              itemCount: visibleAccounts.length,
              itemBuilder: (context, index) {
                final acc = visibleAccounts[index];
                return Padding(
                  padding: const EdgeInsets.only(bottom: 8),
                  child: _AccountTile(
                    account: acc,
                    busy: busy,
                    selectionMode: activeSelectionMode,
                    selected: validSelectedKeys.contains(acc.accountKey),
                    onToggleSelect: () => _toggleSelection(acc.accountKey),
                    onLongPress: busy || activeSelectionMode
                        ? null
                        : () => _enterSelectionMode(acc.accountKey),
                    onTapDefault: () => ctrl.selectDefaultAccount(acc.accountKey),
                    onAction: (action) async {
                      switch (action) {
                        case 'dial':
                          await ctrl.selectDefaultAccount(acc.accountKey);
                          widget.onDialWithNumber();
                        case 'edit':
                          await _editMeta(acc);
                        case 'toggle':
                          try {
                            await ctrl.setAccountEnabled(acc.accountKey, !acc.enabled);
                          } catch (error) {
                            if (!context.mounted) return;
                            ScaffoldMessenger.of(context).showSnackBar(
                              SnackBar(content: Text('$error')),
                            );
                          }
                        case 'remove':
                          await ctrl.removeAccount(acc.accountKey);
                      }
                    },
                  ),
                );
              },
            ),
          ),
      ],
    );
  }
}

class _SelectionActionBar extends StatelessWidget {
  const _SelectionActionBar({
    required this.selectedCount,
    required this.totalCount,
    required this.visibleCount,
    required this.allVisibleSelected,
    required this.isFiltered,
    required this.removing,
    required this.onToggleSelectVisible,
    required this.onInvertVisible,
    required this.onCancel,
    required this.onDeleteSelected,
  });

  final int selectedCount;
  final int totalCount;
  final int visibleCount;
  final bool allVisibleSelected;
  final bool isFiltered;
  final bool removing;
  final VoidCallback onToggleSelectVisible;
  final VoidCallback onInvertVisible;
  final VoidCallback onCancel;
  final VoidCallback onDeleteSelected;

  @override
  Widget build(BuildContext context) {
    final colors = Theme.of(context).colorScheme;
    final selectAllLabel = allVisibleSelected
        ? '取消全选'
        : (isFiltered ? '全选当前（$visibleCount）' : '全选');

    return Card(
      key: const ValueKey('numbers_selection_bar'),
      color: colors.secondaryContainer.withValues(alpha: 0.45),
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(14),
        side: BorderSide(color: colors.primary.withValues(alpha: 0.25)),
      ),
      child: Padding(
        padding: const EdgeInsets.fromLTRB(12, 10, 12, 10),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            Row(
              children: [
                Icon(Icons.checklist_rtl, size: 18, color: colors.primary),
                const SizedBox(width: 6),
                Expanded(
                  child: Text(
                    '已选 $selectedCount / $totalCount 个号码',
                    style: const TextStyle(
                      fontSize: 13,
                      fontWeight: FontWeight.w600,
                    ),
                  ),
                ),
                TextButton(
                  onPressed: removing ? null : onCancel,
                  style: TextButton.styleFrom(
                    visualDensity: VisualDensity.compact,
                    padding: const EdgeInsets.symmetric(horizontal: 8),
                  ),
                  child: const Text('取消'),
                ),
              ],
            ),
            const SizedBox(height: 6),
            Wrap(
              spacing: 8,
              runSpacing: 6,
              crossAxisAlignment: WrapCrossAlignment.center,
              children: [
                OutlinedButton(
                  onPressed:
                      removing || visibleCount == 0 ? null : onToggleSelectVisible,
                  style: OutlinedButton.styleFrom(
                    visualDensity: VisualDensity.compact,
                  ),
                  child: Text(selectAllLabel),
                ),
                OutlinedButton(
                  onPressed: removing || visibleCount == 0 ? null : onInvertVisible,
                  style: OutlinedButton.styleFrom(
                    visualDensity: VisualDensity.compact,
                  ),
                  child: const Text('反选'),
                ),
                FilledButton.icon(
                  onPressed:
                      removing || selectedCount == 0 ? null : onDeleteSelected,
                  style: FilledButton.styleFrom(
                    backgroundColor: colors.error,
                    foregroundColor: colors.onError,
                    visualDensity: VisualDensity.compact,
                  ),
                  icon: const Icon(Icons.delete_outline, size: 16),
                  label: Text('删除（$selectedCount）'),
                ),
              ],
            ),
          ],
        ),
      ),
    );
  }
}

class _AccountTile extends StatelessWidget {
  const _AccountTile({
    required this.account,
    required this.busy,
    required this.onTapDefault,
    required this.onAction,
    this.selectionMode = false,
    this.selected = false,
    this.onToggleSelect,
    this.onLongPress,
  });

  final CoreAccountState account;
  final bool busy;
  final VoidCallback onTapDefault;
  final ValueChanged<String> onAction;
  final bool selectionMode;
  final bool selected;
  final VoidCallback? onToggleSelect;
  final VoidCallback? onLongPress;

  @override
  Widget build(BuildContext context) {
    final colors = Theme.of(context).colorScheme;
    final access = lineAccessMessages[account.access];
    final (statusText, statusColor) = access != null
        ? (access, colors.error)
        : switch (account.registration) {
      CoreRegistration.registered => ('在线', colors.primary),
      CoreRegistration.registering => ('连接中', colors.tertiary),
      CoreRegistration.failed => ('异常', colors.error),
      CoreRegistration.unregistered => (
          account.enabled ? '未注册' : '已停用',
          colors.onSurfaceVariant,
        ),
    };
    final parts = <String>[
      if (account.label.trim().isNotEmpty) account.label.trim(),
      normalizeAccountGroup(account.group),
      statusText,
      if (access != null && account.registration == CoreRegistration.registered)
        'SIP 已注册',
    ];
    final formattedReason = formatRegistrationError(account.reason);
    final subtitle = (formattedReason != null && formattedReason.isNotEmpty)
        ? '${parts.join(' · ')}（$formattedReason）'
        : parts.join(' · ');

    return Card(
      shape: selectionMode && selected
          ? RoundedRectangleBorder(
              borderRadius: BorderRadius.circular(12),
              side: BorderSide(color: colors.primary, width: 1.5),
            )
          : null,
      color: selectionMode && selected
          ? colors.primaryContainer.withValues(alpha: 0.25)
          : null,
      child: ListTile(
        onTap: selectionMode
            ? onToggleSelect
            : (busy || !account.enabled ? null : onTapDefault),
        onLongPress: onLongPress,
        leading: selectionMode
            ? Checkbox(
                value: selected,
                onChanged: busy ? null : (_) => onToggleSelect?.call(),
              )
            : CircleAvatar(
                radius: 18,
                backgroundColor: statusColor.withValues(alpha: 0.14),
                child: Container(
                  width: 10,
                  height: 10,
                  decoration: BoxDecoration(
                    color: statusColor,
                    shape: BoxShape.circle,
                  ),
                ),
              ),
        title: Row(
          children: [
            Flexible(
              child: Text(
                account.displayNumber,
                overflow: TextOverflow.ellipsis,
                style: const TextStyle(
                  fontWeight: FontWeight.w600,
                  fontFeatures: [FontFeature.tabularFigures()],
                ),
              ),
            ),
            if (account.isDefault) ...[
              const SizedBox(width: 8),
              Container(
                padding: const EdgeInsets.symmetric(horizontal: 7, vertical: 2),
                decoration: BoxDecoration(
                  color: colors.primary.withValues(alpha: 0.14),
                  borderRadius: BorderRadius.circular(999),
                ),
                child: Text(
                  '默认主叫',
                  style: TextStyle(
                    fontSize: 10,
                    fontWeight: FontWeight.w600,
                    color: colors.primary,
                  ),
                ),
              ),
            ],
          ],
        ),
        subtitle: Text(
          subtitle,
          maxLines: 2,
          overflow: TextOverflow.ellipsis,
          style: TextStyle(
            color: account.registration == CoreRegistration.failed
                ? colors.error
                : colors.onSurfaceVariant,
          ),
        ),
        trailing: selectionMode
            ? Container(
                padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 3),
                decoration: BoxDecoration(
                  color: statusColor.withValues(alpha: 0.14),
                  borderRadius: BorderRadius.circular(999),
                ),
                child: Text(
                  statusText,
                  style: TextStyle(
                    fontSize: 11,
                    fontWeight: FontWeight.w600,
                    color: statusColor,
                  ),
                ),
              )
            : PopupMenuButton<String>(
                enabled: !busy,
                onSelected: onAction,
                itemBuilder: (context) => [
                  const PopupMenuItem(value: 'dial', child: Text('设为主叫并拨号')),
                  const PopupMenuItem(value: 'edit', child: Text('修改备注与分组')),
                  PopupMenuItem(
                    value: 'toggle',
                    child: Text(account.enabled ? '停用此号码' : '启用此号码'),
                  ),
                  PopupMenuItem(
                    value: 'remove',
                    child: Text('移除号码', style: TextStyle(color: colors.error)),
                  ),
                ],
              ),
      ),
    );
  }
}

class _BackgroundReadinessCard extends StatelessWidget {
  const _BackgroundReadinessCard({
    required this.readiness,
    required this.onOpenSetting,
  });

  final BackgroundReadiness readiness;
  final Future<void> Function(String target) onOpenSetting;

  @override
  Widget build(BuildContext context) {
    final colors = Theme.of(context).colorScheme;
    if (readiness.allReady && !readiness.needsOemPermissionHint) {
      return Card(
        color: colors.secondaryContainer.withValues(alpha: 0.35),
        child: Padding(
          padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 10),
          child: Row(
            children: [
              Icon(Icons.verified_user_outlined, size: 18, color: colors.primary),
              const SizedBox(width: 8),
              const Expanded(
                child: Text(
                  '后台保活与锁屏全屏来电提醒已就绪',
                  style: TextStyle(fontSize: 13, fontWeight: FontWeight.w500),
                ),
              ),
            ],
          ),
        ),
      );
    }

    final actions = <({String target, String label})>[
      if (!readiness.microphoneGranted)
        (target: 'microphone', label: '开启麦克风权限'),
      if (readiness.microphoneGranted && readiness.microphoneMuted)
        (target: 'unmute_microphone', label: '解除系统麦克风静音'),
      if (!readiness.notificationsEnabled)
        (target: 'notifications', label: '开启通知权限'),
      if (!readiness.fullScreenIntentAllowed)
        (target: 'full_screen_intent', label: '开启锁屏全屏来电'),
      if (!readiness.ignoringBatteryOptimizations)
        (target: 'battery', label: '关闭电池优化防掉线'),
      if (!readiness.incomingChannelReady)
        (target: 'incoming_channel', label: '恢复来电铃声渠道'),
      if (readiness.needsOemPermissionHint)
        (target: 'app_details', label: '应用权限（锁屏显示/后台弹出）'),
    ];

    final allSystemGranted = readiness.allReady;
    final title = allSystemGranted
        ? '锁屏与后台显示建议'
        : (!readiness.microphoneReady
            ? '麦克风未就绪，通话对方将听不到声音'
            : '后台与锁屏来电提醒待完善');
    final subtitle = allSystemGranted
        ? '基础权限已开启；国产系统请在应用权限中确认开启「锁屏显示」「后台弹出界面」与「自启动」。'
        : (!readiness.microphoneReady
            ? '当前麦克风未授权或处于系统静音状态，请先开启麦克风并检查后台与锁屏来电权限：'
            : '缺少以下系统授权可能导致退后台或锁屏时来电不响铃、不亮屏：');

    return Card(
      color: allSystemGranted
          ? colors.secondaryContainer.withValues(alpha: 0.32)
          : colors.errorContainer.withValues(alpha: 0.35),
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(14),
        side: BorderSide(
          color: (allSystemGranted ? colors.primary : colors.error)
              .withValues(alpha: 0.32),
        ),
      ),
      child: Padding(
        padding: const EdgeInsets.fromLTRB(14, 12, 14, 12),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Row(
              children: [
                Icon(
                  allSystemGranted
                      ? Icons.notifications_active_outlined
                      : Icons.warning_amber_rounded,
                  size: 18,
                  color: allSystemGranted ? colors.primary : colors.error,
                ),
                const SizedBox(width: 8),
                Expanded(
                  child: Text(
                    title,
                    style: const TextStyle(
                      fontSize: 14,
                      fontWeight: FontWeight.w600,
                    ),
                  ),
                ),
              ],
            ),
            const SizedBox(height: 6),
            Text(
              subtitle,
              style: Theme.of(context).textTheme.bodySmall?.copyWith(
                    color: colors.onSurfaceVariant,
                  ),
            ),
            const SizedBox(height: 8),
            Wrap(
              spacing: 8,
              runSpacing: 6,
              children: [
                for (final item in actions)
                  ActionChip(
                    label: Text(item.label),
                    onPressed: () => onOpenSetting(item.target),
                  ),
              ],
            ),
          ],
        ),
      ),
    );
  }
}
