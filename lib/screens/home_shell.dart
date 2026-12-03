import 'dart:async';

import 'package:material_ui/material_ui.dart';

import '../core/app_updater.dart';
import '../core/call_history_store.dart';
import '../core/debug_sip_config.dart';
import '../core/native_phone_core.dart';
import '../core/phone_core.dart';
import '../state/phone_controller.dart';
import '../widgets/readiness_dialog.dart';
import '../widgets/update_sheet.dart';
import 'active_call_page.dart';
import 'dialer_page.dart';
import 'history_page.dart';
import 'numbers_page.dart';
import 'sound_settings_page.dart';

class HomeShell extends StatefulWidget {
  const HomeShell({
    super.key,
    this.core,
    this.historyStore,
    this.updater,
  });

  final PhoneCore? core;
  final CallHistoryStore? historyStore;
  final AppUpdaterController? updater;

  @override
  State<HomeShell> createState() => _HomeShellState();
}

class _HomeShellState extends State<HomeShell> with WidgetsBindingObserver {
  late final PhoneController controller;
  late final AppUpdaterController updater;
  bool _ownsUpdater = false;
  bool _updateBannerDismissed = false;
  bool _updateSheetOpen = false;
  bool _readinessPromptDismissed = false;
  bool _readinessPromptOpen = false;
  Timer? _initialUpdateTimer;
  Timer? _periodicUpdateTimer;
  int tab = 0;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    final useNative = shouldUseNativeCore();
    final resolvedCore = widget.core ?? (useNative ? NativePhoneCore() : null);
    controller = PhoneController(
      core: resolvedCore,
      historyStore:
          widget.historyStore ?? (useNative ? NativeCallHistoryStore() : null),
    )..addListener(_refresh);
    unawaited(controller.start());

