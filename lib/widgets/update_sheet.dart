import 'package:material_ui/material_ui.dart';

import '../core/app_updater.dart';

Future<void> showUpdateSheet(
  BuildContext context, {
  required AppUpdaterController updater,
  required bool Function() isInCall,
}) {
  return showModalBottomSheet<void>(
    context: context,
    isScrollControlled: true,
    useSafeArea: true,
    builder: (context) => _UpdateSheetContent(
      updater: updater,
      isInCall: isInCall,
    ),
  );
}

class _UpdateSheetContent extends StatelessWidget {
  const _UpdateSheetContent({
    required this.updater,
    required this.isInCall,
  });

  final AppUpdaterController updater;
  final bool Function() isInCall;

  String _formatBytes(int bytes) {
    if (bytes <= 0) return '0 B';
    if (bytes < 1024 * 1024) return '${(bytes / 1024).toStringAsFixed(1)} KB';
    return '${(bytes / (1024 * 1024)).toStringAsFixed(2)} MB';
  }

  String _formatLastChecked(DateTime? checkedAt) {
    if (checkedAt == null) return '自动检查周期：每 6 小时（切回前台或后台保活时触发）';
    final hh = checkedAt.hour.toString().padLeft(2, '0');
    final mm = checkedAt.minute.toString().padLeft(2, '0');
    return '上次检查：$hh:$mm · 每 6 小时自动检查并推送通知';
  }

