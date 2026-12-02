import 'package:flutter_test/flutter_test.dart';
import 'package:phone/core/app_updater.dart';

void main() {
  test('compareSemver compares major, minor, patch and v prefix accurately', () {
    expect(compareSemver('0.2.0', '0.1.0'), greaterThan(0));
    expect(compareSemver('v1.0.0', '0.9.9'), greaterThan(0));
    expect(compareSemver('0.2.0', '0.2.0'), 0);
    expect(compareSemver('0.1.9', '0.2.0'), lessThan(0));
  });

  test('UpdateRelease parses latest.json manifest and GitHub release fallback', () {
    final manifest = UpdateRelease.fromManifestJson({
      'version': '0.2.1',
      'tag': 'v0.2.1',
      'build_number': 201,
      'apk_name': 'SimHub-Phone-v0.2.1-arm64-signed.apk',
      'apk_url':
          'https://github.com/westripa/simhub-phone-mobile/releases/download/v0.2.1/SimHub-Phone-v0.2.1-arm64-signed.apk',
      'sha256': 'ABCD1234',
      'size': 2048,
      'notes': 'Fix reconnect',
    });
    expect(manifest, isNotNull);
    expect(manifest!.version, '0.2.1');
    expect(manifest.buildNumber, 201);
    expect(manifest.sha256, 'abcd1234');

    final gh = UpdateRelease.fromGitHubReleaseJson({
      'tag_name': 'v0.3.0',
      'body': 'Release body',
      'assets': [
        {
          'name': 'SHA256SUMS.txt',
          'browser_download_url':
              'https://github.com/westripa/simhub-phone-mobile/releases/download/v0.3.0/SHA256SUMS.txt',
        },
        {
          'name': 'SimHub-Phone-v0.3.0-arm64-signed.apk',
          'browser_download_url':
              'https://github.com/westripa/simhub-phone-mobile/releases/download/v0.3.0/SimHub-Phone-v0.3.0-arm64-signed.apk',
          'size': 4096,
        },
      ],
    });
    expect(gh, isNotNull);
    expect(gh!.version, '0.3.0');
    expect(gh.apkName, 'SimHub-Phone-v0.3.0-arm64-signed.apk');
  });

  test('AppUpdaterController enforces in-call guard and handles permission_required', () async {
    var installedCalls = 0;
    var installOutcome = 'permission_required';
    final updater = AppUpdaterController(
      versionFetcher: () async => const AppVersionInfo(versionName: '0.2.0', versionCode: 200),
      manifestFetcher: () async => const UpdateRelease(
        version: '0.2.1',
        tag: 'v0.2.1',
        downloadUrl: 'https://github.com/westripa/simhub-phone-mobile/releases/download/v0.2.1/app.apk',
        apkName: 'app.apk',
        buildNumber: 201,
        sha256: 'deadbeef',
      ),
      apkDownloader: (release, onProgress) async {
        onProgress(50, 100);
        onProgress(100, 100);
        return '/tmp/updates/app.apk';
      },
      apkInstaller: (path, sha) async {
        installedCalls++;
        expect(sha, 'deadbeef');
        return installOutcome;
      },
    );

    final found = await updater.checkForUpdates(silent: false);
    expect(found?.version, '0.2.1');
    expect(updater.status, AppUpdateStatus.available);

    // Must refuse while call is active
    final duringCall = await updater.downloadAndInstall(inCall: true);
    expect(duringCall, isFalse);
    expect(updater.deferredForCall, isTrue);
    expect(installedCalls, 0);

    // First install attempt prompts unknown app sources permission
    final needPerm = await updater.downloadAndInstall(inCall: false);
    expect(needPerm, isFalse);
    expect(updater.status, AppUpdateStatus.permissionRequired);
    expect(installedCalls, 1);

    // Retry succeeds cleanly once permission is granted
    installOutcome = 'launched';
    final launched = await updater.downloadAndInstall(inCall: false);
    expect(launched, isTrue);
    expect(updater.status, AppUpdateStatus.available);
    expect(installedCalls, 2);
  });

  test('checkIfStale skips network fetch within autoCheckInterval and re-checks after expiry', () async {
    var now = DateTime.utc(2026, 12, 2, 10, 0);
    var fetchCount = 0;
    final updater = AppUpdaterController(
      clock: () => now,
      autoCheckInterval: const Duration(hours: 6),
      versionFetcher: () async => const AppVersionInfo(versionName: '0.2.1', versionCode: 201),
      manifestFetcher: () async {
        fetchCount++;
        return const UpdateRelease(
          version: '0.2.2',
          tag: 'v0.2.2',
          downloadUrl: 'https://example.test/app.apk',
          apkName: 'app.apk',
          buildNumber: 202,
        );
      },
    );

    await updater.checkIfStale(silent: true);
    expect(fetchCount, 1);
    expect(updater.availableRelease?.version, '0.2.2');

    // Within 6h window: skip redundant remote fetch
    now = now.add(const Duration(hours: 2));
    await updater.checkIfStale(silent: true);
    expect(fetchCount, 1);

    // Past 6h window: perform fresh check
    now = now.add(const Duration(hours: 5));
    await updater.checkIfStale(silent: true);
    expect(fetchCount, 2);
  });

  test('system update notification is deduplicated per release and cleared when up-to-date', () async {
    UpdateRelease? remote = const UpdateRelease(
      version: '0.2.2',
      tag: 'v0.2.2',
      downloadUrl: 'https://example.test/app-0.2.2.apk',
      apkName: 'app-0.2.2.apk',
      buildNumber: 202,
      notes: 'Fix background ring',
    );
    final notifiedVersions = <String>[];
    final cancelledFlags = <bool>[];
    var recordedChecks = 0;

    final updater = AppUpdaterController(
      versionFetcher: () async => const AppVersionInfo(versionName: '0.2.1', versionCode: 201),
      manifestFetcher: () async => remote,
      updateNotifier: (release) async {
        notifiedVersions.add(release.releaseKey);
        return true;
      },
      notificationCanceller: ({bool clearNotified = false}) async {
        cancelledFlags.add(clearNotified);
      },
      checkRecorder: () async {
        recordedChecks++;
      },
    );

    await updater.checkForUpdates(silent: true);
    await updater.checkForUpdates(silent: true);
    expect(notifiedVersions, ['0.2.2+202']);
    expect(recordedChecks, 2);

    // Newer release notifies again
    remote = const UpdateRelease(
      version: '0.2.3',
      tag: 'v0.2.3',
      downloadUrl: 'https://example.test/app-0.2.3.apk',
      apkName: 'app-0.2.3.apk',
      buildNumber: 203,
    );
    await updater.checkForUpdates(silent: true);
    expect(notifiedVersions, ['0.2.2+202', '0.2.3+203']);

    // Already up-to-date cancels notification and clears memory
    remote = const UpdateRelease(
      version: '0.2.1',
      tag: 'v0.2.1',
      downloadUrl: 'https://example.test/app-0.2.1.apk',
      apkName: 'app-0.2.1.apk',
      buildNumber: 201,
    );
    await updater.checkForUpdates(silent: false);
    expect(cancelledFlags, [true]);
  });

  test('consumePendingUpdateOpen triggers onOpenSheetRequested once', () async {
    var pending = true;
    var opened = 0;
    final updater = AppUpdaterController(
      pendingOpenConsumer: () async {
        final v = pending;
        pending = false;
        return v;
      },
      onOpenSheetRequested: () => opened++,
    );

    expect(await updater.consumePendingUpdateOpen(), isTrue);
    expect(await updater.consumePendingUpdateOpen(), isFalse);
    expect(opened, 1);
  });
}