    if (widget.updater != null) {
      updater = widget.updater!;
    } else {
      _ownsUpdater = true;
      updater = useNative ? AppUpdaterController() : AppUpdaterController.disabled();
    }
    updater.addListener(_refresh);
    updater.onOpenSheetRequested = _handleOpenUpdateSheet;
    if (updater.supported) {
      if (_ownsUpdater) {
        updater.attachNativeCallbacks();
      }
      unawaited(updater.initVersion());
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (mounted) {
          unawaited(updater.consumePendingUpdateOpen());
        }
      });
      if (updater.autoCheckEnabled) {
        _initialUpdateTimer = Timer(const Duration(seconds: 3), () {
          if (!mounted || controller.call != null) return;
          unawaited(updater.checkForUpdates(silent: true));
        });
        _periodicUpdateTimer = Timer.periodic(updater.autoCheckInterval, (_) {
          if (!mounted || controller.call != null) return;
          unawaited(updater.checkIfStale(silent: true));
        });
      }
    }
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed) {
      unawaited(controller.refreshBackgroundReadiness());
      unawaited(controller.refreshSoundSettings());
      if (updater.supported) {
        unawaited(updater.consumePendingUpdateOpen());
        if (updater.autoCheckEnabled && controller.call == null) {
          unawaited(updater.checkIfStale(silent: true));
        }
      }
    }
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    _initialUpdateTimer?.cancel();
    _periodicUpdateTimer?.cancel();
    if (updater.onOpenSheetRequested == _handleOpenUpdateSheet) {
      updater.onOpenSheetRequested = null;
    }
    updater.removeListener(_refresh);
    if (_ownsUpdater) updater.dispose();
    controller
      ..removeListener(_refresh)
      ..dispose();
    super.dispose();
  }

  void _refresh() {
    if (!mounted) return;
    setState(() {});
    _maybePromptBackgroundReadiness();
  }

  void _maybePromptBackgroundReadiness() {
    if (!mounted ||
        _readinessPromptDismissed ||
        _readinessPromptOpen ||
        _updateSheetOpen ||
        controller.call != null ||
        controller.demoMode ||
        controller.accounts.isEmpty) {
      return;
    }
    final readiness = controller.backgroundReadiness;
    if (readiness == null || !readiness.supported || readiness.allReady) {
      return;
    }
    _readinessPromptDismissed = true;
    _readinessPromptOpen = true;
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (!mounted || controller.call != null) {
        _readinessPromptOpen = false;
        return;
      }
      unawaited(() async {
        try {
          await showBackgroundReadinessDialog(context, controller: controller);
        } finally {
          _readinessPromptOpen = false;
        }
      }());
    });
  }

  void _handleOpenUpdateSheet() {
    if (!mounted || _updateSheetOpen || controller.call != null) return;
    _updateSheetOpen = true;
    unawaited(() async {
      try {
        if (updater.availableRelease == null) {
          unawaited(updater.checkForUpdates(silent: false));
        }
        await showUpdateSheet(
          context,
          updater: updater,
          isInCall: () => controller.call != null,
        );
      } finally {
        _updateSheetOpen = false;
      }
    }());
  }

  void _selectNumber(String number) {
    controller.setNumber(number);
    setState(() => tab = 0);
  }

  void _openNumbers() => setState(() => tab = 2);

  void _openDialer() => setState(() => tab = 0);

  void _openSoundSettings() {
    if (!mounted || controller.call != null) return;
    unawaited(
      Navigator.of(context).push(
        MaterialPageRoute<void>(
          builder: (_) => SoundSettingsPage(controller: controller),
        ),
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    final call = controller.call;
    if (call != null) {
      return ActiveCallPage(controller: controller);
    }

    return Scaffold(
      appBar: tab == 0
          ? null
          : AppBar(
              title: Text(tab == 1 ? '通话记录' : '号码管理'),
              actions: [
                IconButton(
                  tooltip: '铃声与触感',
                  icon: const Icon(Icons.tune_rounded),
                  onPressed: _openSoundSettings,
                ),
                if (tab == 2)
                  PopupMenuButton<String>(
                    tooltip: '更多操作',
                    onSelected: (value) async {
                      switch (value) {
                        case 'sound_settings':
                          _openSoundSettings();
                        case 'toggle_demo':
                          if (controller.demoMode &&
                              controller.accounts.isEmpty) {
                            await controller.setDemoMode(false).catchError((_) {});
                          } else {
                            await controller.setDemoMode(!controller.demoMode);
                          }
                        case 'sim_normal':
                          controller.simulateIncoming(aiTransfer: false);
                        case 'sim_ai':
                          controller.simulateIncoming(aiTransfer: true);
                        case 'check_update':
                          _handleOpenUpdateSheet();
                      }
                    },
                    itemBuilder: (context) => [
                      const PopupMenuItem(
                        value: 'sound_settings',
                        child: Text('铃声与触感设置'),
                      ),
                      PopupMenuItem(
                        value: 'check_update',
                        child: Text(
                          updater.hasUpdate
                              ? '发现新版本 v${updater.availableRelease!.version}'
                              : '检查应用更新（v${updater.currentVersion}）',
                        ),
                      ),
                      if (!controller.demoMode || controller.accounts.isNotEmpty)
                        PopupMenuItem(
                          value: 'toggle_demo',
                          child: Text(
                            controller.demoMode ? '退出本地演示模式' : '开启本地演示模式',
                          ),
                        ),
                      if (controller.demoMode) ...[
                        const PopupMenuItem(
                          value: 'sim_normal',
                          child: Text('模拟普通来电'),
                        ),
                        const PopupMenuItem(
                          value: 'sim_ai',
                          child: Text('模拟 AI 转人工来电'),
                        ),
                      ],
                    ],
                  ),
              ],
              bottom: PreferredSize(
                preferredSize: const Size.fromHeight(1),
                child: Divider(
                  height: 1,
                  color: Theme.of(context).colorScheme.outlineVariant,
                ),
              ),
            ),
      body: Column(
        children: [
          if (updater.hasUpdate && !_updateBannerDismissed)
            SafeArea(
              bottom: false,
              top: tab == 0,
              child: Material(
                color: Theme.of(context).colorScheme.primaryContainer,
                child: Padding(
                  padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 6),
                  child: Row(
                    children: [
                      const Icon(Icons.system_update_outlined, size: 18),
                      const SizedBox(width: 8),
                      Expanded(
                        child: Text(
                          '发现新版本 v${updater.availableRelease!.version}',
                          style: const TextStyle(
                            fontSize: 13,
                            fontWeight: FontWeight.w600,
                          ),
                        ),
                      ),
                      TextButton(
                        onPressed: _handleOpenUpdateSheet,
                        child: const Text('升级'),
                      ),
                      IconButton(
                        tooltip: '稍后提醒',
                        icon: const Icon(Icons.close, size: 18),
                        visualDensity: VisualDensity.compact,
                        onPressed: () => setState(() => _updateBannerDismissed = true),
                      ),
                    ],
                  ),
                ),
              ),
            ),
          Expanded(
            child: IndexedStack(
              index: tab,
              children: [
                DialerPage(
                  controller: controller,
                  onOpenNumbers: _openNumbers,
                  onOpenSoundSettings: _openSoundSettings,
                ),
                HistoryPage(
                  controller: controller,
                  onSelectNumber: _selectNumber,
                  onClear: controller.clearHistory,
                ),
                NumbersPage(
                  controller: controller,
                  onDialWithNumber: _openDialer,
                ),
              ],
            ),
          ),
        ],
      ),
      bottomNavigationBar: DecoratedBox(
        decoration: BoxDecoration(
          border: Border(
            top: BorderSide(color: Theme.of(context).colorScheme.outlineVariant),
          ),
        ),
        child: NavigationBar(
          selectedIndex: tab,
          onDestinationSelected: (value) => setState(() => tab = value),
          destinations: [
            const NavigationDestination(
              icon: Icon(Icons.dialpad_outlined),
              selectedIcon: Icon(Icons.dialpad),
              label: '拨号',
            ),
            const NavigationDestination(
              icon: Icon(Icons.history_outlined),
              selectedIcon: Icon(Icons.history),
              label: '记录',
            ),
            NavigationDestination(
              icon: Badge(
                isLabelVisible: controller.needsBinding || updater.hasUpdate,
                child: const Icon(Icons.layers_outlined),
              ),
              selectedIcon: Badge(
                isLabelVisible: controller.needsBinding || updater.hasUpdate,
                child: const Icon(Icons.layers),
              ),
              label: '号码',
            ),
          ],
        ),
      ),
    );
  }
}