  @override
  Widget build(BuildContext context) {
    final colors = Theme.of(context).colorScheme;
    return ListenableBuilder(
      listenable: updater,
      builder: (context, _) {
        final release = updater.availableRelease;
        final status = updater.status;
        final busy = status == AppUpdateStatus.checking ||
            status == AppUpdateStatus.downloading ||
            status == AppUpdateStatus.installing;
        final inCall = isInCall();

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
                      Icon(Icons.system_update_outlined, color: colors.primary),
                      const SizedBox(width: 10),
                      Expanded(
                        child: Text(
                          '版本与在线更新',
                          style:
                              Theme.of(context).textTheme.titleMedium?.copyWith(
                                    fontWeight: FontWeight.w700,
                                  ),
                        ),
                      ),
                      Chip(
                        label: Text('v${updater.currentVersion}'),
                        visualDensity: VisualDensity.compact,
                      ),
                    ],
                  ),
                  const SizedBox(height: 12),
                  if (release != null)
                    Card(
                      color: colors.primaryContainer.withValues(alpha: 0.3),
                      child: Padding(
                        padding: const EdgeInsets.all(14),
                        child: Column(
                          crossAxisAlignment: CrossAxisAlignment.start,
                          children: [
                            Row(
                              children: [
                                Expanded(
                                  child: Text(
                                    '发现新版本 v${release.version}',
                                    style: const TextStyle(
                                      fontSize: 15,
                                      fontWeight: FontWeight.w700,
                                    ),
                                  ),
                                ),
                                if (release.size != null && release.size! > 0)
                                  Text(
                                    _formatBytes(release.size!),
                                    style:
                                        Theme.of(context).textTheme.bodySmall,
                                  ),
                              ],
                            ),
                            if (release.notes.isNotEmpty) ...[
                              const SizedBox(height: 10),
                              ReleaseNotesMarkdown(markdown: release.notes),
                            ],
                          ],
                        ),
                      ),
                    )
                  else if (status == AppUpdateStatus.upToDate)
                    ListTile(
                      leading: Icon(Icons.check_circle_outline,
                          color: colors.primary),
                      title: Text('当前已是最新版本（v${updater.currentVersion}）'),
                      subtitle: Text(_formatLastChecked(updater.lastCheckedAt)),
                      contentPadding: EdgeInsets.zero,
                    )
                  else
                    ListTile(
                      leading: Icon(
                        status == AppUpdateStatus.checking
                            ? Icons.sync
                            : Icons.info_outline,
                      ),
                      title: Text(
                        status == AppUpdateStatus.checking
                            ? '正在检查新版本…'
                            : '点击下方按钮检查最新版本',
                      ),
                      subtitle: Text(_formatLastChecked(updater.lastCheckedAt)),
                      contentPadding: EdgeInsets.zero,
                    ),
                  if (updater.errorMessage != null) ...[
                    const SizedBox(height: 10),
                    Card(
                      color: colors.errorContainer.withValues(alpha: 0.45),
                      child: Padding(
                        padding: const EdgeInsets.all(12),
                        child: Text(
                          updater.errorMessage!,
                          style: TextStyle(
                              color: colors.onErrorContainer, fontSize: 13),
                        ),
                      ),
                    ),
                  ],
                  if (status == AppUpdateStatus.downloading ||
                      status == AppUpdateStatus.installing) ...[
                    const SizedBox(height: 12),
                    LinearProgressIndicator(value: updater.progress),
                    const SizedBox(height: 6),
                    Text(
                      status == AppUpdateStatus.installing
                          ? '正在校验 SHA-256 并调起系统安装器…'
                          : '正在下载 APK：${_formatBytes(updater.downloadedBytes)}'
                              '${updater.totalBytes != null ? ' / ${_formatBytes(updater.totalBytes!)}' : ''}',
                      style: Theme.of(context).textTheme.bodySmall,
                    ),
                  ],
                  const SizedBox(height: 16),
                  Row(
                    children: [
                      Expanded(
                        child: OutlinedButton.icon(
                          onPressed: busy || !updater.supported
                              ? null
                              : () => updater.checkForUpdates(silent: false),
                          icon: const Icon(Icons.refresh, size: 18),
                          label: const Text('检查更新'),
                        ),
                      ),
                      if (release != null) ...[
                        const SizedBox(width: 10),
                        Expanded(
                          child: FilledButton.icon(
                            onPressed: busy || inCall
                                ? null
                                : () =>
                                    updater.downloadAndInstall(inCall: isInCall()),
                            icon: const Icon(Icons.download_outlined, size: 18),
                            label: Text(
                              status == AppUpdateStatus.permissionRequired
                                  ? '重新发起安装'
                                  : '下载并安装',
                            ),
                          ),
                        ),
                      ],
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

/// Lightweight, dependency-free Markdown renderer for CHANGELOG / Release notes.
/// Supports headings (`#`..`####`), unordered/ordered lists, blockquotes, and
/// inline `**bold**`, `__bold__`, `*italic*`, `` `code` ``, and `[label](url)`.
class ReleaseNotesMarkdown extends StatelessWidget {
  const ReleaseNotesMarkdown({
    super.key,
    required this.markdown,
  });

  final String markdown;

  static final RegExp _headingRe = RegExp(r'^(#{1,4})\s+(.+)$');
  static final RegExp _bulletRe = RegExp(r'^[-*•]\s+(.+)$');
  static final RegExp _orderedRe = RegExp(r'^(\d+\.)\s+(.+)$');
  static final RegExp _quoteRe = RegExp(r'^>\s?(.*)$');
  static final RegExp _inlineRe = RegExp(
    r'`([^`\n]+)`'
    r'|\*\*([^*\n]+)\*\*'
    r'|__([^_\n]+)__'
    r'|\[([^\]\n]+)\]\(([^)\s]+)\)'
    r'|\*([^*\n]+)\*',
  );

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colors = theme.colorScheme;
    final baseStyle = (theme.textTheme.bodySmall ?? const TextStyle(fontSize: 13))
        .copyWith(height: 1.48, color: colors.onSurfaceVariant);

    final lines = markdown.replaceAll('\r\n', '\n').split('\n');
    final blocks = <Widget>[];

    for (final rawLine in lines) {
      final line = rawLine.trim();
      if (line.isEmpty) continue;

      final headingMatch = _headingRe.firstMatch(line);
      if (headingMatch != null) {
        final level = headingMatch.group(1)!.length;
        final title = headingMatch.group(2)!.trim();
        blocks.add(
          Padding(
            padding: EdgeInsets.only(top: blocks.isEmpty ? 0 : 10, bottom: 4),
            child: Text.rich(
              _buildInlineSpans(
                title,
                baseStyle.copyWith(
                  fontSize: level <= 2 ? 14 : 13,
                  fontWeight: FontWeight.w700,
                  color: colors.onSurface,
                ),
                colors,
              ),
            ),
          ),
        );
        continue;
      }

      final bulletMatch = _bulletRe.firstMatch(line);
      if (bulletMatch != null) {
        blocks.add(
          Padding(
            padding: const EdgeInsets.only(bottom: 5),
            child: Row(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Padding(
                  padding: const EdgeInsets.only(top: 1, right: 6),
                  child: Text(
                    '•',
                    style: baseStyle.copyWith(
                      fontWeight: FontWeight.w700,
                      color: colors.primary,
                    ),
                  ),
                ),
                Expanded(
                  child: Text.rich(
                    _buildInlineSpans(bulletMatch.group(1)!.trim(), baseStyle, colors),
                  ),
                ),
              ],
            ),
          ),
        );
        continue;
      }

      final orderedMatch = _orderedRe.firstMatch(line);
      if (orderedMatch != null) {
        blocks.add(
          Padding(
            padding: const EdgeInsets.only(bottom: 5),
            child: Row(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Padding(
                  padding: const EdgeInsets.only(right: 6),
                  child: Text(
                    orderedMatch.group(1)!,
                    style: baseStyle.copyWith(
                      fontWeight: FontWeight.w700,
                      color: colors.primary,
                    ),
                  ),
                ),
                Expanded(
                  child: Text.rich(
                    _buildInlineSpans(orderedMatch.group(2)!.trim(), baseStyle, colors),
                  ),
                ),
              ],
            ),
          ),
        );
        continue;
      }

      final quoteMatch = _quoteRe.firstMatch(line);
      if (quoteMatch != null) {
        blocks.add(
          Container(
            margin: const EdgeInsets.only(bottom: 6),
            padding: const EdgeInsets.fromLTRB(10, 4, 6, 4),
            decoration: BoxDecoration(
              border: Border(
                left: BorderSide(color: colors.primary.withValues(alpha: 0.6), width: 3),
              ),
            ),
            child: Text.rich(
              _buildInlineSpans(quoteMatch.group(1)!.trim(), baseStyle, colors),
            ),
          ),
        );
        continue;
      }

      blocks.add(
        Padding(
          padding: const EdgeInsets.only(bottom: 6),
          child: Text.rich(_buildInlineSpans(line, baseStyle, colors)),
        ),
      );
    }

    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: blocks,
    );
  }

  TextSpan _buildInlineSpans(
    String text,
    TextStyle baseStyle,
    ColorScheme colors,
  ) {
    final spans = <InlineSpan>[];
    var cursor = 0;
    for (final match in _inlineRe.allMatches(text)) {
      if (match.start > cursor) {
        spans.add(TextSpan(text: text.substring(cursor, match.start)));
      }
      final code = match.group(1);
      final boldStar = match.group(2);
      final boldUnder = match.group(3);
      final linkLabel = match.group(4);
      final italic = match.group(6);

      if (code != null) {
        spans.add(
          TextSpan(
            text: ' $code ',
            style: baseStyle.copyWith(
              fontFamily: 'monospace',
              fontSize: (baseStyle.fontSize ?? 13) - 0.5,
              color: colors.onSurface,
              backgroundColor: colors.surfaceContainerHighest.withValues(alpha: 0.75),
            ),
          ),
        );
      } else if (boldStar != null || boldUnder != null) {
        spans.add(
          TextSpan(
            text: boldStar ?? boldUnder,
            style: baseStyle.copyWith(
              fontWeight: FontWeight.w700,
              color: colors.onSurface,
            ),
          ),
        );
      } else if (linkLabel != null) {
        spans.add(
          TextSpan(
            text: linkLabel,
            style: baseStyle.copyWith(
              color: colors.primary,
              decoration: TextDecoration.underline,
            ),
          ),
        );
      } else if (italic != null) {
        spans.add(
          TextSpan(
            text: italic,
            style: baseStyle.copyWith(fontStyle: FontStyle.italic),
          ),
        );
      }
      cursor = match.end;
    }
    if (cursor < text.length) {
      spans.add(TextSpan(text: text.substring(cursor)));
    }
    return TextSpan(style: baseStyle, children: spans);
  }
}
